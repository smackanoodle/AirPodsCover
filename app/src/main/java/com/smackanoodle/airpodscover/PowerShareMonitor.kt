package com.smackanoodle.airpodscover

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * Samsung's BatteryService keeps a sticky WIRELESS_POWER_SHARING_TX_EVENT broadcast with
 * an int `tx_event` (0x1 on, 0x2 a device drawing power). It isn't permission-protected,
 * so registering returns the current state at once and then every change.
 */
class PowerShareMonitor(private val context: Context, private val onChange: () -> Unit) {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent == null || !intent.hasExtra(EXTRA)) return
        Core.nativePowerShare(intent.getIntExtra(EXTRA, 0), System.currentTimeMillis())
        // Always notify: the activity and the service each hold a monitor, and whichever
        // sees a change second gets "no change" from the core but must still redraw.
        onChange()
    }

    fun start() {
        if (registered) return
        // The sticky intent comes back from registerReceiver and also goes to onReceive;
        // the core ignores the repeat.
        handle(context.registerReceiver(receiver, IntentFilter(ACTION), Context.RECEIVER_EXPORTED))
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    companion object {
        const val ACTION = "com.samsung.server.BatteryService.action.WIRELESS_POWER_SHARING_TX_EVENT"
        const val EXTRA = "tx_event"
    }
}
