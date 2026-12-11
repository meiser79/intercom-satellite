package me.meiser79.intercomsatellite

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes

/**
 * One permission request at a time; runs the pending action once the user answered. Create it as an
 * activity field.
 */
internal class PermissionHelper(private val activity: ComponentActivity) {
    private class Pending(val action: Runnable, val deniedMessage: Int, val runWhenDenied: Boolean)

    private val launcher =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission(), ::onResult)
    private var pending: Pending? = null

    fun has(permission: String): Boolean =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun require(
        permission: String,
        @StringRes deniedMessage: Int,
        runWhenDenied: Boolean,
        action: Runnable,
    ) {
        if (has(permission)) {
            action.run()
            return
        }
        pending = Pending(action, deniedMessage, runWhenDenied)
        launcher.launch(permission)
    }

    /**
     * Runs the action with microphone access; failures while starting audio are reported instead of
     * crashing.
     */
    fun requireMicrophone(action: Runnable) {
        require(Manifest.permission.RECORD_AUDIO, R.string.toast_mic_permission_denied, false) {
            try {
                action.run()
            } catch (e: RuntimeException) {
                Ui.toast(activity, R.string.toast_mic_start_failed)
            }
        }
    }

    private fun onResult(granted: Boolean) {
        val request = pending ?: return
        pending = null
        if (!granted) Ui.toast(activity, request.deniedMessage)
        if (granted || request.runWhenDenied) request.action.run()
    }
}
