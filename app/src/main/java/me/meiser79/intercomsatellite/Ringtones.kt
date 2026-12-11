package me.meiser79.intercomsatellite

import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.IntentCompat
import androidx.core.net.toUri

/**
 * Ringtone choices as stored in [Config]: null for the default (the app's ringtone for a kiosk, the
 * phone's for the app), empty for silence, otherwise a ringtone's URI.
 */
internal object Ringtones {
    /**
     * Android's ringtone picker, opened on [current]. Its Default entry stands for [fallback], what
     * rings while nothing is chosen here.
     */
    fun picker(context: Context, current: String?, fallback: Uri?): Intent =
        Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, fallback)
            .putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                when {
                    current == null -> fallback
                    current.isEmpty() -> null
                    else -> current.toUri()
                },
            )
            .putExtra(
                RingtoneManager.EXTRA_RINGTONE_TITLE,
                context.getString(R.string.field_room_ringtone),
            )

    /** The choice the picker returned; its Default entry becomes null. */
    fun picked(data: Intent, fallback: Uri?): String? {
        val uri =
            IntentCompat.getParcelableExtra(
                data,
                RingtoneManager.EXTRA_RINGTONE_PICKED_URI,
                Uri::class.java,
            ) ?: return ""
        return if (uri == fallback) null else uri.toString()
    }

    /** What rings for a kiosk that has no ringtone of its own. */
    fun appFallback(config: Config): Uri {
        val app = config.appRingtone()
        return if (app.isNullOrEmpty()) Settings.System.DEFAULT_RINGTONE_URI else app.toUri()
    }

    fun title(context: Context, choice: String?, defaultLabel: Int): String {
        if (choice == null) return context.getString(defaultLabel)
        if (choice.isEmpty()) return context.getString(R.string.ringtone_silent)
        try {
            RingtoneManager.getRingtone(context, choice.toUri())?.let {
                return it.getTitle(context)
            }
        } catch (ignored: RuntimeException) {
            // A ringtone that was removed or cannot be read.
        }
        return context.getString(R.string.ringtone_custom)
    }

    /** What rings for a call from [kioskId]; null when it rings silently. */
    fun forCall(config: Config, kioskId: String?): Uri? {
        val choice = (if (kioskId == null) null else config.ringtone(kioskId)) ?: config.appRingtone()
        if (choice == null) return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        return if (choice.isEmpty()) null else choice.toUri()
    }
}
