package com.smackanoodle.airpodscover

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.format.DateFormat
import android.view.MotionEvent
import android.view.View
import java.util.Calendar
import kotlin.math.min

/**
 * Always-on style cover screen: black background, thin dim text, a level ring for the
 * case, and the content drifting a few pixels every minute against burn-in.
 * Tap to show controls (-5, start/stop, +5); they hide again after a few seconds.
 */
class AodView(
    context: Context,
    private val onAdjust: (Int) -> Unit,
    private val onToggle: () -> Unit,
    private val onControlsShown: (Boolean) -> Unit,
) : View(context) {

    private var snap = Snapshot.EMPTY
    private var controls = false
    private val hideControls = Runnable { setControls(false) }

    private val text = 0xFFD2D2D2.toInt()
    private val dim = 0xFF7A7A7A.toInt()
    private val track = 0xFF1C1C1C.toInt()
    private val charging = GREEN

    private fun paint(color: Int, face: Typeface = Typeface.DEFAULT) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            typeface = face
            textAlign = Paint.Align.CENTER
        }

    private val thin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val clockPaint = paint(text, thin)
    private val datePaint = paint(dim, light)
    private val pctPaint = paint(text, light)
    private val smallPaint = paint(dim, light)
    private val statusPaint = paint(text, light)
    private val ringTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = track }
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = dim }
    private val sharePill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shareText = paint(text, light)
    private val shareRect = RectF()
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bolt = Path()

    /** A flat lightning bolt, `size` tall, centred on (x, y): no colour emoji on an AOD. */
    private fun drawBolt(canvas: Canvas, x: Float, y: Float, size: Float, color: Int) {
        val s = size / 10f
        bolt.reset()
        bolt.moveTo(x + 1.2f * s, y - 5f * s)
        bolt.lineTo(x - 3f * s, y + 0.8f * s)
        bolt.lineTo(x - 0.2f * s, y + 0.8f * s)
        bolt.lineTo(x - 1.2f * s, y + 5f * s)
        bolt.lineTo(x + 3f * s, y - 0.8f * s)
        bolt.lineTo(x + 0.2f * s, y - 0.8f * s)
        bolt.close()
        boltPaint.color = color
        canvas.drawPath(bolt, boltPaint)
    }
    private val pills = Array(3) { RectF() }
    private val arc = RectF()

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun update(s: Snapshot) {
        snap = s
        invalidate()
    }

    private fun setControls(show: Boolean) {
        if (controls == show) return
        controls = show
        removeCallbacks(hideControls)
        if (show) postDelayed(hideControls, 6000)
        onControlsShown(show)
        invalidate()
    }

    private val words = CoverText(context)

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = min(w, h)
        val cal = Calendar.getInstance()
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val drift = u * 0.012f
        val dx = if (controls) 0f else ((minute * 7) % 21 - 10) / 10f * drift
        val dy = if (controls) 0f else ((minute * 11) % 21 - 10) / 10f * drift
        canvas.save()
        canvas.translate(dx, dy)
        val cx = w / 2

        // Clock and date
        clockPaint.textSize = u * 0.24f
        canvas.drawText(DateFormat.getTimeFormat(context).format(cal.time).replace(AM_PM, ""),
            cx, h * 0.22f, clockPaint)
        datePaint.textSize = u * 0.05f
        canvas.drawText(DateFormat.format("EEE, MMM d", cal).toString(), cx, h * 0.29f, datePaint)

        drawPowerShare(canvas, cx, h * 0.37f, u)

        // Case ring
        val r = u * 0.14f
        val cy = h * 0.59f
        val stroke = u * 0.02f
        ringTrack.strokeWidth = stroke
        ringFill.strokeWidth = stroke
        arc.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawOval(arc, ringTrack)
        val pct = snap.casePct
        ringFill.color = words.ringColor(snap)
        if (pct != null && pct > 0) canvas.drawArc(arc, -90f, (pct / 100.0 * 360).toFloat(), false, ringFill)
        pctPaint.textSize = u * 0.085f
        canvas.drawText(words.pct(snap), cx, cy + pctPaint.textSize * 0.2f, pctPaint)
        smallPaint.textSize = u * 0.036f
        val labelY = cy + pctPaint.textSize * 0.2f + smallPaint.textSize * 1.4f
        if (snap.phase == Phase.CHARGING) {
            val lw = smallPaint.measureText("case")
            canvas.drawText("case", cx - smallPaint.textSize * 0.45f, labelY, smallPaint)
            drawBolt(canvas, cx + lw / 2 + smallPaint.textSize * 0.15f, labelY - smallPaint.textSize * 0.35f,
                smallPaint.textSize, charging)
        } else {
            canvas.drawText("case", cx, labelY, smallPaint)
        }

        // Status, or controls
        if (controls) {
            drawControls(canvas, w, h, u)
        } else {
            val (status, source) = words.lines(snap)
            statusPaint.textSize = u * 0.048f
            canvas.drawText(status, cx, h * 0.82f, statusPaint)
            smallPaint.textSize = u * 0.034f
            if (source.isNotEmpty()) canvas.drawText(source, cx, h * 0.88f, smallPaint)
        }
        canvas.restore()
    }

    /** The headline indicator: is the phone's reverse wireless charging on, and in use? */
    private fun drawPowerShare(canvas: Canvas, cx: Float, cy: Float, u: Float) {
        val (label, color) = words.powerShare(snap) ?: return
        shareText.textSize = u * 0.045f
        shareText.color = color
        sharePill.color = color
        sharePill.alpha = 0x90
        sharePill.strokeWidth = u * 0.005f
        val withBolt = snap.powerShare == PowerShare.SHARING
        val boltW = if (withBolt) shareText.textSize * 0.9f else 0f
        val tw = shareText.measureText(label) + boltW
        val ph = u * 0.085f
        shareRect.set(cx - tw / 2 - ph * 0.6f, cy - ph / 2, cx + tw / 2 + ph * 0.6f, cy + ph / 2)
        canvas.drawRoundRect(shareRect, ph / 2, ph / 2, sharePill)
        if (withBolt) drawBolt(canvas, cx - tw / 2 + boltW * 0.4f, cy, shareText.textSize, color)
        canvas.drawText(label, cx + boltW / 2, cy + shareText.textSize * 0.35f, shareText)
    }

    private fun drawControls(canvas: Canvas, w: Float, h: Float, u: Float) {
        val pw = u * 0.2f
        val ph = u * 0.11f
        val gap = u * 0.05f
        val top = h * 0.76f
        val labels = arrayOf(
            "−5",
            if (snap.phase == Phase.CHARGING || snap.phase == Phase.FULL) "Stop" else "Start",
            "+5",
        )
        val total = pw * 3 + gap * 2
        var left = (w - total) / 2
        pillPaint.strokeWidth = u * 0.006f
        statusPaint.textSize = u * 0.05f
        for (i in 0..2) {
            pills[i].set(left, top, left + pw, top + ph)
            canvas.drawRoundRect(pills[i], ph / 2, ph / 2, pillPaint)
            canvas.drawText(labels[i], pills[i].centerX(), pills[i].centerY() + statusPaint.textSize * 0.35f, statusPaint)
            left += pw + gap
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked != MotionEvent.ACTION_UP) return true
        if (!controls) {
            setControls(true)
            return true
        }
        val hit = pills.indexOfFirst { it.contains(e.x, e.y) }
        when (hit) {
            0 -> onAdjust(-5)
            1 -> onToggle()
            2 -> onAdjust(5)
            else -> {
                setControls(false)
                return true
            }
        }
        // Keep controls up while the user is still adjusting.
        removeCallbacks(hideControls)
        postDelayed(hideControls, 6000)
        performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        removeCallbacks(hideControls)
        super.onDetachedFromWindow()
    }

    private companion object {
        val AM_PM = Regex("\\s?[AaPp][Mm]$")
    }
}
