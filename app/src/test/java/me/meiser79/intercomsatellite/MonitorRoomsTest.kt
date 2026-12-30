package me.meiser79.intercomsatellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorRoomsTest {
    @Test
    fun aKioskHasItsRoomByName() {
        val rooms = MonitorRooms()
        rooms.put("Living room", "Living room", "192.168.1.25", 2360)
        assertEquals(2360, rooms.port("living room", "192.168.1.25"))
        assertEquals(0, rooms.port("Kitchen", "192.168.1.25"))
        assertEquals(0, rooms.port("", "192.168.1.25"))
    }

    /** A phone that left the home network: the gateway stands in for it at its own address. */
    @Test
    fun aPhoneThatMovedIsFoundAtTheGateway() {
        val rooms = MonitorRooms()
        rooms.put("Phone", "Phone", "192.168.1.12", 2360)
        rooms.put("bm-1", "Phone", "192.168.1.2", 2331)
        // The entry at the gateway's address has the gateway's port, the old one its own.
        assertEquals(2331, rooms.port("Phone", "192.168.1.2"))
        assertEquals(2360, rooms.port("Phone", "192.168.1.12"))
        // Elsewhere the latest counts.
        assertEquals(2331, rooms.port("Phone", "10.0.0.1"))
        assertTrue(rooms.lost("Phone"))
        assertEquals(2331, rooms.port("Phone", "192.168.1.12"))
        assertFalse(rooms.lost("Phone"))
        assertTrue(rooms.lost("bm-1"))
        assertEquals(0, rooms.port("Phone", "192.168.1.2"))
    }

    private fun entry(host: String, answered: Long, relay: Boolean = false, monitor: Boolean = true) =
        Peer(host, 2324, false).apply {
            id = "desk"
            status = Peer.Status.READY
            viaRelay = relay
            this.answered = answered
            babyMonitor = if (monitor) BabyMonitor.Probe.AVAILABLE else BabyMonitor.Probe.NONE
        }

    /** A sender that moved: its new entry counts as soon as it answered, not when the old one fails. */
    @Test
    fun aLostRoomGoesToTheEntryThatAnsweredLast() {
        val old = entry("10.0.0.5", answered = 1000)
        val gateway = entry("10.0.0.2", answered = 5000)
        val withoutMonitor = entry("10.0.0.9", answered = 9000, monitor = false)
        val list = listOf(old, gateway, withoutMonitor)
        assertTrue(MonitorRooms.where(list, "desk", linked = false) === gateway)
        // While linked, the entry reached directly stays, whichever answered last.
        val relayed = entry("10.0.0.7", answered = 9000, relay = true)
        assertTrue(MonitorRooms.where(listOf(relayed, old), "desk", linked = true) === old)
        // Unreachable entries and other kiosks never count.
        old.status = Peer.Status.UNREACHABLE
        assertTrue(MonitorRooms.where(listOf(old), "desk", linked = false) == null)
        assertTrue(MonitorRooms.where(list, "other", linked = false) == null)
        assertTrue(MonitorRooms.where(list, null, linked = false) == null)
    }
}
