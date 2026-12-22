package com.smackanoodle.airpodscover

import org.json.JSONArray
import org.json.JSONObject

/** Thin JNI wrapper around the Rust `podcore` crate, which owns all state and math. */
object Core {
    init { System.loadLibrary("podcore") }

    @JvmStatic external fun nativeInit(statePath: String)
    @JvmStatic external fun nativeAdvert(data: ByteArray, addr: String, rssi: Int, nowMs: Long): Boolean
    @JvmStatic external fun nativeSetLevel(pct: Int, nowMs: Long)
    @JvmStatic external fun nativeStart(nowMs: Long): Boolean
    @JvmStatic external fun nativeStop(nowMs: Long)
    @JvmStatic external fun nativePowerShare(txEvent: Int, nowMs: Long): Boolean
    @JvmStatic external fun nativeAap(packet: ByteArray, nowMs: Long): Boolean
    @JvmStatic external fun nativeAapHello(index: Int): ByteArray?
    @JvmStatic external fun nativeSnapshot(nowMs: Long): String?
    @JvmStatic external fun nativeAapState(state: Int, nowMs: Long)
    @JvmStatic external fun nativeLink(up: Boolean, nowMs: Long)
    @JvmStatic external fun nativeSetPaired(mac: String)
    @JvmStatic external fun nativeSetBonded(macs: String)
    @JvmStatic external fun nativeTick(nowMs: Long): Boolean
    @JvmStatic external fun nativeEvents(): String?
    @JvmStatic external fun nativeBuds(): String?
    @JvmStatic external fun nativeConfig(json: String)
    @JvmStatic external fun nativeSetting(id: Int, d1: Int, d2: Int): ByteArray?
    @JvmStatic external fun nativeAnimLoad(json: String): Boolean
    @JvmStatic external fun nativeAnimStep(nowMs: Long): Boolean
    @JvmStatic external fun nativeAnimBusy(): Boolean
    @JvmStatic external fun nativeAnimFrame(): String?
    @JvmStatic external fun nativeAnimFps(): Int

    fun buds(): Buds = Buds.parse(nativeBuds())

    fun config(vararg pairs: Pair<String, Any>) = nativeConfig(JSONObject(pairs.toMap()).toString())

    /** Things the core wants done (see podcore's `pods::Ev`). */
    fun events(): List<JSONObject> {
        val arr = runCatching { JSONArray(nativeEvents() ?: "[]") }.getOrNull() ?: return emptyList()
        return List(arr.length()) { arr.getJSONObject(it) }
    }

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

data class Bud(val pct: Int?, val charging: Boolean, val inEar: Boolean?, val inCase: Boolean?)

data class Level(val pct: Int, val charging: Boolean)

/** The buds' live state, from podcore's `pods::View`. */
data class Buds(
    val caseOpen: Boolean,
    val linked: Boolean,
    val aap: Boolean,
    val paired: Boolean,
    val needsPairing: Boolean,
    val model: String?,
    val advertAddr: String?,
    val left: Bud,
    val right: Bud,
    val case: Level?,
    val exact: Boolean,
    val budsOut: List<Boolean>?,
    val noise: Int?,
    /** Reported AAP settings: id -> [d1, d2]. */
    val settings: Map<Int, IntArray>,
    val info: List<String>?,
    val config: JSONObject,
) {
    val name: String get() = info?.firstOrNull() ?: model ?: "AirPods"

    companion object {
        private val NO_BUD = Bud(null, false, null, null)
        val EMPTY = Buds(false, false, false, false, false, null, null, NO_BUD, NO_BUD, null, false, null, null,
            emptyMap(), null, JSONObject())

        fun parse(json: String?): Buds {
            if (json.isNullOrEmpty()) return EMPTY
            return runCatching {
                val o = JSONObject(json)
                fun optInt(x: JSONObject, k: String) = if (x.isNull(k)) null else x.getInt(k)
                fun optBool(x: JSONObject, k: String) = if (x.isNull(k)) null else x.getBoolean(k)
                fun bud(k: String) = o.getJSONObject(k).let {
                    Bud(optInt(it, "pct"), it.optBoolean("charging"), optBool(it, "in_ear"), optBool(it, "in_case"))
                }
                val settings = o.optJSONObject("settings")?.let { st ->
                    st.keys().asSequence().associate { k ->
                        val v = st.getJSONArray(k)
                        k.toInt(16) to intArrayOf(v.getInt(0), v.getInt(1))
                    }
                }.orEmpty()
                Buds(
                    caseOpen = o.optBoolean("case_open"),
                    linked = o.optBoolean("linked"),
                    aap = o.optBoolean("aap"),
                    paired = o.optBoolean("paired"),
                    needsPairing = o.optBoolean("needs_pairing"),
                    model = o.optString("model").takeIf { !o.isNull("model") && it.isNotEmpty() },
                    advertAddr = o.optString("advert_addr").takeIf { !o.isNull("advert_addr") && it.isNotEmpty() },
                    left = bud("left"),
                    right = bud("right"),
                    case = o.optJSONObject("case")?.let { Level(it.getInt("pct"), it.optBoolean("charging")) },
                    exact = o.optBoolean("exact"),
                    budsOut = o.optJSONArray("buds_out")?.let { listOf(it.getBoolean(0), it.getBoolean(1)) },
                    noise = optInt(o, "noise"),
                    settings = settings,
                    info = o.optJSONArray("info")?.let { a -> List(a.length()) { a.getString(it) } },
                    config = o.optJSONObject("config") ?: JSONObject(),
                )
            }.getOrDefault(EMPTY)
        }
    }
}
