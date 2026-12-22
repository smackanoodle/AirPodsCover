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
            val now = System.currentTimeMillis()
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> if (speaksAap(device)) {
                    pickDevice(device) // the AirPods you just used are the ones to follow
                    if (device.address == mine) {
                        // The buds connect as the lid opens: that's the "case opened" signal.
                        Core.nativeLink(true, now)
                        onChange()
                    }
                    connect(device)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    if (device.address == mine) {
                        Core.nativeLink(false, now)
                        onChange()
                    }
                    if (socket?.remoteDevice == device) close()
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    pickDevice()
                    onChange()
                }
            }
        }
    }

    /** Our buds' classic address: the bonded AAP device (the remembered one if several). */
    @Volatile var mine: String? = null
        private set

    private fun pickDevice(connected: BluetoothDevice? = null) {
        val bonded = adapter?.bondedDevices?.filter(::speaksAap).orEmpty()
        val remembered = runCatching { Core.buds().config.optString("device_mac") }.getOrNull().orEmpty()
        val pick = connected?.takeIf { d -> bonded.any { it.address == d.address } }
            ?: bonded.firstOrNull(::isConnected)
            ?: bonded.firstOrNull { it.address.equals(remembered, true) }
            ?: bonded.firstOrNull()
        mine = pick?.address
        Core.nativeSetBonded(adapter?.bondedDevices.orEmpty().joinToString(",") { it.address })
        Core.nativeSetPaired(pick?.address ?: "")
    }

    /**
     * Catch up on a missed link change (screen on, app opened): if our buds are
     * connected but the core doesn't know, tell it and open the AAP session.
     */
    fun recheck() {
        if (!registered) return
        pickDevice()
        val d = device() ?: return
        val up = isConnected(d)
        if (up != Core.buds().linked) {
            Core.nativeLink(up, System.currentTimeMillis())
            onChange()
        }
        if (up && socket == null) connect(d)
    }

    /** Our buds, if bonded. */
    fun device(): BluetoothDevice? = mine?.let { adapter?.getRemoteDevice(it) }

    fun connected(): Boolean = device()?.let(::isConnected) == true

    /** Write to the open AAP session (off the main thread; ignored when there is none). */
    fun send(packet: ByteArray) {
        val s = socket ?: return
        Thread { runCatching { synchronized(this) { s.outputStream.write(packet) } } }.start()
    }

    fun start() {
        if (registered) return
        exempt()
        context.registerReceiver(links, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            // Sent by the Bluetooth app (its own uid), not the system: a NOT_EXPORTED
            // receiver never gets them. They're protected broadcasts, so they can't be faked.
        }, Context.RECEIVER_EXPORTED)
        registered = true
        // Already connected (lid open right now)?
        val candidates = adapter?.bondedDevices?.filter(::speaksAap).orEmpty()
        Log.i(TAG, "exempt=$exempted, AAP devices: " + candidates.joinToString { "${it.name} connected=${isConnected(it)}" })
        pickDevice()
        val connectedNow = candidates.firstOrNull(::isConnected)
        if (connectedNow != null && connectedNow.address == mine) Core.nativeLink(true, System.currentTimeMillis())
        connectedNow?.let(::connect)
        onChange()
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
                Core.nativeAapState(-1, System.currentTimeMillis())
                onChange()
                return
            }
            try {
                socket = s
                s.connect()
                Core.nativeAapHello(0)?.let { s.outputStream.write(it) }
                Core.nativeAapHello(1)?.let { s.outputStream.write(it) }
                Core.nativeAapState(1, System.currentTimeMillis())
                onChange()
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
                Core.nativeAapState(0, System.currentTimeMillis())
                onChange()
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
