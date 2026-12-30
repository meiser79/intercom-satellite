package me.meiser79.intercomsatellite

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/** Metadata-only call history (no audio, no shared secret) with a verified call-back. */
class HistoryActivity : AppCompatActivity() {
    private lateinit var config: Config
    private lateinit var list: LinearLayout
    private lateinit var empty: View
    private lateinit var toolbar: MaterialToolbar

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        config = Config(this)
        setContentView(R.layout.activity_history)
        toolbar = Ui.setupSubScreen(this, R.string.history_title)
        toolbar.inflateMenu(R.menu.history_menu)
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId != R.id.action_clear_history) return@setOnMenuItemClickListener false
            confirmClear()
            true
        }
        Ui.applyBottomInsets(findViewById(R.id.scroll))
        list = findViewById(R.id.history_list)
        empty = findViewById(R.id.history_empty)
        render()
    }

    private fun render() {
        list.removeAllViews()
        val rows = CallHistory(config.prefs).entries()
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        toolbar.menu.findItem(R.id.action_clear_history).isVisible = rows.isNotEmpty()
        val dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (item in rows) list.addView(createRow(item, dates))
    }

    private fun createRow(item: JSONObject, dates: DateFormat): View {
        val row = LayoutInflater.from(this).inflate(R.layout.item_history, list, false)
        val id = item.optString("id")
        val announcement = item.optBoolean("announcement")
        val monitor = item.optBoolean("monitor")
        val alias = config.alias(id)
        val name =
            when {
                monitor ->
                    getString(
                        R.string.history_monitor,
                        alias.ifEmpty { item.optString("name", getString(R.string.fallback_kiosk)) },
                    )
                announcement ->
                    getString(
                        R.string.history_announcement,
                        item.optString("name", getString(R.string.history_kiosks)),
                    )
                alias.isEmpty() -> item.optString("name", getString(R.string.fallback_kiosk))
                else -> alias
            }

        row.findViewById<ImageView>(R.id.history_icon)
            .setImageResource(
                when {
                    announcement -> R.drawable.ic_volume_up
                    item.optBoolean("out") -> R.drawable.ic_north_east
                    else -> R.drawable.ic_south_west
                }
            )
        row.findViewById<TextView>(R.id.history_name).text = name
        row.findViewById<TextView>(R.id.history_time).text = dates.format(Date(item.optLong("at")))

        val seconds = item.optLong("seconds")
        var result = item.optString("result")
        // hh:mm:ss for every entry, a short call as well as a night of the baby monitor.
        if (seconds > 0)
            result += "  ·  " + String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        row.findViewById<TextView>(R.id.history_result).text = result

        val callback = row.findViewById<View>(R.id.history_callback)
        if (id.isEmpty() || announcement) {
            callback.visibility = View.GONE
        } else {
            callback.setOnClickListener {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra("quickPeer", id)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
                finish()
            }
        }
        return row
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.history_clear_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                CallHistory(config.prefs).clear()
                render()
            }
            .show()
    }
}
