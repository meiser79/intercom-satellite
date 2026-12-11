package me.meiser79.intercomsatellite

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Asks for what calls need: notifications, the microphone, the local network for kiosks at home, the camera for video calls, background
 * reception and calls on the lock screen. Each question comes once per install or update, as
 * installing an update can take a permission back. A question put off goes on to the next at once;
 * one answered on a system screen goes on when the app is back, so that answer is in first.
 * Settings keeps an entry for whatever is still missing.
 */
internal object SetupChecklist {
    fun batteryMissing(context: Context): Boolean =
        !context
            .getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)

    fun fullScreenMissing(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            !context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    /** Asks the next open question, if any. */
    fun next(activity: AppCompatActivity, config: Config, permissions: PermissionHelper) {
        val later = Runnable { next(activity, config, permissions) }
        fun ask(key: String, missing: Boolean) = askAfterUpdate(activity, config, key, missing)
        if (Build.VERSION.SDK_INT >= 33 &&
            ask("setupNotificationsAt", !permissions.has(Manifest.permission.POST_NOTIFICATIONS))
        ) {
            permissions.require(
                Manifest.permission.POST_NOTIFICATIONS,
                R.string.toast_notifications_denied,
                true,
                later,
            )
        } else if (ask("setupMicrophoneAt", !permissions.has(Manifest.permission.RECORD_AUDIO))) {
            permissions.require(
                Manifest.permission.RECORD_AUDIO,
                R.string.toast_mic_permission_denied,
                true,
                later,
            )
        } else if (Build.VERSION.SDK_INT >= 37 &&
            ask(
                "setupLocalNetworkAt",
                !permissions.has(Manifest.permission.ACCESS_LOCAL_NETWORK),
            )
        ) {
            permissions.require(
                Manifest.permission.ACCESS_LOCAL_NETWORK,
                R.string.toast_local_network_denied,
                true,
                later,
            )
        } else if (
            ask("setupCameraAt", config.video() && !permissions.has(Manifest.permission.CAMERA))
        ) {
            permissions.require(
                Manifest.permission.CAMERA,
                R.string.toast_camera_permission_denied,
                true,
                later,
            )
        } else if (ask("setupBatteryAt", batteryMissing(activity))) {
            battery(activity, later)
        } else if (ask("setupFullScreenAt", fullScreenMissing(activity))) {
            fullScreen(activity, later)
        }
    }

    /** True for a question still open, once per install or update; it is then marked as asked. */
    private fun askAfterUpdate(
        context: Context,
        config: Config,
        key: String,
        missing: Boolean,
    ): Boolean {
        val installed =
            try {
                context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            } catch (e: PackageManager.NameNotFoundException) {
                0L
            }
        if (!missing || config.prefs.getLong(key, -1) == installed) return false
        config.prefs.edit { putLong(key, installed) }
        return true
    }

    fun battery(activity: AppCompatActivity, later: Runnable? = null) {
        question(activity, R.string.battery_title, R.string.battery_message, later) {
            activity.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:${activity.packageName}".toUri(),
                )
            )
        }
    }

    fun fullScreen(activity: AppCompatActivity, later: Runnable? = null) {
        question(activity, R.string.row_fullscreen, R.string.fullscreen_message, later) {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    "package:${activity.packageName}".toUri(),
                )
            )
        }
    }

    /** [later] runs when the question is put off, by its button or by closing it. */
    private fun question(
        activity: AppCompatActivity,
        title: Int,
        message: Int,
        later: Runnable?,
        act: () -> Unit,
    ) {
        var acted = false
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.open_setting) { _, _ ->
                acted = true
                act()
            }
            .setOnDismissListener {
                if (!acted && later != null && !activity.isFinishing) later.run()
            }
            .show()
    }
}
