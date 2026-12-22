package com.smackanoodle.airpodscover

import org.json.JSONObject

/** Thin JNI wrapper around the Rust `podcore` crate, which owns all state and math. */
object Core {
    init { System.loadLibrary("podcore") }

    @JvmStatic external fun nativeInit(statePath: String)
    @JvmStatic external fun nativeAdvert(data: ByteArray, nowMs: Long): Boolean
    @JvmStatic external fun nativeSetLevel(pct: Int, nowMs: Long)
    @JvmStatic external fun nativeStart(nowMs: Long): Boolean
    @JvmStatic external fun nativeStop(nowMs: Long)
    @JvmStatic external fun nativePowerShare(txEvent: Int, nowMs: Long): Boolean
    @JvmStatic external fun nativeAap(packet: ByteArray, nowMs: Long): Boolean
    @JvmStatic external fun nativeAapHello(index: Int): ByteArray?
    @JvmStatic external fun nativeSnapshot(nowMs: Long): String?

    fun snapshot(now: Long = System.currentTimeMillis()): Snapshot =
        Snapshot.parse(nativeSnapshot(now))
}

enum class Phase { UNKNOWN, IDLE, CHARGING, FULL }

enum class PowerShare { UNKNOWN, OFF, WAITING, SHARING }

data class Snapshot(
    val phase: Phase,
    val casePct: Double?,
    val estimated: Boolean,
    val fullAtMs: Long?,
    val remainingS: Long?,
    val readingAtMs: Long?,
    val readingManual: Boolean,
    val readingExact: Boolean,
    val readingStale: Boolean,
    val sessionStartedMs: Long?,
    val powerShare: PowerShare,
    val powerShareSinceMs: Long?,
    val powerShareOtherBits: Int,
) {
    companion object {
        val EMPTY = Snapshot(Phase.UNKNOWN, null, false, null, null, null, false, false, false, null, PowerShare.UNKNOWN, null, 0)

        fun parse(json: String?): Snapshot {
            if (json.isNullOrEmpty()) return EMPTY
            return runCatching {
                val o = JSONObject(json)
                fun optLong(k: String) = if (o.isNull(k)) null else o.getLong(k)
                Snapshot(
                    phase = when (o.optString("phase")) {
                        "idle" -> Phase.IDLE
                        "charging" -> Phase.CHARGING
                        "full" -> Phase.FULL
                        else -> Phase.UNKNOWN
                    },
                    casePct = if (o.isNull("case_pct")) null else o.getDouble("case_pct"),
                    estimated = o.optBoolean("estimated"),
                    fullAtMs = optLong("full_at_ms"),
                    remainingS = optLong("remaining_s"),
                    readingAtMs = optLong("reading_at_ms"),
                    readingManual = o.optBoolean("reading_manual"),
                    readingExact = o.optBoolean("reading_exact"),
                    readingStale = o.optBoolean("reading_stale"),
                    sessionStartedMs = optLong("session_started_ms"),
                    powerShare = when (o.optString("power_share")) {
                        "off" -> PowerShare.OFF
                        "waiting" -> PowerShare.WAITING
                        "sharing" -> PowerShare.SHARING
                        else -> PowerShare.UNKNOWN
                    },
                    powerShareSinceMs = optLong("power_share_since_ms"),
                    powerShareOtherBits = o.optInt("power_share_other_bits"),
                )
            }.getOrDefault(EMPTY)
        }
    }
}
