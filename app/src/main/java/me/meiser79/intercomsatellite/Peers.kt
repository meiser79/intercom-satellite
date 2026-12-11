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

    fun anyReady(engine: Engine): Boolean = engine.peers.values.any { it.ready }
}
