package me.meiser79.intercomsatellite

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AppCompatActivity

/** Starts, reloads and stops the foreground service. */
internal object IntercomControl {
    /**
     * Asks for what is missing, one after the other: notifications, the local network, without
     * which Android 17 keeps the kiosks out of reach, the microphone and, for video calls, the
     * camera. Only without the local network Intercom stays off.
     */
    fun enable(activity: AppCompatActivity, permissions: PermissionHelper) {
        val camera = Runnable {
            if (Config(activity).video()) {
                permissions.require(
                    Manifest.permission.CAMERA,
                    R.string.toast_camera_permission_denied,
                    true,
                ) {}
            }
        }
        val microphone = Runnable {
            permissions.require(
                Manifest.permission.RECORD_AUDIO,
                R.string.toast_mic_permission_denied,
                true,
                camera,
            )
        }
        val network = Runnable {
            val started = Runnable {
                start(activity)
                microphone.run()
            }
            if (Build.VERSION.SDK_INT >= 37) {
                permissions.require(
                    Manifest.permission.ACCESS_LOCAL_NETWORK,
                    R.string.toast_local_network_denied,
                    false,
                    started,
                )
            } else {
                started.run()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            permissions.require(
                Manifest.permission.POST_NOTIFICATIONS,
                R.string.toast_notifications_denied,
                true,
                network,
            )
        } else {
            network.run()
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
