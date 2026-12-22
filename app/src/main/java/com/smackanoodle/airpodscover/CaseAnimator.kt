package com.smackanoodle.airpodscover

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View

/**
 * Plays the case animation. The pose graph and timing live in the Rust core (it follows
 * the buds as AAP reports them); this only ticks it while it's busy and decodes frames.
 * Frames are the Decky plugin's renders of "Airpods II gen." by Satanmanjoke (CC BY 4.0).
 */
object CaseAnimator {
    private val ui = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    private var app: Context? = null
    private var loaded = false
    private var running = false
    private var frameMs = 33L
    private val cache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun init(context: Context) {
        if (loaded) return
        app = context.applicationContext
        val json = runCatching { context.assets.open("frames/animation.json").bufferedReader().use { it.readText() } }
            .getOrNull() ?: return
        loaded = Core.nativeAnimLoad(json)
        frameMs = 1000L / Core.nativeAnimFps().coerceIn(1, 120)
    }

    /** Call after anything changed the core: starts ticking if the player has work. */
    fun kick() = ui.post {
        if (!running && Core.nativeAnimBusy()) {
            running = true
            ui.post(step)
        }
        fire()
    }

    private val step = object : Runnable {
        override fun run() {
            if (Core.nativeAnimStep(System.currentTimeMillis())) fire()
            if (Core.nativeAnimBusy()) ui.postDelayed(this, frameMs) else running = false
        }
    }

    private fun fire() = listeners.toList().forEach { it() }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) {
        listeners -= l
        // Nothing shows the case any more (popup gone, app closed): drop decoded frames.
        if (listeners.isEmpty()) cache.evictAll()
    }

    fun frame(): Bitmap? {
        val path = Core.nativeAnimFrame() ?: return null
        cache.get(path)?.let { return it }
        val bmp = runCatching { app?.assets?.open("frames/$path")?.use(BitmapFactory::decodeStream) }.getOrNull()
            ?: return null
        cache.put(path, bmp)
        return bmp
    }
}

/** Draws the current case frame, scaled to fit. */
class CaseView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dst = RectF()
    private val src = Rect()
    private val onFrame: () -> Unit = { invalidate() }

    init { CaseAnimator.init(context) }

    // Follow the animation only while actually on screen (an app in the background keeps
    // its views attached), so the frame cache can be dropped when nothing shows it.
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            CaseAnimator.listen(onFrame)
            CaseAnimator.kick()
        } else {
            CaseAnimator.unlisten(onFrame)
        }
    }

    override fun onDetachedFromWindow() {
        CaseAnimator.unlisten(onFrame)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = CaseAnimator.frame() ?: return
        src.set(0, 0, bmp.width, bmp.height)
        val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val w = bmp.width * scale
        val h = bmp.height * scale
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(bmp, src, dst, paint)
    }
}
