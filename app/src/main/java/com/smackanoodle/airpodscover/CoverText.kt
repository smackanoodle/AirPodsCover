package com.smackanoodle.airpodscover

import android.content.Context
import android.text.format.DateFormat
import java.io.File
import java.util.Date
import kotlin.math.roundToInt

const val GREEN = 0xFF4CC38A.toInt()
const val BLUE = 0xFF7FC8F0.toInt()
const val GREY = 0xFF8A8A8A.toInt()
const val AMBER = 0xFFE0B050.toInt()

/** Wording shared by the full-screen view and the FlexWindow widget. */
class CoverText(private val context: Context) {
    fun time(ms: Long): String = DateFormat.getTimeFormat(context).format(Date(ms))

    fun duration(s: Long): String {
        val m = ((s + 59) / 60).toInt()
        return if (m >= 60) "${m / 60} h ${m % 60} m" else "$m min"
    }

    private fun ago(ms: Long): String {
        val m = ((System.currentTimeMillis() - ms) / 60000).coerceAtLeast(0)
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            m < 48 * 60 -> "${m / 60} h ago"
            else -> "${m / 1440} days ago"
        }
    }

    /** Status line and the smaller source line under it. */
    fun lines(snap: Snapshot): Pair<String, String> {
        val read = snap.readingAtMs
        val source = when {
            read == null -> ""
            snap.readingManual -> "Level set by hand ${ago(read)}"
            snap.readingExact -> "Case read exactly ${ago(read)}"
            else -> "Case last read ${ago(read)} (rough)"
        }
        return when (snap.phase) {
            Phase.UNKNOWN -> "Open the lid near the phone" to "or use +5 / −5 to set the level"
            Phase.IDLE -> "Not charging" to source
            Phase.CHARGING -> if (snap.casePct == null) {
                "Open the lid once to read the level" to "or use +5 / −5 to set it"
            } else {
                val eta = snap.fullAtMs?.let { "Full ≈ ${time(it)}" } ?: "Charging"
                val left = snap.remainingS?.let { " · ${duration(it)}" } ?: ""
                (eta + left) to "Estimate · $source".trimEnd(' ', '·')
            }
            Phase.FULL -> "Full (est.) since ${snap.fullAtMs?.let(::time) ?: "—"}" to source
        }
    }

    /** PowerShare pill: label and colour, or null when there's nothing to say. */
    fun powerShare(snap: Snapshot): Pair<String, Int>? = when {
        snap.powerShareOtherBits != 0 && snap.powerShare != PowerShare.SHARING ->
            "PowerShare stopped (0x%X)".format(snap.powerShareOtherBits) to AMBER
        else -> when (snap.powerShare) {
            PowerShare.UNKNOWN -> null
            PowerShare.OFF -> "PowerShare off" to GREY
            PowerShare.WAITING -> "PowerShare on · nothing on back" to AMBER
            PowerShare.SHARING -> {
                val mins = snap.powerShareSinceMs?.let { (System.currentTimeMillis() - it) / 60000 } ?: 0
                "Sharing power" + (if (mins > 0) " · ${duration(mins * 60)}" else "") to GREEN
            }
        }
    }

    fun pct(snap: Snapshot): String =
        snap.casePct?.let { (if (snap.estimated && snap.phase == Phase.CHARGING) "~" else "") + "${it.toInt()}%" } ?: "--"

    fun ringColor(snap: Snapshot): Int = when (snap.phase) {
        Phase.CHARGING -> GREEN
        Phase.FULL -> BLUE
        else -> GREY
    }
}

/** State changes shared by the activity, the widget buttons and the service. */
object Actions {
    fun init(context: Context) = Core.nativeInit(File(context.filesDir, "state.json").path)

    fun adjust(delta: Int) {
        val now = System.currentTimeMillis()
        val cur = Core.snapshot(now).casePct
        val pct = if (cur == null) 50 else (cur.roundToInt() + delta).coerceIn(0, 100)
        Core.nativeSetLevel(pct, now)
    }

    fun toggle() {
        val now = System.currentTimeMillis()
        when (Core.snapshot(now).phase) {
            Phase.CHARGING, Phase.FULL -> Core.nativeStop(now)
            else -> if (!Core.nativeStart(now)) {
                // Nothing read yet: start from a middling guess the user can correct with ±5.
                Core.nativeSetLevel(50, now)
                Core.nativeStart(now)
            }
        }
    }
}
