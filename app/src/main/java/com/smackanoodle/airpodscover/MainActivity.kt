package com.smackanoodle.airpodscover

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

class MainActivity : Activity() {
    private lateinit var view: AodView
    private lateinit var powerShare: PowerShareMonitor
    private val onChange: () -> Unit = { refresh() }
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
        // The service scans and runs the core; this only redraws when it says so.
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
        CoverService.uiVisible = true
        powerShare.start() // before the first draw, so the indicator is current
        ui.removeCallbacks(tick)
        tick.run()
        Changes.listen(onChange)
    }

    override fun onPause() {
        CoverService.uiVisible = false
        ui.removeCallbacks(tick)
        Changes.unlisten(onChange)
        powerShare.stop()
        super.onPause()
    }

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
    }
}
