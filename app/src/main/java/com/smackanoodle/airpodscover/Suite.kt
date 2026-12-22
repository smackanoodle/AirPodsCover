package com.smackanoodle.airpodscover

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/** Anything that shows the buds' state redraws when this fires. */
object Changes {
    private val ui = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    fun fire() = ui.post { listeners.toList().forEach { it() } }
}

/**
 * Carries out what the core asks for (podcore's `pods::Ev`): the case popup (or a
 * notification), low-battery warnings, volume ducking for conversation awareness,
 * pausing media when a bud leaves an ear, and AAP packets.
 */
class Suite(private val context: Context, private val aap: () -> AapClient?) {
    private val ui = Handler(Looper.getMainLooper())
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    val popup = Popup(context, aap)
    private var duckedFrom: Int? = null

    init {
        nm.createNotificationChannel(NotificationChannel(CH_CASE, "Case opened", NotificationManager.IMPORTANCE_HIGH)
            .apply { setSound(null, null); enableVibration(false); setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CH_LOW, "Low battery", NotificationManager.IMPORTANCE_HIGH))
        CaseAnimator.init(context)
    }

    /** After every change to the core: act on its events, redraw, keep its timers going. */
    fun changed() {
        handleEvents()
        scheduleTick()
    }

    private fun handleEvents() {
        val buds = Core.buds()
        for (e in Core.events()) {
            android.util.Log.d("Suite", "event $e")
            when (e.optString("t")) {
                "case_opened" -> caseOpened(buds)
                "case_closed" -> { ui.post { popup.lidClosed() }; nm.cancel(NOTE_CASE) }
                "low_battery" -> lowBattery(e.optString("side"), e.optInt("level"))
                "duck" -> duck(e.optBoolean("on"), e.optInt("level", 100))
                "pause_media" -> pauseMedia()
                "send" -> e.optJSONArray("packet")?.let { a ->
                    aap()?.send(ByteArray(a.length()) { a.getInt(it).toByte() })
                }
            }
        }
        ui.post { popup.update(buds) }
        CaseAnimator.kick()
        Changes.fire()
    }

    private fun caseOpened(buds: Buds) {
        android.util.Log.d("Suite", "case opened: popup=${buds.config.optBoolean("popup", true)} overlay=${popup.canShow()} pair=${buds.needsPairing}")
        if (!buds.config.optBoolean("popup", true)) return
        if (popup.canShow()) {
            ui.post { popup.open(buds) }
        } else {
            val open = PendingIntent.getActivity(context, 2, Intent(context, HomeActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val body = if (buds.needsPairing) "Not paired with this phone. Tap to pair." else buds.summary()
            nm.notify(NOTE_CASE, Notification.Builder(context, CH_CASE)
                .setSmallIcon(R.drawable.bolt)
                .setContentTitle(buds.name)
                .setContentText(body)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter(10_000)
                .build())
        }
    }

    private fun lowBattery(side: String, level: Int) {
        nm.notify(NOTE_LOW + side.hashCode() % 8, Notification.Builder(context, CH_LOW)
            .setSmallIcon(R.drawable.bolt)
            .setContentTitle("AirPods battery low")
            .setContentText("$side $level%")
            .setAutoCancel(true)
            .build())
    }

    private fun duck(on: Boolean, level: Int) {
        val s = AudioManager.STREAM_MUSIC
        if (on) {
            val cur = audio.getStreamVolume(s)
            if (cur <= 0 || duckedFrom != null) return
            duckedFrom = cur
            audio.setStreamVolume(s, maxOf(1, cur * level / 100), 0)
        } else {
            val from = duckedFrom ?: return
            duckedFrom = null
            audio.setStreamVolume(s, from, 0)
        }
    }

    private fun pauseMedia() {
        if (!audio.isMusicActive) return
        val t = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
    }

    // The core's timers (case-closed timeout, delayed pause) need a tick about once a
    // second, only while one is pending.
    private var ticking = false
    private fun scheduleTick() {
        ui.post {
            if (!ticking) {
                ticking = true
                ui.postDelayed(tick, 1000)
            }
        }
    }

    private val tick: Runnable = Runnable {
        ticking = false
        val again = Core.nativeTick(System.currentTimeMillis())
        handleEvents()
        if (again) scheduleTick()
    }

    companion object {
        private const val CH_CASE = "case"
        private const val CH_LOW = "low"
        private const val NOTE_CASE = 10
        private const val NOTE_LOW = 20
    }
}
