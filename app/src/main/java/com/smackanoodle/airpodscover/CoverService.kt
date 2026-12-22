package com.smackanoodle.airpodscover

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder

/**
 * Keeps the FlexWindow widget current. It only holds receivers, so it costs nothing
 * while nothing happens:
 * - PowerShare's sticky broadcast (Samsung sends it only to running receivers, so a
 *   manifest receiver would never see it; this is why the service exists).
 * - TIME_TICK, delivered only while the screen is on: the widget is refreshed each
 *   minute then, and only while charging, for the estimate and the "sharing for" time.
 * - SCREEN_ON, so a cover screen that just woke is current.
 * It scans for the case's adverts only while PowerShare is sharing.
 *
 * Its notification is the other display. While charging it is an Android 16 Live
 * Update (One UI shows those in the Now Bar, which is the part of a locked cover
 * screen apps can reach): a countdown to "full" that ticks on its own. Otherwise it
 * drops to a silent, minimal notification.
 */
class CoverService : Service() {
    private lateinit var powerShare: PowerShareMonitor
    private lateinit var scanner: PodScanner
    private lateinit var aap: AapClient

    private val ticks = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val phase = Core.snapshot().phase
            if (intent.action == Intent.ACTION_SCREEN_ON || phase == Phase.CHARGING) refresh()
        }
    }

    override fun onCreate() {
        super.onCreate()
        Actions.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Idle", NotificationManager.IMPORTANCE_MIN)
        )
        // Live Updates can't be promoted from a MIN channel; DEFAULT, but silent.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_LIVE, "Charging (Live Update)", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { setSound(null, null); enableVibration(false); setShowBadge(false) }
        )
        startForeground(NOTE_ID, notification(Core.snapshot()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        scanner = PodScanner(this) { refresh() }
        powerShare = PowerShareMonitor(this) { refresh() }
        powerShare.start()
        aap = AapClient(this) { refresh() }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) aap.start()
        registerReceiver(ticks, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_SCREEN_ON)
        }, RECEIVER_NOT_EXPORTED)
        refresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refresh()
        return START_STICKY
    }

    private fun refresh() {
        val snap = Core.snapshot()
        val canScan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        if (snap.powerShare == PowerShare.SHARING && canScan) scanner.start() else scanner.stop()
        CoverWidget.updateAll(this)
        val note = notification(snap)
        val key = noteKey(snap)
        if (key != lastNoteKey) {
            lastNoteKey = key
            getSystemService(NotificationManager::class.java).notify(NOTE_ID, note)
        }
    }

    private var lastNoteKey: String? = null

    /** What the notification shows; it's only re-posted when this changes. */
    private fun noteKey(snap: Snapshot) = listOf(
        snap.powerShare, snap.phase, snap.casePct?.toInt(), snap.fullAtMs?.div(60_000),
    ).joinToString()

    private fun notification(snap: Snapshot): Notification {
        val words = CoverText(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val charging = snap.powerShare == PowerShare.SHARING || snap.phase == Phase.CHARGING
        if (!charging) {
            return Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.bolt)
                .setContentTitle(words.powerShare(snap)?.first ?: "AirPods Cover")
                .setContentText(words.lines(snap).first)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        }
        val pct = snap.casePct?.toInt()
        val title = "Case " + (pct?.let { words.pct(snap) } ?: "charging") +
            (if (snap.powerShare == PowerShare.SHARING) " · sharing power" else "")
        val b = Notification.Builder(this, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.bolt)
            .setContentTitle(title)
            .setContentText(words.lines(snap).first)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            // One UI reads this and treats the notification as a standard Live Update
            // instead of requiring Samsung's app allowlist. No ...ongoingActivityNoti.style.
            .addExtras(Bundle().apply { putBoolean("android.ongoingActivityNoti.automation", true) })
        // setRequestPromotedOngoing / setShortCriticalText arrived in Android 16 QPR2;
        // API 37 is the simplest safe check (the Flip 7 runs it).
        val promoted = Build.VERSION.SDK_INT >= 37
        if (promoted) b.setRequestPromotedOngoing(true)
        if (pct != null) b.setProgress(100, pct, false)
        val full = snap.fullAtMs
        if (full != null && snap.phase == Phase.CHARGING) {
            // Counts down to "full" on its own, with no updates from us.
            b.setWhen(full).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        } else if (pct != null && promoted) {
            b.setShortCriticalText(words.pct(snap).removePrefix("~"))
        }
        return b.build()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(ticks) }
        powerShare.stop()
        scanner.stop()
        aap.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "cover"
        private const val CHANNEL_LIVE = "live"
        private const val NOTE_ID = 1

        /**
         * Start the service. Android only lets it start from the foreground (the app
         * open, a widget tap, boot or an app update). The widget is often added later,
         * from the background, so [always] is used from the activity: the service then
         * runs even before any widget exists. Elsewhere it starts only if a widget does.
         * Where Android refuses, this quietly does nothing.
         */
        fun start(context: Context, always: Boolean = false) {
            if (!always && !CoverWidget.hasWidgets(context)) return
            runCatching { context.startForegroundService(Intent(context, CoverService::class.java)) }
        }
    }
}
