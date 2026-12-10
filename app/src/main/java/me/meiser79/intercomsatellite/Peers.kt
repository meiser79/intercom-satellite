package me.meiser79.intercomsatellite

internal object Peers {
    /** Favorites first, then reachable kiosks, then by display name. */
    fun sorted(engine: Engine, config: Config): ArrayList<Peer> {
        val list = ArrayList(engine.peers.values)
        list.sortWith(
            compareBy<Peer>({ !config.favorite(it.id) }, { !it.ready }, { config.display(it) })
        )
        return list
    }

    /**
     * The reachable kiosk with this ID; at home a kiosk can also be listed through the relay,
     * whose tunnel is then paused, so the direct one comes first.
     */
    fun ready(engine: Engine, id: String): Peer? =
        engine.peers.values.filter { it.id == id && it.ready }.minByOrNull { it.viaRelay }

    fun anyReady(engine: Engine): Boolean = engine.peers.values.any { it.ready }
}
