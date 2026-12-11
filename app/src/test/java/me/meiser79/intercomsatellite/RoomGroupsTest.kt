package me.meiser79.intercomsatellite

import androidx.core.content.edit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomGroupsTest {
    @Test
    fun membershipSurvivesRestartAndRenameWithoutChangingIdentity() {
        val prefs = TestPreferences.create()
        val groups = RoomGroups(prefs)
        val group = groups.save(null, " Ground floor ", listOf("kitchen", "hall", "kitchen"))
        var restored = RoomGroups(prefs).list()[0]
        assertEquals("Ground floor", restored.name)
        assertEquals(setOf("kitchen", "hall"), restored.members)
        groups.save(restored.id, "Downstairs", setOf("hall"))
        restored = RoomGroups(prefs).list()[0]
        assertEquals(group.id, restored.id)
        assertEquals("Downstairs", restored.name)
        assertEquals(setOf("hall"), restored.members)
        groups.remove(group.id)
        assertTrue(RoomGroups(prefs).list().isEmpty())
    }

    @Test
    fun invalidEditsDoNotReplaceExistingGroup() {
        val prefs = TestPreferences.create()
        val groups = RoomGroups(prefs)
        val group = groups.save(null, "Upstairs", setOf("bedroom"))
        assertThrows(IllegalArgumentException::class.java) { groups.save(group.id, "", setOf("bedroom")) }
        assertThrows(IllegalArgumentException::class.java) { groups.save(group.id, "Upstairs", setOf()) }
        assertThrows(IllegalArgumentException::class.java) { groups.save(null, "upstairs", setOf("kitchen")) }
        val tooMany = (0 until 33).map { "room-$it" }.toSet()
        assertThrows(IllegalArgumentException::class.java) { groups.save(group.id, "Upstairs", tooMany) }
        assertEquals(1, groups.list().size)
        assertEquals(setOf("bedroom"), groups.list()[0].members)
    }

    @Test
    fun corruptStoredDataDoesNotCrashSettings() {
        val prefs = TestPreferences.create()
        prefs.edit { putString("roomGroups", "invalid json") }
        assertTrue(RoomGroups(prefs).list().isEmpty())
    }
}
