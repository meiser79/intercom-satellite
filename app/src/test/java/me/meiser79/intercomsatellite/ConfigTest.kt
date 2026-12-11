package me.meiser79.intercomsatellite

import androidx.core.content.edit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    @Test
    fun legacyManualDndStaysUnlimited() {
        val prefs = TestPreferences.create()
        prefs.edit { putBoolean("dnd", true) }
        val config = Config(prefs) { Long.MAX_VALUE }
        assertTrue(config.dnd())
        assertEquals(0, config.dndUntil())
    }

    @Test
    fun timedDndSurvivesRestartAndExpiresAtExactDeadline() {
        val now = AtomicLong(1000)
        val prefs = TestPreferences.create()
        Config(prefs, now::get).snoozeUntil(5000)
        val restored = Config(prefs, now::get)
        assertTrue(restored.dnd())
        assertTrue(restored.advertisedDnd())
        now.set(4999)
        assertTrue(restored.blocks("kitchen"))
        now.set(5000)
        assertFalse(restored.dnd())
        assertFalse(restored.blocks("kitchen"))
        assertFalse(restored.advertisedDnd())
    }

    @Test
    fun manualToggleClearsOldDeadline() {
        val now = AtomicLong(1000)
        val config = Config(TestPreferences.create(), now::get)
        config.snoozeUntil(5000)
        config.setDnd(false)
        assertFalse(config.dnd())
        assertEquals(0, config.dndUntil())
        config.setDnd(true)
        now.set(6000)
        assertTrue(config.dnd())
    }

    @Test
    fun expirationPreservesQuietHoursAndTheirExceptions() {
        val now = AtomicLong(1000)
        val prefs = TestPreferences.create()
        prefs.edit {
            putBoolean("quietEnabled", true)
            putInt("quietDays", 127)
            putInt("quietStart", 0)
            putInt("quietEnd", 0)
            putStringSet("quietExceptions", setOf("door"))
        }
        val config = Config(prefs, now::get)
        config.snoozeUntil(2000)
        assertTrue(config.blocks("door"))
        now.set(2000)
        assertFalse(config.blocks("door"))
        assertTrue(config.blocks("bedroom"))
        assertTrue(config.quiet())
    }

    @Test
    fun announcementPreferenceDefaultsOnAndPersistsSeparately() {
        val prefs = TestPreferences.create()
        assertTrue(Config(prefs) { 1000 }.acceptAnnouncements())
        prefs.edit { putBoolean("acceptAnnouncements", false) }
        val restored = Config(prefs) { 1000 }
        assertFalse(restored.acceptAnnouncements())
        assertFalse(restored.blocks("kitchen"))
        assertFalse(restored.advertisedDnd())
    }

    @Test
    fun androidDndOnlyCountsWhenFollowed() {
        val config = Config(TestPreferences.create()) { 1000 }
        config.androidDnd = { true }
        assertFalse(config.androidDnd())
        assertFalse(config.blocks("kitchen"))
        assertFalse(config.advertisedDnd())
        config.setFollowAndroidDnd(true)
        assertTrue(config.androidDnd())
        assertTrue(config.blocks("kitchen"))
        assertTrue(config.advertisedDnd())
        assertFalse(config.dnd())
        config.androidDnd = { false }
        assertFalse(config.blocks("kitchen"))
        assertFalse(config.advertisedDnd())
    }

    @Test
    fun nextAvailabilityChangeIsTheSnoozeEnd() {
        val now = AtomicLong(1000)
        val config = Config(TestPreferences.create(), now::get)
        assertEquals(0, config.nextAvailabilityChange())
        config.snoozeUntil(5000)
        assertEquals(5000, config.nextAvailabilityChange())
        now.set(6000)
        assertEquals("an ended snooze changes nothing more", 0, config.nextAvailabilityChange())
        config.prefs.edit { putBoolean("quietEnabled", true) }
        assertTrue(config.nextAvailabilityChange() > 6000)
    }
}
