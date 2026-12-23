package me.meiser79.intercomsatellite

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import kotlin.math.roundToInt

/**
 * Long-pressing the app icon offers calls to saved kiosks, favorites first. The list is only handed
 * to Android when it changes, since Android limits how often a background app may do so.
 */
internal object Shortcuts {
    private const val MAX = 4

    fun update(context: Context) {
        val config = Config(context)
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val known = config.known()
        val ids = ArrayList<String>()
        for (pass in 0..1)
            for (i in 0 until known.length()) {
                if (ids.size >= MAX) break
                val id = known.optJSONObject(i)?.optString("id") ?: ""
                if (id.isEmpty() || id in ids || config.favorite(id) != (pass == 0)) continue
                ids.add(id)
            }
        val signature =
            ids.joinToString("") { "$it|${config.peerName(it)}|${config.icon(it)}\n" }
        if (signature == config.prefs.getString("shortcuts", null)) return
        val shortcuts =
            ids.mapIndexed { rank, id ->
                val name = config.peerName(id)
                ShortcutInfo.Builder(context, "kiosk:$id")
                    .setShortLabel(name)
                    .setLongLabel(context.getString(R.string.kiosk_call_description, name))
                    .setIcon(icon(context, RoomIcons.drawable(config.icon(id))))
                    .setRank(rank)
                    .setIntent(
                        Intent(context, MainActivity::class.java)
                            .setAction(Intent.ACTION_VIEW)
                            .putExtra("quickPeer", id)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                    )
                    .build()
            }
        try {
            manager.dynamicShortcuts = shortcuts
            config.prefs.edit { putString("shortcuts", signature) }
        } catch (rateLimited: IllegalStateException) {
            // Tried again on the next change or when the app opens.
        }
    }

    /** The room icon on the system's accent color (from Android 12), shaped like the launcher's other icons. */
    private fun icon(context: Context, drawable: Int): Icon {
        val size = (108 * context.resources.displayMetrics.density).roundToInt()
        val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(context.getColor(R.color.shortcut_background))
        val glyph = AppCompatResources.getDrawable(context, drawable)!!.mutate()
        glyph.setTint(context.getColor(R.color.shortcut_foreground))
        val inset = size * 3 / 10
        glyph.setBounds(inset, inset, size - inset, size - inset)
        glyph.draw(canvas)
        return Icon.createWithAdaptiveBitmap(bitmap)
    }
}
