package me.meiser79.intercomsatellite

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

internal class CallHistory(private val prefs: SharedPreferences?) {
    @Synchronized
    fun add(
        peer: Peer?,
        outgoing: Boolean,
        announcement: Boolean,
        started: Long,
        connected: Long,
        result: String?,
        monitor: Boolean = false,
    ) {
        if (prefs == null || peer == null) return
        val old = read()
        val items = JSONArray()
        items.put(
            Wire.obj(
                "id", peer.id,
                "name", peer.name,
                "host", peer.host,
                "port", peer.adminPort,
                "tls", peer.adminTls,
                "out", outgoing,
                "announcement", announcement,
                "at", started,
                "seconds",
                if (connected == 0L) 0L
                else maxOf(0L, (System.currentTimeMillis() - connected) / 1000),
                "result", result,
                "monitor", monitor,
            )
        )
        for (i in 0 until minOf(old.length(), 99)) items.put(old.optJSONObject(i))
        prefs.edit { putString("history", items.toString()) }
    }

    @Synchronized
    fun entries(): ArrayList<JSONObject> {
        val data = read()
        return (0 until data.length()).mapNotNullTo(ArrayList()) { data.optJSONObject(it) }
    }

    @Synchronized
    fun clear() {
        prefs?.edit { remove("history") }
    }

    private fun read(): JSONArray =
        try {
            JSONArray(prefs?.getString("history", "[]") ?: "[]")
        } catch (ignored: Exception) {
            JSONArray()
        }
}
