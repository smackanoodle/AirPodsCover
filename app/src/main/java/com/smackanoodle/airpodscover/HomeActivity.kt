package com.smackanoodle.airpodscover

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * The app's main screen: the buds (animation, batteries, connection), their settings,
 * and the app's own options. Everything shown comes from the Rust core; changes go back
 * through it (AAP settings are only offered for the ids the buds reported).
 */
class HomeActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var batteries: BatteryRow
    private lateinit var buttons: LinearLayout
    private lateinit var budSection: LinearLayout
    private lateinit var appSection: LinearLayout
    private lateinit var shareText: TextView
    private var budKey: String? = null
    private var appKey: String? = null
    private var pairStatus: String? = null
    private var asked = false
    private val onChange: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Actions.init(this)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            addView(list)
            fitsSystemWindows = true
        }
        setContentView(scroll)

        // Header card: animation, batteries, connection.
        val head = card()
        title = text("AirPods", 24f, bold = true).apply { gravity = Gravity.CENTER }
        head.addView(title)
        status = text("", 14f, SUBTLE).apply { gravity = Gravity.CENTER }
        head.addView(status, lp().margins(t = dp(2)))
        head.addView(CaseView(this), lp(h = dp(200)).margins(t = dp(6)))
        batteries = BatteryRow(this)
        head.addView(batteries, lp().margins(t = dp(4)))
        buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        head.addView(buttons, lp().margins(t = dp(12)))

        budSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(budSection)
        appSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(appSection)

        // PowerShare: the charge estimate and the cover screen display.
        val share = card()
        share.addView(heading("Charging on the phone"))
        shareText = text("", 14f, SUBTLE)
        share.addView(shareText, lp().margins(t = dp(4)))
        share.addView(toggle("Open it when PowerShare starts", "When the case starts charging on the phone. Needs \"Display over other apps\".",
            Core.buds().config.optBoolean("open_charging_screen", false)) { Core.config("open_charging_screen" to it) })
        share.addView(pillButton("Open the charging screen") {
            startActivity(Intent(this, MainActivity::class.java))
        }, lp().margins(t = dp(10)))

        val about = card()
        about.addView(text(
            "AirPods Cover is experimental. Exact levels, ear detection and settings come over AAP, " +
                "which only one app at a time can use: close other AirPods battery apps.\n\n" +
                "Case animation: \"Airpods II gen.\" by Satanmanjoke, CC BY 4.0.",
            13f, SUBTLE,
        ))
    }

    override fun onResume() {
        super.onResume()
        CoverService.uiVisible = true
        Changes.listen(onChange)
        CoverService.start(this, always = true)
        if (!asked && PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            asked = true
            requestPermissions(PERMISSIONS, 1)
        }
        appKey = null
        render()
    }

    override fun onPause() {
        CoverService.uiVisible = false
        Changes.unlisten(onChange)
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        CoverService.start(this, always = true) // picks up the new permissions
        appKey = null
        render()
    }

    private fun aap() = CoverService.instance?.aap

    private fun render() {
        val b = Core.buds()
        title.text = b.name
        status.text = pairStatus ?: when {
            b.needsPairing -> "Case open nearby, not paired with this phone"
            b.aap -> "Connected" + (if (b.exact) " · exact levels" else "")
            b.linked -> "Connected · no AAP (is another AirPods app holding it?)"
            !b.paired -> "No AirPods paired. Open the case near the phone to pair."
            b.left.pct != null || b.case != null -> "Not connected · last known levels"
            else -> "Not connected"
        }
        batteries.set(b)

        buttons.removeAllViews()
        fun add(v: View) = buttons.addView(v, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).margins(l = dp(4), r = dp(4)))
        if (b.needsPairing && b.advertAddr != null) {
            add(pillButton(if (BudControl.pairing != null) "Pairing…" else "Pair", primary = true) { pair(b) })
        } else if (b.paired) {
            if (b.linked) add(pillButton("Disconnect") { BudControl.connect(this, aap()?.device(), false) })
            else add(pillButton("Connect", primary = true) { BudControl.connect(this, aap()?.device(), true) })
        }
        add(pillButton("Bluetooth") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) })

        val key = "${b.aap}|${b.noise}|${b.info}|" + b.settings.entries.sortedBy { it.key }
            .joinToString { "${it.key}=${it.value.joinToString(",")}" } + "|" + b.config.optBoolean("ca_duck", true)
        if (key != budKey) {
            budKey = key
            buildBudSection(b)
        }
        val ak = "${Settings.canDrawOverlays(this)}|" +
            PERMISSIONS.joinToString { "${checkSelfPermission(it)}" }
        if (ak != appKey) {
            appKey = ak
            buildAppSection(b)
        }
        val snap = Core.snapshot()
        val words = CoverText(this)
        shareText.text = listOfNotNull(words.powerShare(snap)?.first, words.lines(snap).first, words.lines(snap).second.ifEmpty { null })
            .joinToString("\n")
    }

    private fun pair(b: Buds) {
        val mac = b.advertAddr ?: return
        BudControl.pair(this, mac, { msg -> runOnUiThread { pairStatus = msg; render() } }) { ok ->
            runOnUiThread {
                if (ok) {
                    pairStatus = null
                    aap()?.start()
                }
                render()
            }
        }
        render()
    }

    // ---- the buds' own settings (AAP)

    private fun setting(id: Int, d1: Int, d2: Int = 0) {
        val packet = Core.nativeSetting(id, d1, d2) ?: return
        aap()?.send(packet)
        Changes.fire()
    }

    private fun buildBudSection(b: Buds) {
        budSection.removeAllViews()
        if (b.noise != null) {
            val c = card(budSection)
            c.addView(heading("Noise control"))
            c.addView(segments(NOISE, b.noise) { setting(0x0D, it) }, lp().margins(t = dp(8)))
        }
        val st = b.settings
        if (st.isEmpty() && b.info == null) return
        val c = card(budSection)
        c.addView(heading("AirPods settings"))
        b.info?.let { info ->
            val desc = listOfNotNull(info.getOrNull(1)?.let { "Model $it" }, info.getOrNull(4)?.let { "firmware $it" })
            c.addView(text(desc.joinToString(", ").ifEmpty { info.joinToString(" · ") }, 13f, SUBTLE), lp().margins(t = dp(2)))
        }
        fun v(id: Int, i: Int = 0) = st[id]?.getOrNull(i) ?: 0
        for ((id, label, desc) in TOGGLES) if (id in st) {
            c.addView(toggle(label, desc, v(id) == 1) { setting(id, if (it) 1 else 2) })
            if (id == 0x28 && v(id) == 1) {
                val level = b.config.optInt("ca_level", 30)
                c.addView(toggle("Lower volume while I talk", "Drops the volume to $level% while you speak.",
                    b.config.optBoolean("ca_duck", true)) { Core.config("ca_duck" to it) })
            }
        }
        for ((id, label, desc) in LEVELS) if (id in st) {
            c.addView(slider(label, desc, v(id), 0, 100, 5, { "$it" }) { setting(id, it) })
        }
        if (0x1A in st) {
            c.addView(text("Press and hold cycles through", 15f), lp().margins(t = dp(14)))
            val mask = v(0x1A)
            for ((bit, label) in CYCLE) {
                val on = mask and bit != 0
                val count = CYCLE.count { mask and it.first != 0 }
                c.addView(toggle(label, null, on, enabled = !(on && count <= 2)) {
                    setting(0x1A, if (it) mask or bit else mask and bit.inv())
                })
            }
        }
        if (0x16 in st) {
            for ((i, side) in listOf(1 to "Left", 0 to "Right")) {
                c.addView(text("$side press and hold", 15f), lp().margins(t = dp(14)))
                c.addView(segments(HOLD, v(0x16, i)) {
                    if (i == 0) setting(0x16, it, v(0x16, 1)) else setting(0x16, v(0x16, 0), it)
                }, lp().margins(t = dp(6)))
            }
        }
        for ((id, label, opts) in CHOICES) if (id in st) {
            c.addView(text(label, 15f), lp().margins(t = dp(14)))
            c.addView(segments(opts, v(id)) { setting(id, it) }, lp().margins(t = dp(6)))
        }
        val known = setOf(0x0D, 0x16, 0x1A) + TOGGLES.map { it.first } + LEVELS.map { it.first } + CHOICES.map { it.first }
        val other = st.keys.filter { it !in known }.sorted()
        if (other.isNotEmpty()) {
            c.addView(text("Other reported settings: " + other.joinToString(" ") { id ->
                "%02x=%02x%02x".format(id, v(id), v(id, 1))
            }, 12f, SUBTLE), lp().margins(t = dp(14)))
        }
    }

    // ---- the app's own options

    private fun buildAppSection(b: Buds) {
        appSection.removeAllViews()
        val cfg = b.config
        val missing = PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            val c = card(appSection)
            c.addView(heading("Permissions needed"))
            c.addView(text("Nearby devices finds and talks to your AirPods; notifications show the charge and alerts.", 13f, SUBTLE))
            c.addView(pillButton("Grant", primary = true) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
            }, lp().margins(t = dp(10)))
        }

        val c = card(appSection)
        c.addView(heading("When the case opens"))
        c.addView(toggle("Show a popup", "The case, the batteries, and Pair or Connect.", cfg.optBoolean("popup", true)) {
            Core.config("popup" to it)
            CoverService.instance?.refresh()
        })
        if (!Settings.canDrawOverlays(this)) {
            c.addView(text("The popup needs \"Display over other apps\". Without it, a notification is shown instead.", 13f, AMBER),
                lp().margins(t = dp(6)))
            c.addView(pillButton("Allow popups") { startActivity(Popup.permissionIntent(this)) }, lp().margins(t = dp(8)))
        }
        c.addView(pillButton("Preview the popup") { previewPopup() }, lp().margins(t = dp(10)))
        c.addView(slider("Pull-out pause without AAP", "Seconds on the open lid before both buds come out, when the buds can't say which is out.",
            (cfg.optDouble("lid_hold_s", 1.5) * 10).toInt(), 5, 50, 5, { "%.1f s".format(it / 10f) }) {
            Core.config("lid_hold_s" to it / 10.0)
        })

        val a = card(appSection)
        a.addView(heading("Alerts and ear detection"))
        a.addView(slider("Low battery warning", "Notify when a bud drops to this level.",
            cfg.optInt("low_battery", 20), 5, 50, 5, { "$it%" }) { Core.config("low_battery" to it) })
        a.addView(toggle("Pause media when you take a bud out", "Waits, then checks again before pausing. Putting the bud back in the case cancels it.",
            cfg.optBoolean("pause_on_ear_out", false)) { Core.config("pause_on_ear_out" to it) })
        a.addView(slider("Pause delay", null, (cfg.optDouble("pause_delay_s", 2.5) * 10).toInt(), 1, 100, 1,
            { "%.1f s".format(it / 10f) }) { Core.config("pause_delay_s" to it / 10.0) })
        a.addView(slider("Ignore AirPods weaker than", "Other people's cases nearby don't pop up.",
            cfg.optInt("rssi_threshold", -70), -100, -40, 5, { "$it dBm" }) { Core.config("rssi_threshold" to it) })
    }

    private fun previewPopup() {
        val suite = CoverService.instance?.suite ?: return
        if (!suite.popup.canShow()) {
            startActivity(Popup.permissionIntent(this))
            return
        }
        suite.popup.open(Core.buds())
    }

    // ---- view helpers

    private fun card(parent: LinearLayout = list) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, dp(22).toFloat())
        setPadding(dp(18), dp(16), dp(18), dp(18))
        parent.addView(this, lp().margins(t = dp(12)))
    }

    private fun heading(s: String) = text(s, 17f, bold = true)

    private fun toggle(label: String, desc: String?, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(label, 15f))
        if (desc != null) texts.addView(text(desc, 13f, SUBTLE))
        row.addView(texts, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this).apply {
            isChecked = on
            isEnabled = enabled
            setOnCheckedChangeListener { _, v -> set(v) }
        }
        row.addView(sw, lp(ViewGroup.LayoutParams.WRAP_CONTENT).margins(l = dp(12)))
        row.setOnClickListener { if (sw.isEnabled) sw.toggle() }
        return row
    }

    private fun slider(label: String, desc: String?, value: Int, min: Int, max: Int, step: Int,
                       show: (Int) -> String, set: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, 0) }
        val top = LinearLayout(this)
        top.addView(text(label, 15f), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val shown = text(show(value), 15f, SUBTLE)
        top.addView(shown, lp(ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(top)
        if (desc != null) box.addView(text(desc, 13f, SUBTLE))
        box.addView(SeekBar(this).apply {
            this.max = (max - min) / step
            progress = ((value.coerceIn(min, max) - min) / step)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { shown.text = show(min + p * step) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) = set(min + s.progress * step)
            })
        }, lp().margins(t = dp(4)))
        return box
    }

    /** A row of choices; the selected one is filled. */
    private fun segments(opts: List<Pair<Int, String>>, selected: Int, pick: (Int) -> Unit): View {
        val row = LinearLayout(this)
        for ((value, label) in opts) {
            val on = value == selected
            val b = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (on) Color.WHITE else TEXT)
                background = rounded(if (on) ACCENT else 0xFF2C2C2E.toInt(), dp(16).toFloat())
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { if (!on) pick(value) }
            }
            row.addView(b, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).margins(l = dp(2), r = dp(2)))
        }
        return FrameLayout(this).apply { addView(row) }
    }

    companion object {
        private val PERMISSIONS = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
        )

        private val NOISE = listOf(1 to "Off", 2 to "Noise cancel", 3 to "Transparency", 4 to "Adaptive")

        // AAP control settings (op 0x09) and their values, after LibrePods' protocol
        // notes; shown only when the buds report the id. Toggles use 1 = on, 2 = off.
        private val TOGGLES = listOf(
            Triple(0x28, "Conversation awareness", "Lowers your audio and lets in sound when you start talking."),
            Triple(0x26, "Personalized volume", "Adjusts the volume to your surroundings."),
            Triple(0x1B, "Noise cancellation with one AirPod", null),
            Triple(0x34, "Allow the \"Off\" noise control mode", null),
            Triple(0x0A, "Automatic ear detection", null),
            Triple(0x25, "Swipe to change volume", null),
            Triple(0x35, "Pause media when you fall asleep", null),
            Triple(0x31, "Case sounds", null),
            Triple(0x1C, "Reverse Digital Crown direction", null),
        )
        private val LEVELS = listOf(
            Triple(0x2E, "Adaptive noise level", "How much outside noise Adaptive mode lets through: lower = more."),
            Triple(0x1F, "Headphone tone volume", null),
            Triple(0x40, "Case sound volume", null),
        )
        private val SPEED = listOf(0 to "Default", 1 to "Slower", 2 to "Slowest")
        private val DURATION = listOf(0 to "Default", 1 to "Longer", 2 to "Longest")
        private val CHOICES = listOf(
            Triple(0x17, "Press speed", SPEED),
            Triple(0x18, "Press and hold duration", DURATION),
            Triple(0x23, "Volume swipe length", DURATION),
            Triple(0x01, "Microphone", listOf(0 to "Automatic", 1 to "Always right", 2 to "Always left")),
        )
        private val HOLD = listOf(1 to "Noise control", 5 to "Siri")
        private val CYCLE = listOf(0x01 to "Off", 0x02 to "Noise cancellation", 0x04 to "Transparency", 0x08 to "Adaptive")
    }
}
