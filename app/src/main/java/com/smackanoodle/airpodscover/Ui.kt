package com.smackanoodle.airpodscover

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

const val CARD = 0xFF1C1C1E.toInt()
const val TEXT = 0xFFF2F2F7.toInt()
const val SUBTLE = 0xFF9A9AA0.toInt()
const val ACCENT = 0xFF0A84FF.toInt()
const val RED = 0xFFFF6961.toInt()

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

fun Context.text(s: CharSequence = "", size: Float = 15f, color: Int = TEXT, bold: Boolean = false) =
    TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

/** A rounded pill button: filled when [primary], otherwise a dark tint. */
fun Context.pillButton(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 15f
    setTextColor(if (primary) Color.WHITE else TEXT)
    stateListAnimator = null
    val bg = rounded(if (primary) ACCENT else 0xFF2C2C2E.toInt(), dp(22).toFloat())
    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null)
    minHeight = dp(44)
    minimumHeight = dp(44)
    setPadding(dp(18), 0, dp(18), 0)
    setOnClickListener { onClick() }
}

fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
    LinearLayout.LayoutParams(w, h, weight)

fun LinearLayout.LayoutParams.margins(l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) = apply { setMargins(l, t, r, b) }

/** One battery: a ring with the % inside, a label under it, a bolt while charging. */
class RingView(context: Context, private val label: String) : View(context) {
    private var pct: Int? = null
    private var charging = false
    private var note: String? = null
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF3A3A3C.toInt() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SUBTLE; textAlign = Paint.Align.CENTER }
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bolt = Path()
    private val box = RectF()

    fun set(pct: Int?, charging: Boolean, note: String? = null) {
        if (pct == this.pct && charging == this.charging && note == this.note) return
        this.pct = pct
        this.charging = charging
        this.note = note
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val size = context.dp(92)
        setMeasuredDimension(resolveSize(size, w), resolveSize(size + context.dp(22), h))
    }

    override fun onDraw(canvas: Canvas) {
        val labelH = context.dp(22)
        val d = minOf(width, height - labelH).toFloat()
        val stroke = d * 0.08f
        track.strokeWidth = stroke
        arc.strokeWidth = stroke
        val cx = width / 2f
        val cy = d / 2f
        val r = d / 2 - stroke
        box.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawOval(box, track)
        val p = pct
        if (p != null) {
            arc.color = when {
                charging -> GREEN
                p <= 20 -> RED
                else -> TEXT
            }
            canvas.drawArc(box, -90f, 360f * p.coerceIn(0, 100) / 100f, false, arc)
        }
        big.textSize = d * 0.24f
        canvas.drawText(p?.let { "$it%" } ?: "–", cx, cy + big.textSize * 0.35f, big)
        if (charging) drawBolt(canvas, cx, cy + r * 0.55f, d * 0.12f)
        small.textSize = context.dp(13).toFloat()
        canvas.drawText(note ?: label, cx, d + labelH * 0.75f, small)
    }

    private fun drawBolt(canvas: Canvas, x: Float, y: Float, size: Float) {
        val s = size / 10f
        bolt.reset()
        bolt.moveTo(x + 1.2f * s, y - 5f * s)
        bolt.lineTo(x - 3f * s, y + 0.8f * s)
        bolt.lineTo(x - 0.2f * s, y + 0.8f * s)
        bolt.lineTo(x - 1.2f * s, y + 5f * s)
        bolt.lineTo(x + 3f * s, y - 0.8f * s)
        bolt.lineTo(x + 0.2f * s, y - 0.8f * s)
        bolt.close()
        boltPaint.color = GREEN
        canvas.drawPath(bolt, boltPaint)
    }
}

/** Left, case and right batteries side by side. */
class BatteryRow(context: Context) : LinearLayout(context) {
    private val left = RingView(context, "Left")
    private val case = RingView(context, "Case")
    private val right = RingView(context, "Right")

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        for (v in listOf(left, case, right)) addView(v, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    fun set(b: Buds) {
        fun note(side: String, bud: Bud) = when {
            bud.inEar == true -> "$side · in ear"
            bud.inCase == false -> "$side · out"
            else -> side
        }
        left.set(b.left.pct, b.left.charging, note("Left", b.left))
        right.set(b.right.pct, b.right.charging, note("Right", b.right))
        case.set(b.case?.pct, b.case?.charging == true)
    }
}

/** "L 80% · R 70% · Case 90%" for notifications. */
fun Buds.summary(): String = listOfNotNull(
    left.pct?.let { "L $it%" + if (left.charging) "⚡" else "" },
    right.pct?.let { "R $it%" + if (right.charging) "⚡" else "" },
    case?.let { "Case ${it.pct}%" + if (it.charging) "⚡" else "" },
).joinToString(" · ").ifEmpty { "No levels yet" }
