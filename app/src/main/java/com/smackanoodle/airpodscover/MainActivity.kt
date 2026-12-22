package com.smackanoodle.airpodscover

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

class MainActivity : Activity() {
    private lateinit var view: AodView
    private lateinit var scanner: PodScanner
    private lateinit var powerShare: PowerShareMonitor
    private var askedPermissions = false
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            // Wake again just after the next minute boundary.
            val now = System.currentTimeMillis()
            ui.postDelayed(this, 60_000 - now % 60_000 + 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dim(true)

        Actions.init(this)
        auto = intent.getBooleanExtra(EXTRA_AUTO, false)
        CoverService.start(this, always = true)
        view = AodView(this, ::adjust, ::toggle) { shown -> dim(!shown) }
        setContentView(view)
        scanner = PodScanner(this) { ui.post { CoverService.instance?.suite?.changed(); refreshAll() } }
        powerShare = PowerShareMonitor(this) { ui.post(::refresh) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        powerShare.start() // before the first draw, so the indicator is current
        ui.removeCallbacks(tick)
        tick.run()
        when {
            hasPermissions() -> scanner.start()
            !askedPermissions -> {
                askedPermissions = true // once per launch, so a denial doesn't loop
                requestPermissions(PERMISSIONS, 1)
            }
        }
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        scanner.stop()
        powerShare.stop()
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasPermissions()) scanner.start()
    }

    private fun hasPermissions() =
        PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** AOD-level brightness while idle; normal brightness while the controls are up. */
    private fun dim(on: Boolean) {
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.06f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    /** Opened by PowerShare starting: close again once PowerShare is switched off. */
    private var auto = false

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        auto = auto || intent.getBooleanExtra(EXTRA_AUTO, false)
    }

    private fun refresh() {
        val snap = Core.snapshot()
        if (auto && snap.powerShare == PowerShare.OFF) {
            finish()
            return
        }
        view.update(snap)
    }

    private fun refreshAll() {
        refresh()
        CoverWidget.updateAll(this)
    }

    private fun adjust(delta: Int) {
        Actions.adjust(delta)
        refreshAll()
    }

    private fun toggle() {
        Actions.toggle()
        refreshAll()
    }

    companion object {
        const val EXTRA_AUTO = "auto"
        // Scan only, with neverForLocation: no location permission. Android may filter
        // some beacon-like adverts for such apps; the estimate copes with missed reads.
        // Notifications: the Live Update is what reaches the locked cover screen.
        private val PERMISSIONS = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT, // AAP: exact levels while the lid is open
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
