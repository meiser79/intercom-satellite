package me.meiser79.intercomsatellite

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal class Config(val prefs: SharedPreferences, private val clock: () -> Long) {
    private var unknownKiosk = "Kiosk"
    private var defaultName = "My smartphone"

    /** Whether Android's Do not disturb is on; replaced in tests. */
    var androidDnd: () -> Boolean = { false }

    init {
        if (!prefs.contains("id")) prefs.edit { putString("id", UUID.randomUUID().toString()) }
    }

    constructor(
        c: Context
    ) : this(
        c.getSharedPreferences("intercom", Context.MODE_PRIVATE),
        { System.currentTimeMillis() },
    ) {
        unknownKiosk = c.getString(R.string.unknown_kiosk)
        defaultName = c.getString(R.string.default_device_name)
        val nm = c.getSystemService(NotificationManager::class.java)
        // Priority only, alarms only and total silence all count as Do not disturb.
        androidDnd = {
            nm != null &&
                nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL
        }
        if (!installChecked) checkInstall(c, prefs)
    }

    /** Placeholder name for a kiosk that is neither aliased nor remembered. */
    fun unknownKiosk(): String = unknownKiosk

    fun id(): String = prefs.getString("id", "") ?: ""

    fun name(): String = prefs.getString("name", defaultName) ?: defaultName

    fun tls(): Boolean = prefs.getBoolean("tls", false)

    fun dnd(): Boolean {
        val until = dndUntil()
        return prefs.getBoolean("dnd", false) && (until == 0L || clock() < until)
    }

    fun followAndroidDnd(): Boolean = prefs.getBoolean("followAndroidDnd", false)

    fun setFollowAndroidDnd(on: Boolean) {
        prefs.edit { putBoolean("followAndroidDnd", on) }
    }

    /** Android's own Do not disturb is on and this app follows it. */
    fun androidDnd(): Boolean = followAndroidDnd() && androidDnd.invoke()

    fun dndUntil(): Long = prefs.getLong("dndUntil", 0)

    fun setDnd(on: Boolean) {
        prefs.edit {
            putBoolean("dnd", on)
            remove("dndUntil")
        }
    }

    fun snoozeUntil(until: Long) {
        require(until > clock()) { "End time must be in the future" }
        prefs.edit {
            putBoolean("dnd", true)
            putLong("dndUntil", until)
        }
    }

    fun acceptAnnouncements(): Boolean = prefs.getBoolean("acceptAnnouncements", true)

    /** Whether calls here carry video at all; the camera still only goes on with a tap. */
    fun video(): Boolean = prefs.getBoolean("video", true)

    fun setVideo(on: Boolean) {
        prefs.edit { putBoolean("video", on) }
    }

    /** low, medium or high, see CameraSender.quality. */
    fun videoQuality(): String = prefs.getString("videoQuality", "medium") ?: "medium"

    fun setVideoQuality(quality: String) {
        prefs.edit { putString("videoQuality", quality) }
    }

    /** Whether calls start on the loudspeaker instead of the earpiece. */
    fun speakerDefault(): Boolean = prefs.getBoolean("speakerDefault", false)

    fun setSpeakerDefault(on: Boolean) {
        prefs.edit { putBoolean("speakerDefault", on) }
    }

    /** Whether calls start hands-free, the microphone open; push to talk otherwise. */
    fun handsFreeDefault(): Boolean = prefs.getBoolean("handsFreeDefault", false)

    fun setHandsFreeDefault(on: Boolean) {
        prefs.edit { putBoolean("handsFreeDefault", on) }
    }

    fun autoStart(): Boolean = prefs.getBoolean("autoStart", false)

    fun enabledBefore(): Boolean = prefs.getBoolean("enabledBefore", false)

    fun quiet(): Boolean =
        QuietHours.active(
            prefs.getBoolean("quietEnabled", false),
            prefs.getInt("quietDays", 127),
            prefs.getInt("quietStart", 1320),
            prefs.getInt("quietEnd", 420),
            LocalDateTime.now(),
        )

    /**
     * When dnd() or quiet() can next change by the clock, in milliseconds since the epoch: the end
     * of a snooze or a boundary of the quiet hours; 0 for never.
     */
    fun nextAvailabilityChange(): Long {
        val now = clock()
        var next = 0L
        val until = dndUntil()
        if (prefs.getBoolean("dnd", false) && until > now) next = until
        if (quietEnabled()) {
            val zone = ZoneId.systemDefault()
            val quiet =
                QuietHours.nextChange(
                        quietStart(),
                        prefs.getInt("quietEnd", 420),
                        LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone),
                    )
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            if (next == 0L || quiet < next) next = quiet
        }
        return next
    }

    /** Whether a call from this kiosk is refused, and what that kiosk is told in the identity. */
    fun blocks(id: String?): Boolean = dnd() || androidDnd() || (quiet() && id !in exceptions())

    /**
     * Do not disturb for an asker the phone does not know: in quiet hours only when they let no
     * kiosk through.
     */
    fun advertisedDnd(): Boolean = dnd() || androidDnd() || (quiet() && exceptions().isEmpty())

    fun exceptions(): Set<String> = prefs.getStringSet("quietExceptions", emptySet()) ?: emptySet()

    fun alias(id: String?): String = prefs.getString("alias:$id", "") ?: ""

    fun icon(id: String?): String = RoomIcons.name(prefs.getString("icon:$id", null))

    /** Null for the app's ringtone, empty for silence, otherwise a ringtone's URI. */
    fun ringtone(id: String?): String? = prefs.getString("ringtone:$id", null)

    fun setRingtone(id: String?, uri: String?) {
        prefs.edit { if (uri == null) remove("ringtone:$id") else putString("ringtone:$id", uri) }
    }

    /** Null for the phone's ringtone, empty for silence, otherwise a ringtone's URI. */
    fun appRingtone(): String? = prefs.getString("ringtone", null)

    fun setAppRingtone(uri: String?) {
        prefs.edit { if (uri == null) remove("ringtone") else putString("ringtone", uri) }
    }

    fun favorite(id: String?): Boolean = prefs.getBoolean("favorite:$id", false)

    /** The baby monitor's threshold above the room's floor for this kiosk, in dB; 0 when not set. */
    fun monitorThreshold(id: String?): Double = prefs.getFloat("monitorThreshold:$id", 0f).toDouble()

    fun setMonitorThreshold(id: String?, db: Double) {
        prefs.edit { putFloat("monitorThreshold:$id", db.toFloat()) }
    }

    fun display(p: Peer): String {
        val alias = alias(p.id)
        if (alias.isNotEmpty()) return alias
        return p.name.ifEmpty { unknownKiosk }
    }

    /** Saves a kiosk found on the network; true when what a widget shows of it changed. */
    fun remember(p: Peer?): Boolean {
        if (p == null || p.id.isEmpty()) return false
        return try {
            val old = JSONArray(prefs.getString("knownPeers", "[]"))
            val next = JSONArray()
            var before: JSONObject? = null
            for (i in 0 until old.length()) {
                val j = old.optJSONObject(i)
                if (j != null && p.id == j.optString("id")) before = j
            }
            next.put(
                Wire.obj(
                    "id", p.id,
                    "name", p.name,
                    "host", p.host,
                    "port", p.adminPort,
                    "tls", p.adminTls,
                    "video", p.video,
                )
            )
            for (i in 0 until old.length()) {
                if (next.length() >= 64) break
                val j = old.optJSONObject(i)
                if (j != null && p.id != j.optString("id")) next.put(j)
            }
            prefs.edit { putString("knownPeers", next.toString()) }
            before == null ||
                p.name != before.optString("name") ||
                p.video != before.optBoolean("video")
        } catch (ignored: Exception) {
            false
        }
    }

    fun known(): JSONArray =
        try {
            JSONArray(prefs.getString("knownPeers", "[]"))
        } catch (ignored: Exception) {
            JSONArray()
        }

    fun peerName(id: String?): String {
        val alias = alias(id)
        if (alias.isNotEmpty()) return alias
        val peers = known()
        for (i in 0 until peers.length()) {
            val p = peers.optJSONObject(i)
            if (p != null && id == p.optString("id")) return p.optString("name", unknownKiosk)
        }
        return unknownKiosk
    }

    fun key(): String = decrypt("secret")

    /** Whether calls go through the gateway's relay when away from home. */
    fun relayEnabled(): Boolean = prefs.getBoolean("relayOn", false)

    /** The relay is switched on and has what it needs to connect. */
    fun relayOn(): Boolean = relayEnabled() && relayUrl().isNotEmpty() && relayToken().isNotEmpty()

    /** Home Assistant's external address, e.g. https://ha.example.org. */
    fun relayUrl(): String = prefs.getString("relayUrl", "") ?: ""

    /** The long-lived access token for Home Assistant, stored encrypted like the key. */
    fun relayToken(): String = decrypt("relayToken")

    /** The gateway app's slug in Home Assistant: announced by the gateway, or typed in. */
    fun relaySlug(): String = prefs.getString("relaySlug", "") ?: ""

    fun setRelaySlug(slug: String) {
        prefs.edit { putString("relaySlug", slug) }
    }

    fun saveRelay(on: Boolean, url: String, token: String, slug: String) {
        val stored = if (token.isEmpty()) "" else encrypt(token)
        prefs.edit {
            putBoolean("relayOn", on)
            putString("relaySlug", slug)
            putString("relayUrl", url)
            putString("relayToken", stored)
        }
    }

    private fun decrypt(pref: String): String =
        try {
            val v = prefs.getString(pref, "") ?: ""
            if (v.isEmpty()) ""
            else {
                val a = v.split(":")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    storageKey(),
                    GCMParameterSpec(128, Base64.decode(a[0], Base64.NO_WRAP)),
                )
                String(cipher.doFinal(Base64.decode(a[1], Base64.NO_WRAP)), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            ""
        }

    fun save(name: String, key: String, tls: Boolean) {
        val secret = encrypt(key)
        prefs.edit {
            putString("name", name)
            putString("secret", secret)
            putBoolean("tls", tls)
        }
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, storageKey())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) +
            ":" +
            Base64.encodeToString(c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    // ---- UI-related settings (typed accessors instead of raw pref keys in the UI) ----
    fun themeMode(): String = prefs.getString("theme", "system") ?: "system"

    fun setThemeMode(mode: String) {
        prefs.edit { putString("theme", mode) }
    }

    fun setFavorite(id: String?, favorite: Boolean) {
        prefs.edit { putBoolean("favorite:$id", favorite) }
    }

    fun setAliasAndIcon(id: String?, alias: String, icon: String) {
        prefs.edit {
            putString("alias:$id", alias)
            putString("icon:$id", icon)
        }
    }

    fun setAcceptAnnouncements(on: Boolean) {
        prefs.edit { putBoolean("acceptAnnouncements", on) }
    }

    fun setAutoStart(on: Boolean) {
        prefs.edit { putBoolean("autoStart", on) }
    }

    fun quietEnabled(): Boolean = prefs.getBoolean("quietEnabled", false)

    fun quietDays(): Int = prefs.getInt("quietDays", 127)

    fun quietStart(): Int = prefs.getInt("quietStart", 1320)

    fun quietEnd(): Int = prefs.getInt("quietEnd", 420)

    fun saveQuietHours(enabled: Boolean, days: Int, start: Int, end: Int, exceptions: Set<String>) {
        prefs.edit {
            putBoolean("quietEnabled", enabled)
            putInt("quietDays", days)
            putInt("quietStart", start)
            putInt("quietEnd", end)
            putStringSet("quietExceptions", HashSet(exceptions))
        }
    }

    fun setWidgetTarget(widgetId: Int, peerId: String) {
        prefs.edit { putString("widget:$widgetId", peerId) }
    }

    fun widgetTarget(widgetId: Int): String = prefs.getString("widget:$widgetId", "") ?: ""

    /** The kiosk a baby monitor widget listens to. */
    fun setMonitorWidgetTarget(widgetId: Int, peerId: String) {
        prefs.edit { putString("monitorWidget:$widgetId", peerId) }
    }

    fun monitorWidgetTarget(widgetId: Int): String = prefs.getString("monitorWidget:$widgetId", "") ?: ""

    /** [AnnounceWidget.ALL] or a room group's id. */
    fun setAnnounceTarget(widgetId: Int, target: String) {
        prefs.edit { putString("announceWidget:$widgetId", target) }
    }

    fun announceTarget(widgetId: Int): String = prefs.getString("announceWidget:$widgetId", "") ?: ""

    private fun storageKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        if (!ks.containsAlias("intercom-secret")) {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                        "intercom-secret",
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            gen.generateKey()
        }
        return ks.getKey("intercom-secret", null) as SecretKey
    }

    private companion object {
        @Volatile var installChecked = false

        /**
         * Android backup restores the settings onto a new phone or a reinstall, but this phone's
         * own identity must not come along: its ID would clash with the old phone's, the shared key
         * was encrypted with a key that never leaves the old phone's keystore, and widget IDs are
         * per launcher. A marker outside the backup tells a restore from this installation's own
         * data.
         */
        @Synchronized
        fun checkInstall(c: Context, prefs: SharedPreferences) {
            if (installChecked) return
            val marker = File(c.noBackupFilesDir, "installed")
            if (!marker.exists()) {
                prefs.edit(commit = true) {
                    if (prefs.getBoolean("installed", false)) {
                        putString("id", UUID.randomUUID().toString())
                        remove("secret")
                        remove("relayToken")
                        remove("shortcuts")
                        for (key in prefs.all.keys)
                            if (key.startsWith("widget:") || key.startsWith("announceWidget:") || key.startsWith("monitorWidget:"))
                                remove(key)
                    }
                    putBoolean("installed", true)
                }
                try {
                    marker.createNewFile()
                } catch (ignored: IOException) {
                    // Checked again next time.
                    return
                }
            }
            installChecked = true
        }
    }
}
