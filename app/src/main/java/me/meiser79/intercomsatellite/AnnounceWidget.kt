package me.meiser79.intercomsatellite

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.edit

/** Home-screen shortcut that starts an announcement to all kiosks or one room group. */
class AnnounceWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) update(context, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Config(context).prefs.edit { for (id in ids) remove("announceWidget:$id") }
    }

    companion object {
        /** Target of a widget that announces to every available kiosk. */
        const val ALL = "*"

        fun update(context: Context, widgetId: Int) {
            val target = Config(context).announceTarget(widgetId)
            val name = title(context, target) ?: context.getString(R.string.widget_select_group)
            val view = RemoteViews(context.packageName, R.layout.announce_widget)
            view.setTextViewText(R.id.widget_name, name)
            view.setImageViewResource(
                R.id.widget_icon,
                if (ALL == target) R.drawable.ic_room_home else R.drawable.ic_group,
            )
            view.setContentDescription(
                R.id.widget_announce,
                context.getString(R.string.announce_description, name),
            )
            val open =
                Intent(context, MainActivity::class.java)
                    .putExtra("announce", target)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val announce =
                PendingIntent.getActivity(
                    context,
                    -1 - widgetId,
                    open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            view.setOnClickPendingIntent(R.id.widget_root, announce)
            view.setOnClickPendingIntent(R.id.widget_announce, announce)
            AppWidgetManager.getInstance(context).updateAppWidget(widgetId, view)
        }

        /** The name an announcement to [target] gets; null when the group no longer exists. */
        fun title(context: Context, target: String?): String? =
            if (ALL == target) context.getString(R.string.announce_title_all)
            else group(context, target)?.name

        fun group(context: Context, id: String?): RoomGroups.Group? =
            RoomGroups(Config(context).prefs).list().firstOrNull { it.id == id }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, AnnounceWidget::class.java)))
                update(context, id)
        }
    }
}
