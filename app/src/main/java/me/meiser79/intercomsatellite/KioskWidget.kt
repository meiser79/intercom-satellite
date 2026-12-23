package me.meiser79.intercomsatellite

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.edit

/**
 * Home-screen shortcut that calls one kiosk. Colors come from the dynamic system palette via the
 * layout.
 */
class KioskWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) update(context, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Config(context).prefs.edit { for (id in ids) remove("widget:$id") }
    }

    companion object {
        fun update(context: Context, widgetId: Int) {
            val config = Config(context)
            val target = config.widgetTarget(widgetId)
            var name = context.getString(R.string.widget_select)
            var video = false
            val known = config.known()
            for (i in 0 until known.length()) {
                val p = known.optJSONObject(i)
                if (p != null && target == p.optString("id")) {
                    name = config.peerName(target)
                    video = p.optBoolean("video") && config.video()
                    break
                }
            }
            val view = RemoteViews(context.packageName, R.layout.kiosk_widget)
            view.setTextViewText(R.id.widget_name, name)
            view.setImageViewResource(R.id.widget_icon, RoomIcons.drawable(config.icon(target)))
            val status = status(target)
            val offline = status != Peer.Status.READY && status != Peer.Status.DND
            view.setImageViewResource(
                R.id.widget_status,
                when (status) {
                    Peer.Status.READY -> R.drawable.widget_status_online
                    Peer.Status.DND -> R.drawable.widget_status_dnd
                    else -> R.drawable.widget_status_offline
                },
            )
            view.setContentDescription(
                R.id.widget_name,
                name + ", " + context.getString(status.label),
            )
            // Offline fades like a disabled button, but stays tappable: the status can lag a little.
            val text = if (offline) R.color.widget_on_surface_variant else R.color.widget_on_surface
            // From Android 12 by resource, so the text follows the wallpaper's colors.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                view.setColorStateList(R.id.widget_name, "setTextColor", text)
            else view.setTextColor(R.id.widget_name, context.getColor(text))
            view.setInt(
                R.id.widget_call,
                "setBackgroundResource",
                if (offline) R.drawable.widget_pill_primary_dim else R.drawable.widget_pill_primary,
            )
            view.setInt(
                R.id.widget_video,
                "setBackgroundResource",
                if (offline) R.drawable.widget_pill_container_dim
                else R.drawable.widget_pill_container,
            )
            view.setInt(R.id.widget_call, "setImageAlpha", if (offline) 97 else 255)
            view.setInt(R.id.widget_video, "setImageAlpha", if (offline) 97 else 255)
            view.setContentDescription(
                R.id.widget_call,
                context.getString(R.string.kiosk_call_description, name),
            )
            view.setContentDescription(
                R.id.widget_video,
                context.getString(R.string.kiosk_video_call_description, name),
            )
            val call = call(context, widgetId, target, false)
            view.setOnClickPendingIntent(R.id.widget_root, call)
            view.setOnClickPendingIntent(R.id.widget_call, call)
            view.setViewVisibility(R.id.widget_video, if (video) View.VISIBLE else View.GONE)
            view.setOnClickPendingIntent(R.id.widget_video, call(context, widgetId, target, true))
            AppWidgetManager.getInstance(context).updateAppWidget(widgetId, view)
        }

        /**
         * What the running intercom last found out about a kiosk: READY, DND or, for anything that
         * keeps a call from getting through, UNREACHABLE. Without the intercom every kiosk is
         * offline.
         */
        fun status(id: String): Peer.Status {
            val e = IntercomService.instance?.engine
            if (e == null || id.isEmpty()) return Peer.Status.UNREACHABLE
            var dnd = false
            for (p in e.peers.values) {
                if (id != p.id) continue
                if (p.status == Peer.Status.READY) return Peer.Status.READY
                if (p.status == Peer.Status.DND) dnd = true
            }
            return if (dnd) Peer.Status.DND else Peer.Status.UNREACHABLE
        }

        /**
         * Redraws the widgets when a kiosk's status changed since [shown]; returns the status now
         * shown.
         */
        fun refreshStatus(context: Context, shown: String?): String {
            val config = Config(context)
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, KioskWidget::class.java))
            val now =
                ids.joinToString("") { id ->
                    val target = config.widgetTarget(id)
                    "$target=${status(target)};"
                }
            if (now != shown) for (id in ids) update(context, id)
            return now
        }

        /** Opens the app to call [target]; each widget and kind of call needs its own intent. */
        private fun call(context: Context, widgetId: Int, target: String, video: Boolean) =
            PendingIntent.getActivity(
                context,
                widgetId * 2 + if (video) 1 else 0,
                Intent(context, MainActivity::class.java)
                    .putExtra("quickPeer", target)
                    .putExtra("quickVideo", video)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, KioskWidget::class.java)))
                update(context, id)
            Shortcuts.update(context)
        }
    }
}
