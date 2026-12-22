package com.smackanoodle.airpodscover

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Pair, connect and disconnect. Pairing works for any app. Connecting or disconnecting
 * audio is a privileged call on Android; it's tried, and where the system refuses, the
 * Bluetooth settings page opens instead (the buds reconnect by themselves when the lid
 * opens anyway).
 */
@SuppressLint("MissingPermission") // callers hold BLUETOOTH_CONNECT
object BudControl {
    private const val TAG = "BudControl"
    private const val TRANSPORT_BREDR = 1
    private val ui = Handler(Looper.getMainLooper())

    @Volatile var pairing: String? = null
        private set

    private fun exempt() = runCatching {
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/bluetooth/BluetoothDevice;->createBond",
            "Landroid/bluetooth/BluetoothDevice;->connect",
            "Landroid/bluetooth/BluetoothDevice;->disconnect",
        )
    }

    /**
     * Pair with the case that's advertising as [mac] (reps advertise with their classic
     * address). Classic transport is forced: an address seen only over BLE would
     * otherwise be bonded over LE, which gives no audio. [status] gets progress text;
     * [done] gets true once bonded.
     */
    fun pair(context: Context, mac: String, status: (String) -> Unit, done: (Boolean) -> Unit) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return done(false)
        val device = runCatching { adapter.getRemoteDevice(mac) }.getOrNull() ?: return done(false)
        if (device.bondState == BluetoothDevice.BOND_BONDED) return done(true)
        val app = context.applicationContext
        var finished = false
        lateinit var receiver: BroadcastReceiver
        fun finish(ok: Boolean, msg: String) {
            if (finished) return
            finished = true
            pairing = null
            runCatching { app.unregisterReceiver(receiver) }
            status(msg)
            done(ok)
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (d?.address != device.address) return
                when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDING -> status("Pairing… accept the request if one appears.")
                    BluetoothDevice.BOND_BONDED -> finish(true, "Paired. Connecting…")
                    BluetoothDevice.BOND_NONE -> finish(false,
                        "Couldn't pair. Hold the button on the back of the case until the light flashes white, then try again.")
                }
            }
        }
        // From the Bluetooth app's uid, so it must be EXPORTED to arrive (it's protected).
        app.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        pairing = device.address
        status("Pairing…")
        exempt()
        val started = runCatching {
            BluetoothDevice::class.java.getMethod("createBond", Int::class.javaPrimitiveType)
                .invoke(device, TRANSPORT_BREDR) as Boolean
        }.onFailure { Log.w(TAG, "createBond(BR/EDR) unavailable", it) }
            .getOrElse { device.createBond() }
        if (!started) finish(false, "Android wouldn't start pairing. Try again, or pair in Bluetooth settings.")
        ui.postDelayed({ finish(false, "Pairing timed out. Hold the case button until the light flashes white, then try again.") }, 60_000)
    }

    /** Ask for the audio connection; false (and settings opened) where Android refuses. */
    fun connect(context: Context, device: BluetoothDevice?, connect: Boolean): Boolean {
        if (device != null) {
            exempt()
            val ok = runCatching {
                val r = BluetoothDevice::class.java.getMethod(if (connect) "connect" else "disconnect").invoke(device)
                r == 0 || r == true
            }.onFailure { Log.i(TAG, "${if (connect) "connect" else "disconnect"} refused: ${it.cause ?: it}") }
                .getOrDefault(false)
            if (ok) return true
        }
        runCatching {
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return false
    }
}
