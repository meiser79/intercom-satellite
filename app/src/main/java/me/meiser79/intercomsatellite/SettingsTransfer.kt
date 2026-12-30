package me.meiser79.intercomsatellite

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings as a file, to move them to another phone or keep a copy. The intercom key and the relay's
 * Home Assistant token go along in plain text, since the stored ones are encrypted with a key that
 * never leaves this phone. What
 * belongs to this phone alone stays: its ID, the call history, widgets, shortcuts and which setup
 * questions it asked, since its permissions are its own.
 */
internal object SettingsTransfer {
    const val FORMAT = "intercom-satellite-settings"
    const val VERSION = 1

    /** Kept on import and left out of an export. */
    fun local(key: String): Boolean =
        when (key) {
            "id", "secret", "relayToken", "installed", "enabledBefore", "shortcuts", "history" -> true
            else ->
                key.startsWith("widget:") ||
                    key.startsWith("announceWidget:") ||
                    key.startsWith("monitorWidget:") ||
                    key.startsWith("setup")
        }

    /** What an import brings that the caller stores encrypted. */
    class Secrets(val key: String, val relayToken: String)

    fun export(prefs: SharedPreferences, intercomKey: String, relayToken: String): JSONObject {
        val settings = JSONObject()
        for ((name, v) in prefs.all) {
            if (local(name) || v == null) continue
            val type =
                when (v) {
                    is Boolean -> "boolean"
                    is Int -> "int"
                    is Long -> "long"
                    is Float -> "float"
                    is Set<*> -> "set"
                    else -> "string"
                }
            val value = if (v is Set<*>) JSONArray(v) else v
            settings.put(name, Wire.obj("type", type, "value", value))
        }
        return Wire.obj(
            "format", FORMAT, "version", VERSION, "key", intercomKey, "relayToken", relayToken, "settings", settings,
        )
    }

    /**
     * Replaces this phone's settings with the file's, except what is [local]. Returns the intercom
     * key and the relay's token, which the caller stores encrypted.
     */
    fun apply(prefs: SharedPreferences, file: JSONObject): Secrets {
        require(FORMAT == file.optString("format") && file.optInt("version") == VERSION) {
            "Not a settings file"
        }
        val key = file.optString("key").trim()
        require(key.isNotEmpty()) { "No intercom key" }
        val settings = file.getJSONObject("settings")
        prefs.edit(commit = true) {
            for (name in prefs.all.keys) if (!local(name)) remove(name)
            for (name in settings.keys()) {
                if (local(name)) continue
                val entry = settings.getJSONObject(name)
                when (entry.getString("type")) {
                    "boolean" -> putBoolean(name, entry.getBoolean("value"))
                    "int" -> putInt(name, entry.getInt("value"))
                    "long" -> putLong(name, entry.getLong("value"))
                    "float" -> putFloat(name, entry.getDouble("value").toFloat())
                    "set" -> {
                        val a = entry.getJSONArray("value")
                        putStringSet(name, (0 until a.length()).mapTo(HashSet()) { a.getString(it) })
                    }
                    else -> putString(name, entry.getString("value"))
                }
            }
        }
        return Secrets(key, file.optString("relayToken").trim())
    }
}
