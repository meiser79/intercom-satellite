package me.meiser79.intercomsatellite

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AppCompatActivity

/** Starts, reloads and stops the foreground service. */
internal object IntercomControl {
    fun enable(activity: AppCompatActivity, permissions: PermissionHelper) {
        if (Build.VERSION.SDK_INT >= 33) {
            permissions.require(
                Manifest.permission.POST_NOTIFICATIONS,
                R.string.toast_notifications_denied,
                true,
            ) {
                start(activity)
            }
        } else {
            start(activity)
        }
    }

    private fun start(context: Context) {
        try {
            context.startForegroundService(
                Intent(context, IntercomService::class.java).setAction(IntercomService.ENABLE)
            )
        } catch (e: RuntimeException) {
            Ui.toast(context, context.getString(R.string.toast_start_failed, e.message))
        }
    }

    fun reload(context: Context) {
        context.startService(
            Intent(context, IntercomService::class.java).setAction(IntercomService.RELOAD)
        )
    }

    fun stop(context: Context) {
        context.startService(
            Intent(context, IntercomService::class.java).setAction(IntercomService.STOP)
        )
    }
}
