package com.smackanoodle.airpodscover

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.view.View
import android.widget.RemoteViews

/**
 * The FlexWindow widget (Settings → Cover screen → Widgets). Cover widgets show while
 * the phone is locked. All native views: TextClock keeps time with no updates from us;
 * the rest is pushed by [CoverService] when something changes.
 */
class CoverWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Actions.init(context)
        updateAll(context)
        CoverService.start(context)
    }

    override fun onEnabled(context: Context) = CoverService.start(context)

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_MINUS, ACTION_PLUS, ACTION_TOGGLE -> {
                Actions.init(context)
                when (intent.action) {
                    ACTION_MINUS -> Actions.adjust(-5)
                    ACTION_PLUS -> Actions.adjust(5)
                    else -> Actions.toggle()
                }
                updateAll(context)
                // A widget tap is a user interaction, which may start a foreground service.
                CoverService.start(context)
            }
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        private const val ACTION_MINUS = "com.smackanoodle.airpodscover.MINUS"
        private const val ACTION_PLUS = "com.smackanoodle.airpodscover.PLUS"
        private const val ACTION_TOGGLE = "com.smackanoodle.airpodscover.TOGGLE"

        fun hasWidgets(context: Context): Boolean =
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, CoverWidget::class.java)).isNotEmpty()

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, CoverWidget::class.java))
            if (ids.isEmpty()) return
            manager.updateAppWidget(ids, build(context, Core.snapshot()))
        }

        private fun tap(context: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, code,
                Intent(context, CoverWidget::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun build(context: Context, snap: Snapshot): RemoteViews {
            val words = CoverText(context)
            val v = RemoteViews(context.packageName, R.layout.widget_cover)

            val share = words.powerShare(snap)
            if (share == null) {
                v.setViewVisibility(R.id.share, View.GONE)
            } else {
                val (label, color) = share
                v.setViewVisibility(R.id.share, View.VISIBLE)
                v.setTextViewText(R.id.share, label)
                v.setTextColor(R.id.share, color)
                v.setInt(R.id.share, "setBackgroundResource", when (color) {
                    GREEN -> R.drawable.pill_green
                    AMBER -> R.drawable.pill_amber
                    else -> R.drawable.pill_grey
                })
                val bolt = if (snap.powerShare == PowerShare.SHARING) R.drawable.bolt else 0
                v.setTextViewCompoundDrawablesRelative(R.id.share, bolt, 0, 0, 0)
            }

            v.setProgressBar(R.id.ring, 100, snap.casePct?.toInt() ?: 0, false)
            v.setColorStateList(R.id.ring, "setProgressTintList", ColorStateList.valueOf(words.ringColor(snap)))
            v.setTextViewText(R.id.pct, words.pct(snap))
            v.setTextViewText(R.id.case_label, if (snap.phase == Phase.CHARGING) "case · charging" else "case")

            val (status, source) = words.lines(snap)
            v.setTextViewText(R.id.status, status)
            v.setTextViewText(R.id.source, source)
            v.setViewVisibility(R.id.source, if (source.isEmpty()) View.GONE else View.VISIBLE)

            val running = snap.phase == Phase.CHARGING || snap.phase == Phase.FULL
            v.setTextViewText(R.id.btn_toggle, if (running) "Stop" else "Start")
            v.setOnClickPendingIntent(R.id.btn_minus, tap(context, ACTION_MINUS, 1))
            v.setOnClickPendingIntent(R.id.btn_toggle, tap(context, ACTION_TOGGLE, 2))
            v.setOnClickPendingIntent(R.id.btn_plus, tap(context, ACTION_PLUS, 3))
            return v
        }
    }
}
