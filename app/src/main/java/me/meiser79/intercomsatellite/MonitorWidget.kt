package me.meiser79.intercomsatellite

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import androidx.core.content.edit

/**
 * Home-screen widget for the baby monitor of one kiosk: its state while it listens, quiet or a
 * sound, and a tap that starts it or opens its screen.
 */
class MonitorWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) update(context, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Config(context).prefs.edit { for (id in ids) remove("monitorWidget:$id") }
    }

    companion object {
        fun update(context: Context, widgetId: Int) {
            val config = Config(context)
            val target = config.monitorWidgetTarget(widgetId)
            val name = if (target.isEmpty()) context.getString(R.string.widget_select) else config.peerName(target)
            val state = state(context, target)
            val listening = state != null
            val view = RemoteViews(context.packageName, R.layout.monitor_widget)
            view.setTextViewText(R.id.widget_name, name)
            view.setImageViewResource(R.id.widget_icon, RoomIcons.drawable(config.icon(target)))
            view.setTextViewText(R.id.widget_monitor_text, state ?: context.getString(R.string.monitor_widget_start))
            // Filled while it listens, as a button that is on.
            view.setInt(
                R.id.widget_monitor,
                "setBackgroundResource",
                if (listening) R.drawable.widget_pill_primary else R.drawable.widget_pill_container,
            )
            val text = if (listening) R.color.widget_on_primary else R.color.widget_on_container
            // From Android 12 by resource, so the colours follow the wallpaper's.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                view.setColorStateList(R.id.widget_monitor_text, "setTextColor", text)
                view.setColorStateList(R.id.widget_monitor_icon, "setImageTintList", text)
            } else {
                view.setTextColor(R.id.widget_monitor_text, context.getColor(text))
                view.setInt(R.id.widget_monitor_icon, "setColorFilter", context.getColor(text))
            }
            view.setContentDescription(
                R.id.widget_monitor,
                context.getString(R.string.monitor_widget_label, name) + (state?.let { ", $it" } ?: ""),
            )
            val open =
                PendingIntent.getActivity(
                    context,
                    -1000 - widgetId,
                    Intent(context, MainActivity::class.java)
                        .putExtra("quickMonitor", target)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            view.setOnClickPendingIntent(R.id.widget_root, open)
            view.setOnClickPendingIntent(R.id.widget_monitor, open)
            AppWidgetManager.getInstance(context).updateAppWidget(widgetId, view)
        }

        /** The monitor's state while it listens to [id], else null. */
        private fun state(context: Context, id: String): String? {
            val m = IntercomService.instance?.engine?.monitor ?: return null
            if (id.isEmpty() || m.peer?.id != id) return null
            return monitorStatus(context, m)
        }

        /** Redraws the widgets when what they show changed since [shown]; returns what they show now. */
        fun refresh(context: Context, shown: String?): String {
            val config = Config(context)
            val ids = AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, MonitorWidget::class.java))
            val now = ids.joinToString("") { id -> config.monitorWidgetTarget(id).let { "$it=${state(context, it)};" } }
            if (now != shown) for (id in ids) update(context, id)
            return now
        }
    }
}
