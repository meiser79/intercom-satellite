package me.meiser79.intercomsatellite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED)
            return
        val config = Config(context)
        if (!config.autoStart() || !config.enabledBefore() || config.key().isEmpty()) return
        try {
            context.startForegroundService(
                Intent(context, IntercomService::class.java).setAction(IntercomService.ENABLE)
            )
        } catch (ignored: Exception) {
        }
    }
}
