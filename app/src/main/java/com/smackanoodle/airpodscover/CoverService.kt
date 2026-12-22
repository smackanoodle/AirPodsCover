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
    lateinit var aap: AapClient
        private set
    lateinit var suite: Suite
        private set
    private var screenOn = true

    private val ticks = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> { screenOn = true; aap.recheck(); refresh() }
                Intent.ACTION_SCREEN_OFF -> { screenOn = false; suite.popup.hide(now = true); refresh() }
                else -> if (Core.snapshot().phase == Phase.CHARGING) refresh()
            }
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
        startForeground(NOTE_ID, idle(Core.snapshot()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        instance = this
        screenOn = getSystemService(android.os.PowerManager::class.java).isInteractive
        aap = AapClient(this) { budsChanged() }
        suite = Suite(this) { aap }
        scanner = PodScanner(this) { budsChanged() }
        powerShare = PowerShareMonitor(this) { refresh() }
        powerShare.start()
        startAap()
        registerReceiver(ticks, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, RECEIVER_NOT_EXPORTED)
        refresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAap() // permissions may have been granted since
        aap.recheck()
        refresh()
        return START_STICKY
    }

    /**
     * The case just started drawing power: bring up the charging screen. Android allows
     * this from the background only with "Display over other apps" (the popup's permission).
     */
    private fun openChargingScreen() {
        if (!Core.buds().config.optBoolean("open_charging_screen", false)) return
        if (!android.provider.Settings.canDrawOverlays(this)) return
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val on = dm.displays.firstOrNull { it.state == android.view.Display.STATE_ON }
        val opts = android.app.ActivityOptions.makeBasic()
        if (on != null) opts.launchDisplayId = on.displayId
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_AUTO, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                opts.toBundle())
        }.onFailure { android.util.Log.w("CoverService", "couldn't open the charging screen", it) }
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun startAap() {
        if (granted(Manifest.permission.BLUETOOTH_CONNECT)) aap.start()
    }

    /** The buds changed (advert, AAP, link): run the suite, then the charge display. */
    private fun budsChanged() {
        suite.changed()
        refresh()
    }

    private var wasSharing: Boolean? = null

    fun refresh() {
        val snap = Core.snapshot()
        val nowSharing = snap.powerShare == PowerShare.SHARING
        if (wasSharing == false && nowSharing) openChargingScreen()
        wasSharing = nowSharing
        val canScan = granted(Manifest.permission.BLUETOOTH_SCAN)
        val sharing = snap.powerShare == PowerShare.SHARING
        // While sharing: balanced scans for the case's level. While the screen is on:
        // hardware-filtered low-power scans, just to notice a case opening for the popup.
        val popups = Core.buds().config.optBoolean("popup", true)
        when {
            !canScan -> scanner.stop()
            sharing -> scanner.start(lowPower = false)
            screenOn && popups -> scanner.start(lowPower = true)
            else -> scanner.stop()
        }
        // The widget's clock ticks by itself; everything else on it changes at most
        // once a minute unless the state does.
        val widgetKey = noteKey(snap) + "|" + snap.readingAtMs?.div(60_000) + "|" + System.currentTimeMillis() / 60_000
        if (widgetKey != lastWidgetKey) {
            lastWidgetKey = widgetKey
            CoverWidget.updateAll(this)
        }
        val key = noteKey(snap)
        if (key != lastNoteKey) {
            lastNoteKey = key
            val nm = getSystemService(NotificationManager::class.java)
            // Exactly one notification at a time. While charging, the Live Update is the
            // service's notification. When charging ends the service switches back to
            // the quiet one, which frees the Live Update to be cancelled outright, so
            // One UI clears it from the Now Bar, the AOD and the cover screen.
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (charging(snap)) {
                startForeground(LIVE_ID, live(snap), type)
                nm.cancel(NOTE_ID)
            } else {
                startForeground(NOTE_ID, idle(snap), type)
                nm.cancel(LIVE_ID)
            }
        }
    }

    private var lastNoteKey: String? = null
    private var lastWidgetKey: String? = null

    /** What the notification shows; it's only re-posted when this changes. */
    private fun noteKey(snap: Snapshot) = listOf(
        snap.powerShare, snap.phase, snap.casePct?.toInt(), snap.fullAtMs?.div(60_000),
    ).joinToString()

    private fun charging(snap: Snapshot) = snap.powerShare == PowerShare.SHARING || snap.phase == Phase.CHARGING

    private fun openIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** The service's own, always-present, minimal notification. */
    private fun idle(snap: Snapshot): Notification {
        val words = CoverText(this)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.bolt)
            .setContentTitle(words.powerShare(snap)?.first ?: "AirPods Cover")
            .setContentText(words.lines(snap).first)
            .setContentIntent(openIntent())
            .setOngoing(true)
            .build()
    }

    /**
     * One UI only lets a third-party Live Update reach the Now Bar and the AOD if the app
     * is on Samsung's allowlist, if the notification is marked as an "automation" (then
     * One UI credits it to Gemini, with Gemini's icon), or if the Secure setting
     * `enable_notification_nowbar_test` is 1 (a Samsung test switch; with it on, standard
     * Live Updates are promoted, with this app's own name and icon). Read from One UI 9's
     * SystemUI (NotificationEntry.isPromotedState).
     */
    private fun nowBarTestOn() = runCatching {
        android.provider.Settings.Secure.getInt(contentResolver, "enable_notification_nowbar_test", 0) == 1
    }.getOrDefault(false)

    private fun samsungLiveExtras() = Bundle().apply {
        val k = "android.ongoingActivityNoti."
        if (!nowBarTestOn()) putBoolean(k + "automation", true)
    }

    /** The Live Update, only while the case is charging. */
    private fun live(snap: Snapshot): Notification {
        val words = CoverText(this)
        val open = openIntent()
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
            .addExtras(samsungLiveExtras())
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
        if (instance === this) instance = null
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
        private const val LIVE_ID = 3

        /** An activity of this app is on screen (then the popup mustn't trim the renderer). */
        @Volatile var uiVisible = false

        /** The running service (same process), for the UI to reach the AAP session. */
        @Volatile var instance: CoverService? = null
            private set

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
                .onFailure { android.util.Log.w("CoverService", "couldn't start", it) }
        }
    }
}
