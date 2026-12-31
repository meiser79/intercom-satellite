package me.meiser79.intercomsatellite

/** Where a kiosk answers: its address and admin port, with TLS, directly or through the relay. */
data class Endpoint(val host: String, val port: Int, val tls: Boolean, val relay: Boolean = false) {
    fun key(): String = "$host:$port"
}

/** A kiosk as a source names it; the id is empty until the kiosk has said it. */
data class Sighting(val id: String, val name: String, val at: Endpoint)

/**
 * Which kiosks there are, from the sources that know: addresses added by hand, mDNS on the network
 * and the gateway's list through the relay. Each source keeps its own view; the list is computed
 * from all of them by [reconcile], one entry per kiosk, and a kiosk leaves it only when no source
 * names it any more. How a kiosk is reached is the check's business, not the list's.
 */
internal class KioskList(private val own: () -> String) {
    /** Addresses added by hand, by address. */
    private val manual = LinkedHashMap<String, Endpoint>()

    /** The id each address added by hand answered with, by address. */
    private val manualIds = HashMap<String, String>()

    /** Kiosks mDNS resolved, by service name, with when each was last seen there. */
    private val network = HashMap<String, Sighting>()
    private val networkSeen = HashMap<String, Long>()

    /** The gateway's last list; kept while the tunnel is down, cleared with the relay. */
    private var relay: List<Sighting> = emptyList()

    @Synchronized
    fun addManual(at: Endpoint) {
        manual[at.key()] = at
    }

    @Synchronized
    fun manualList(): List<Endpoint> = ArrayList(manual.values)

    /** Takes out the addresses added by hand that lead to [p]. */
    @Synchronized
    fun removeManual(p: Peer) {
        val key = keyOf(p)
        manual.keys.removeIf { keyFor(manualIds[it] ?: "", it) == key }
    }

    @Synchronized
    fun found(service: String, s: Sighting, now: Long) {
        network[service] = s
        networkSeen[service] = now
    }

    @Synchronized
    fun lost(service: String) {
        network.remove(service)
        networkSeen.remove(service)
    }

    /**
     * A direct check of [at] answered, or failed. An answer counts as being seen on the network;
     * a failure drops the mDNS entries at that address that were not seen for [staleMs]: the kiosk
     * then stays only if another source still names it.
     *
     * @return whether a source changed
     */
    @Synchronized
    fun direct(at: Endpoint, answered: Boolean, now: Long, staleMs: Long): Boolean {
        var changed = false
        val it = network.entries.iterator()
        while (it.hasNext()) {
            val (service, s) = it.next()
            if (s.at.key() != at.key()) continue
            if (answered) networkSeen[service] = now
            else if (now - (networkSeen[service] ?: 0L) > staleMs) {
                it.remove()
                networkSeen.remove(service)
                changed = true
            }
        }
        return changed
    }

    /** The mDNS services last resolved to [at]. */
    @Synchronized
    fun servicesAt(at: Endpoint): List<String> = network.filterValues { it.at.key() == at.key() }.keys.toList()

    /** The id an address added by hand answered with, so its entry joins the kiosk's. */
    @Synchronized
    fun answered(at: Endpoint, id: String): Boolean {
        val key = at.key()
        if (!manual.containsKey(key) || manualIds[key] == id) return false
        manualIds[key] = id
        return true
    }

    /** The gateway's list, or none once the relay is switched off or set up anew. */
    @Synchronized
    fun relayList(list: List<Sighting>) {
        relay = list
    }

    @Synchronized
    fun relayCount(): Int = relay.count { it.id != own() }

    /**
     * Brings [peers] in line with the sources: one entry per kiosk, keyed by its id, or by its
     * address while it has not said its id. Entries that stay keep their object, so a call or the
     * screen holding one keeps it; their path changes only when it no longer exists.
     *
     * @return the entries that are new, to be checked
     */
    @Synchronized
    fun reconcile(peers: MutableMap<String, Peer>): List<Peer> {
        val self = own()
        val wants = LinkedHashMap<String, Want>()
        fun want(id: String, at: Endpoint): Want? {
            if (id.isNotEmpty() && id == self) return null
            return wants.getOrPut(keyFor(id, at.key())) { Want(id) }
        }
        for ((key, at) in manual) want(manualIds[key] ?: "", at)?.let {
            it.manual = true
            if (it.direct == null) it.direct = at
        }
        for (s in network.values) want(s.id, s.at)?.let {
            it.direct = s.at
            if (it.name.isEmpty()) it.name = s.name
        }
        for (s in relay) want(s.id, s.at)?.let {
            it.relayed = s.at.copy(relay = true)
            it.home = s.at.copy(relay = false)
            if (it.name.isEmpty()) it.name = s.name
        }
        // An address added by hand whose kiosk said its id moves to the id's entry.
        val byAddress = HashMap<String, Peer>()
        for ((key, p) in peers) if (key.startsWith(ADDRESS)) byAddress[key] = p
        peers.keys.retainAll(wants.keys)
        val added = ArrayList<Peer>()
        for ((key, w) in wants) {
            var p = peers[key]
            if (p == null) {
                p = w.direct?.let { byAddress[ADDRESS + it.key()] }
                if (p == null) {
                    val first = w.direct ?: w.relayed!!
                    p = Peer(first.host, first.port, first.tls)
                    added.add(p)
                }
                peers[key] = p
            }
            // Not under the kiosk's lock, which a check holds while it asks the network and then
            // reports here.
            if (w.id.isNotEmpty()) p.id = w.id
            if (p.name.isEmpty()) p.name = w.name
            p.manual = w.manual
            p.direct = w.direct ?: w.home
            p.relayed = w.relayed
            // A new kiosk starts on the path its sources suggest; one whose path no longer exists,
            // such as after a new address or without the relay, takes the other.
            val path = p.path()
            if (p in added || (path != p.direct && path != p.relayed))
                p.use(w.direct ?: p.relayed ?: p.direct!!)
        }
        return added
    }

    /** What the sources say of one kiosk. */
    private class Want(val id: String) {
        var name = ""
        var manual = false

        /** Its address from mDNS, or added by hand. */
        var direct: Endpoint? = null

        /** Its address at home as the gateway names it, to try directly on a local network. */
        var home: Endpoint? = null

        /** The same address through the relay's tunnel. */
        var relayed: Endpoint? = null
    }

    companion object {
        /** The prefix of the key of a kiosk that has not said its id yet. */
        const val ADDRESS = "@"

        fun keyFor(id: String, address: String): String = id.ifEmpty { ADDRESS + address }

        fun keyOf(p: Peer): String = keyFor(p.id, p.direct?.key() ?: p.addressKey())
    }
}
