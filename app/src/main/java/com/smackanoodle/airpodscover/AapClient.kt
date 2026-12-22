package com.smackanoodle.airpodscover

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.IOException

/**
 * Exact battery levels over AAP (classic L2CAP, PSM 0x1001), the protocol AirPods
 * Manager uses on Linux. Android has no public API for a classic L2CAP socket on a
 * fixed PSM, so this builds one with BluetoothSocket's hidden constructor; that needs
 * Android 16 QPR3 / 17's Bluetooth fix to work without root.
 *
 * The buds connect (and answer) only while the lid is open, so this connects whenever
 * their link comes up and hands every packet to the Rust core.
 */
@SuppressLint("MissingPermission") // CoverService checks BLUETOOTH_CONNECT first
class AapClient(private val context: Context, private val onChange: () -> Unit) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var worker: Thread? = null
    private var registered = false

    private val links = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> if (speaksAap(device)) connect(device)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (socket?.remoteDevice == device) close()
            }
        }
    }

    fun start() {
        if (registered) return
        exempt()
        context.registerReceiver(links, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }, Context.RECEIVER_NOT_EXPORTED)
        registered = true
        // Already connected (lid open right now)?
        val candidates = adapter?.bondedDevices?.filter(::speaksAap).orEmpty()
        Log.i(TAG, "exempt=$exempted, AAP devices: " + candidates.joinToString { "${it.name} connected=${isConnected(it)}" })
        candidates.firstOrNull(::isConnected)?.let(::connect)
    }

    fun stop() {
        if (registered) runCatching { context.unregisterReceiver(links) }
        registered = false
        close()
    }

    private fun speaksAap(d: BluetoothDevice) = d.uuids?.contains(AAP_UUID) == true

    private fun isConnected(d: BluetoothDevice): Boolean =
        runCatching { d.javaClass.getMethod("isConnected").invoke(d) as Boolean }
            .onFailure { Log.w(TAG, "isConnected unavailable", it) }.getOrDefault(false)

    private fun connect(device: BluetoothDevice) {
        if (worker?.isAlive == true) return
        worker = Thread({ session(device) }, "aap").apply { isDaemon = true; start() }
    }

    private fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    /** Buds that just woke often refuse the first try, so retry a few times. */
    private fun session(device: BluetoothDevice) {
        repeat(4) { attempt ->
            val s = runCatching { newSocket(device) }.getOrElse {
                Log.w(TAG, "Can't build an L2CAP socket on this Android", it)
                return
            }
            try {
                socket = s
                s.connect()
                Core.nativeAapHello(0)?.let { s.outputStream.write(it) }
                Core.nativeAapHello(1)?.let { s.outputStream.write(it) }
                val buf = ByteArray(1024)
                while (true) {
                    val n = s.inputStream.read(buf)
                    if (n <= 0) break
                    if (Core.nativeAap(buf.copyOf(n), System.currentTimeMillis())) onChange()
                }
                return // the link closed normally (lid shut)
            } catch (e: IOException) {
                Log.i(TAG, "AAP attempt ${attempt + 1} failed: ${e.message}")
                runCatching { s.close() }
                if (socket == null) return // closed on purpose
                Thread.sleep(3000)
            } finally {
                if (socket === s) socket = null
            }
        }
    }

    /** BluetoothSocket(…, TYPE_L2CAP, auth, encrypt, PSM, uuid), whichever shape this Android has. */
    private fun newSocket(device: BluetoothDevice): BluetoothSocket {
        val int = Int::class.javaPrimitiveType
        val bool = Boolean::class.javaPrimitiveType
        val shapes: List<Pair<List<Class<*>?>, Array<Any?>>> = listOf(
            listOf(BluetoothAdapter::class.java, BluetoothDevice::class.java, int, bool, bool, int, ParcelUuid::class.java) to
                arrayOf(adapter, device, TYPE_L2CAP, true, true, PSM, AAP_UUID),
            listOf(BluetoothDevice::class.java, int, bool, bool, int, ParcelUuid::class.java) to
                arrayOf(device, TYPE_L2CAP, true, true, PSM, AAP_UUID),
        )
        val ctors = BluetoothSocket::class.java.declaredConstructors
        for ((types, args) in shapes) {
            val ctor = ctors.firstOrNull { it.parameterTypes.toList() == types } ?: continue
            ctor.isAccessible = true
            return ctor.newInstance(*args) as BluetoothSocket
        }
        error("no known BluetoothSocket constructor: " +
            ctors.joinToString { c -> c.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName } })
    }

    companion object {
        private const val TAG = "AapClient"
        private const val TYPE_L2CAP = 3
        private const val PSM = 0x1001
        private val AAP_UUID: ParcelUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

        private var exempted = false

        /** Only the hidden members this uses, nothing wider. */
        private fun exempt() {
            if (exempted) return
            exempted = runCatching { HiddenApiBypass.addHiddenApiExemptions(
                    "Landroid/bluetooth/BluetoothSocket;-><init>",
                    "Landroid/bluetooth/BluetoothDevice;->isConnected",
                ) }
                .getOrDefault(false)
        }
    }
}
