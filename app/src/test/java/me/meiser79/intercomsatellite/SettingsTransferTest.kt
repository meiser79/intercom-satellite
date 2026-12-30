package me.meiser79.intercomsatellite

import androidx.core.content.edit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SettingsTransferTest {
    @Test
    fun settingsMoveButThisPhoneKeepsItsOwn() {
        val from = TestPreferences.create()
        from.edit {
            putString("id", "phone-a")
            putString("secret", "encrypted")
            putString("name", "Kitchen phone")
            putBoolean("video", false)
            putInt("quietStart", 1320)
            putLong("dndUntil", 1234567890123L)
            putStringSet("quietExceptions", setOf("door", "garden"))
            putString("widget:7", "door")
            putString("monitorWidget:8", "door")
            putString("history", "[]")
            putBoolean("setupBattery", true)
        }
        val file = JSONObject(SettingsTransfer.export(from, "shared key", "ha token").toString())
        assertEquals("shared key", file.getString("key"))
        assertEquals("ha token", file.getString("relayToken"))
        assertFalse(file.getJSONObject("settings").has("id"))
        assertFalse(file.getJSONObject("settings").has("secret"))
        assertFalse(file.getJSONObject("settings").has("widget:7"))
        assertFalse(file.getJSONObject("settings").has("monitorWidget:8"))
        // Permissions belong to each phone: the new one still asks for them.
        assertFalse(file.getJSONObject("settings").has("setupBattery"))

        val to = TestPreferences.create()
        to.edit {
            putString("id", "phone-b")
            putBoolean("tls", true)
            putString("widget:3", "garden")
            putString("monitorWidget:4", "garden")
            putString("history", "[1]")
        }
        val secrets = SettingsTransfer.apply(to, file)
        assertEquals("shared key", secrets.key)
        assertEquals("ha token", secrets.relayToken)
        assertEquals("phone-b", to.getString("id", ""))
        assertEquals("Kitchen phone", to.getString("name", ""))
        assertFalse(to.getBoolean("video", true))
        assertEquals(1320, to.getInt("quietStart", 0))
        assertEquals(1234567890123L, to.getLong("dndUntil", 0))
        assertEquals(setOf("door", "garden"), to.getStringSet("quietExceptions", null))
        // Replaced, not merged: what the file doesn't have is gone.
        assertFalse(to.contains("tls"))
        assertEquals("garden", to.getString("widget:3", ""))
        assertEquals("[1]", to.getString("history", ""))
        assertFalse(to.contains("widget:7"))
        assertEquals("garden", to.getString("monitorWidget:4", ""))
        assertFalse(to.contains("monitorWidget:8"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun otherFilesAreRefused() {
        SettingsTransfer.apply(TestPreferences.create(), JSONObject("{\"format\":\"x\"}"))
    }
}
