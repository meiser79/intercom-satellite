package me.meiser79.intercomsatellite

import android.content.Context

internal object AppInfo {
    /** The installed app version (e.g. "2.0.0"); "dev" when it cannot be read, such as in unit tests. */
    fun versionName(context: Context?): String {
        if (context == null) return "dev"
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "dev"
        } catch (e: Exception) {
            "dev"
        }
    }
}
