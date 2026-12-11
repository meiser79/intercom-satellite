package me.meiser79.intercomsatellite

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors

/**
 * Applies Material You (wallpaper-based dynamic colors) to every activity and the saved light/dark
 * mode.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        applyThemeMode(this)
    }

    companion object {
        fun applyThemeMode(context: Context) {
            AppCompatDelegate.setDefaultNightMode(
                when (Config(context).themeMode()) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }
}
