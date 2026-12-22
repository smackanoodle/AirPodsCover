package com.smackanoodle.airpodscover

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The "case opened" card: slides up from the bottom of whichever screen is on (cover
 * or main), plays the case animation as the buds come out, shows the three batteries,
 * and offers Pair (unpaired case) or Connect. Swipe it down or tap ✕ to dismiss; it
 * also leaves by itself a few seconds after things settle, or when the lid shuts.
 *
 * Android only allows this with "Display over other apps"; without it, a heads-up
 * notification is posted instead. Overlays never cover the lock screen.
 */
class Popup(private val context: Context, private val aap: () -> AapClient?) {
    private val ui = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var card: LinearLayout? = null
    private var title: TextView? = null
    private var batteries: BatteryRow? = null
    private var status: TextView? = null
    private var action: android.widget.Button? = null
    private var pairStatus: String? = null
    private var leaving = false

    val showing get() = root != null

    fun canShow() = Settings.canDrawOverlays(context)

    fun open(buds: Buds) {
        if (!canShow()) return
        ui.removeCallbacks(autoHide)
        if (root == null) build()
        update(buds)
        scheduleHide(buds)
    }

    /** Lid shut: let the lid animation play, then leave. */
    fun lidClosed() {
        if (root == null) return
        ui.removeCallbacks(autoHide)
        hideWaits = 0
        ui.postDelayed(autoHide, 1400)
    }

    fun update(buds: Buds) {
        if (root == null) return
        title?.text = buds.name
        batteries?.set(buds)
        val label: String
        val primary: Boolean
        val onTap: () -> Unit
        when {
            buds.needsPairing -> {
                status?.text = pairStatus ?: "These AirPods aren't paired with this phone."
                label = if (BudControl.pairing != null) "Pairing…" else "Pair"
                primary = true
                onTap = { pair(buds) }
            }
            buds.linked -> {
                status?.text = when {
                    buds.aap -> "Connected"
                    else -> "Connected · levels from the case broadcast"
                }
                label = "Done"
                primary = false
                onTap = { hide() }
            }
            else -> {
                status?.text = if (buds.paired) "Not connected" else "Case open nearby"
                label = "Connect"
                primary = true
                onTap = { BudControl.connect(context, aap()?.device(), true); hide() }
            }
        }
        action?.apply {
            text = label
            isEnabled = BudControl.pairing == null
            setOnClickListener { onTap() }
            background = rounded(if (primary) ACCENT else 0xFF2C2C2E.toInt(), context.dp(22).toFloat())
        }
        if (buds.aap || buds.linked) scheduleHide(buds)
    }

    private fun pair(buds: Buds) {
        val mac = buds.advertAddr ?: return
        ui.removeCallbacks(autoHide)
        BudControl.pair(context, mac, { msg -> ui.post { pairStatus = msg; update(Core.buds()) } }) { ok ->
            ui.post {
                if (ok) {
                    pairStatus = null
                    aap()?.start()
                    ui.postDelayed(autoHide, 4000)
                }
                update(Core.buds())
            }
        }
        update(buds)
    }

    /** Leave a few seconds after the animation settles; stay while pairing is needed. */
    private fun scheduleHide(buds: Buds) {
        ui.removeCallbacks(autoHide)
        hideWaits = 0
        if (buds.needsPairing || BudControl.pairing != null) {
            ui.postDelayed(autoHide, 60_000)
        } else {
            ui.postDelayed(autoHide, 7000)
        }
    }

    // Waits for the case animation to settle, but never longer than a few seconds.
    private var hideWaits = 0
    private val autoHide = object : Runnable {
        override fun run() {
            if (Core.nativeAnimBusy() && hideWaits++ < 8) ui.postDelayed(this, 500) else hide()
        }
    }

    private fun display(): Display? {
        val dm = context.getSystemService(DisplayManager::class.java)
        val on = dm.displays.filter { it.state == Display.STATE_ON }
        return on.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY } ?: on.firstOrNull() ?: dm.getDisplay(Display.DEFAULT_DISPLAY)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun build() {
        val disp = display() ?: return
        val ctx = context.createDisplayContext(disp)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val w = ctx.getSystemService(WindowManager::class.java)
        val small = disp.let { val m = android.util.DisplayMetrics(); @Suppress("DEPRECATION") it.getRealMetrics(m); m.heightPixels < ctx.dp(600) }

        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, ctx.dp(28).toFloat())
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(18))
            elevation = ctx.dp(12).toFloat()
        }
        val header = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        val t = ctx.text("AirPods", 19f, bold = true)
        header.addView(t, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ctx.text("✕", 20f, SUBTLE).apply {
            setPadding(ctx.dp(12), ctx.dp(4), ctx.dp(4), ctx.dp(4))
            setOnClickListener { hide() }
        })
        c.addView(header)
        c.addView(CaseView(ctx), lp(h = ctx.dp(if (small) 120 else 170)).margins(t = ctx.dp(4)))
        val b = BatteryRow(ctx)
        c.addView(b, lp().margins(t = ctx.dp(6)))
        val s = ctx.text("", 14f, SUBTLE).apply { gravity = Gravity.CENTER }
        c.addView(s, lp().margins(t = ctx.dp(8)))
        val a = ctx.pillButton("Done") { hide() }
        c.addView(a, lp().margins(t = ctx.dp(12)))

        val r = FrameLayout(ctx)
        r.addView(c, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(ctx.dp(10), 0, ctx.dp(10), ctx.dp(16)) })

        // Swipe down to dismiss.
        var downY = 0f
        c.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; ui.removeCallbacks(autoHide); true }
                MotionEvent.ACTION_MOVE -> { v.translationY = (e.rawY - downY).coerceAtLeast(0f); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (v.translationY > v.height / 4f) hide()
                    else { v.animate().translationY(0f).setDuration(150).start(); ui.postDelayed(autoHide, 5000) }
                    true
                }
                else -> false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            title = "AirPods"
        }
        runCatching { w.addView(r, params) }.onFailure {
            android.util.Log.w("Popup", "can't show on display ${disp.displayId}", it)
            return
        }
        android.util.Log.d("Popup", "shown on display ${disp.displayId}")
        wm = w
        root = r
        card = c
        title = t
        batteries = b
        status = s
        action = a
        leaving = false
        c.translationY = ctx.dp(400).toFloat()
        c.alpha = 0f
        c.post {
            c.translationY = c.height.toFloat() + ctx.dp(16)
            c.animate().translationY(0f).alpha(1f).setDuration(380).setInterpolator(DecelerateInterpolator(2f)).start()
        }
    }

    /** Slide out, then remove. [now] removes at once (screen off: nothing would animate). */
    fun hide(now: Boolean = false) {
        ui.removeCallbacks(autoHide)
        val r = root ?: return
        val c = card ?: return
        pairStatus = null
        if (now || !r.isShown) {
            c.animate().cancel()
            remove(r)
            return
        }
        if (leaving) return
        leaving = true
        c.animate().translationY(c.height.toFloat() + context.dp(24)).alpha(0f).setDuration(260)
            .withEndAction { remove(r) }.start()
        // If the animation never finishes (the display went off mid-way), the end action
        // never runs and the window would linger, holding a surface: remove it anyway.
        ui.postDelayed({ remove(r) }, 600)
    }

    private fun remove(r: View) {
        if (root !== r) return
        runCatching { wm?.removeView(r) }
        if (root === r) {
            root = null; card = null; title = null; batteries = null; status = null; action = null; wm = null
        }
        leaving = false
        ui.postDelayed(::releaseRenderer, 300)
    }

    /**
     * The popup is the service process's only hardware-drawn window, and Android's
     * renderer keeps its GPU context and caches (~100 MB) after the window is gone,
     * until the system asks. Ask now, the way Android does when an app's UI hides.
     */
    private fun releaseRenderer() {
        if (root != null || CoverService.uiVisible) return
        runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val global = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(wmg, null, "getInstance")
            org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(wmg, global, "trimMemory",
                android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        }.onFailure { android.util.Log.w("Popup", "couldn't release renderer memory", it) }
    }

    companion object {
        fun permissionIntent(context: Context) =
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:${context.packageName}"))
    }
}
