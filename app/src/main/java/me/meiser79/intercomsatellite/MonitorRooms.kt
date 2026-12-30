package me.meiser79.intercomsatellite

/**
 * The baby monitors announced over mDNS, as the kiosks' plugins and phones that send announce
 * them, and the Intercom Gateway for a phone that sends away from home. A kiosk in the list has
 * its room by its name, which differs between rooms. One room can have two announcements at once,
 * as a phone that left the home network has its own until it goes and the gateway's: the latest
 * counts, and one at the kiosk's address before others.
 */
internal class MonitorRooms {
    companion object {
        /**
         * Where the room with this kiosk id is now, among the list's entries. While the link is
         * up, its entry reached directly if there is one. While it is lost, the entry that
         * answered last and has the baby monitor: after the sender changed network, its old entry
         * still counts as ready until its next check fails, and the new one, as the gateway's for a
         * sender away from home, would otherwise wait for that.
         */
        fun where(peers: Collection<Peer>, id: String?, linked: Boolean): Peer? {
            if (id.isNullOrEmpty()) return null
            val room = peers.filter { it.id == id && it.status != Peer.Status.UNREACHABLE }
            if (!linked)
                room.filter { it.babyMonitor == BabyMonitor.Probe.AVAILABLE }.maxByOrNull { it.answered }?.let { return it }
            return room.minByOrNull { it.viaRelay }
        }
    }

    private class Room(val name: String, val host: String, val port: Int, val seq: Long)

    /** By the mDNS service name, which Android may have made unique. */
    private val byService = HashMap<String, Room>()
    private var seq = 0L

    @Synchronized
    fun put(service: String, name: String, host: String, port: Int) {
        byService[service] = Room(name, host, port, ++seq)
    }

    /** The announcement went; true when that changed a room. */
    @Synchronized fun lost(service: String): Boolean = byService.remove(service) != null

    /** The port of the room of this name for a kiosk at [host], or 0 when none is announced. */
    @Synchronized
    fun port(name: String, host: String): Int {
        if (name.isEmpty()) return 0
        val rooms = byService.values.filter { it.name.equals(name, ignoreCase = true) }
        return (rooms.filter { it.host == host }.maxByOrNull { it.seq } ?: rooms.maxByOrNull { it.seq })?.port ?: 0
    }
}
