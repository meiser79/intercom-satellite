package me.meiser79.intercomsatellite

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Widget configuration: pick the kiosk a kiosk widget calls or a baby monitor widget listens to,
 * or whom an announcement widget speaks to. Shown as a dialog over a transparent window.
 */
class WidgetSetupActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val widgetId =
            intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID,
            )
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val config = Config(this)
        val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)
        if (info != null && info.provider.className == AnnounceWidget::class.java.name) {
            chooseAnnouncement(config, widgetId)
            return
        }
        val monitor = info != null && info.provider.className == MonitorWidget::class.java.name
        val known = config.known()
        val ids =
            (0 until known.length())
                .mapNotNull { known.optJSONObject(it)?.optString("id") }
                .filter { it.isNotEmpty() }
        val names = ids.map { config.peerName(it) }
        if (ids.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.widget_title)
                .setMessage(R.string.widget_no_kiosk)
                .setPositiveButton(R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.widget_pick_kiosk)
            .setItems(names.toTypedArray()) { _, index ->
                if (monitor) {
                    config.setMonitorWidgetTarget(widgetId, ids[index])
                    MonitorWidget.update(this, widgetId)
                } else {
                    config.setWidgetTarget(widgetId, ids[index])
                    KioskWidget.update(this, widgetId)
                }
                done(widgetId)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    /** Announcement widget: all kiosks or one of the saved room groups. */
    private fun chooseAnnouncement(config: Config, widgetId: Int) {
        val groups = RoomGroups(config.prefs).list()
        val targets = listOf(AnnounceWidget.ALL) + groups.map { it.id }
        val labels =
            listOf(getString(R.string.announce_all)) +
                groups.map {
                    resources.getQuantityString(
                        R.plurals.announce_group_label,
                        it.members.size,
                        it.name,
                        it.members.size,
                    )
                }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.announce_to)
            .setItems(labels.toTypedArray()) { _, index ->
                config.setAnnounceTarget(widgetId, targets[index])
                AnnounceWidget.update(this, widgetId)
                done(widgetId)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun done(widgetId: Int) {
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }
}
