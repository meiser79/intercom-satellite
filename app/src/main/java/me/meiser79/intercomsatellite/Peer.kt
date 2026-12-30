package me.meiser79.intercomsatellite

import org.json.JSONObject

class Peer(
    var host: String,
    var port: Int,
    var tls: Boolean,
) {
    /** Reachability of a kiosk as shown in the list. */
    enum class Status(val label: Int) {
        CHECKING(R.string.peer_checking),
        READY(R.string.peer_ready),
        UNREACHABLE(R.string.peer_unreachable),
        OFF(R.string.peer_off),
        DND(R.string.peer_dnd),
        KEY_MISMATCH(R.string.peer_key_mismatch),
        TLS_MISMATCH(R.string.peer_tls_mismatch),
    }

    var id = ""
    var name = ""
    var version = ""
    var status = Status.CHECKING
    var adminPort = port
    var adminTls = tls
    var ready = false
    var manual = false

    /** Reached through the gateway's relay rather than directly on the network. */
    var viaRelay = false

    /**
     * Where the sources say the kiosk answers directly: found by mDNS, added by hand, or its
     * address at home as the gateway names it. Null when none does.
     */
    var direct: Endpoint? = null

    /** Where it answers through the relay's tunnel; null when the gateway does not name it. */
    var relayed: Endpoint? = null

    /** Whether the kiosk takes video calls. */
    var video = false

    /** Whether the kiosk has the baby monitor plugin, and with this phone's key; asked at each check at home. */
    @Volatile internal var babyMonitor = BabyMonitor.Probe.NONE

    /** The baby monitor plugin's port, from the gateway's kiosk list; 0 when it does not say. */
    @Volatile var monitorPort = 0

    /** Whether the kiosk takes a call back after the phone's network changed (resume). */
    var resume = false
    var checked = 0L

    /** When it last answered a check as this kiosk. */
    @Volatile var answered = 0L

    fun base(admin: Boolean): String =
        (if (if (admin) adminTls else tls) "https://" else "http://") +
            (if (host.contains(":")) "[$host]" else host) +
            ":" +
            (if (admin) adminPort else port)

    fun addressKey(): String = "$host:$adminPort"

    /** The path the kiosk is reached on now. */
    fun path(): Endpoint = Endpoint(host, adminPort, adminTls, viaRelay)

    /** Reaches the kiosk on [e] from now on. */
    fun use(e: Endpoint) {
        host = e.host
        adminPort = e.port
        adminTls = e.tls
        viaRelay = e.relay
    }

    fun json(): JSONObject =
        Wire.obj(
            "id", id, "name", name, "address", host, "port", port, "version", version, "tls", tls,
        )

    companion object {
        fun from(j: JSONObject, actualHost: String): Peer =
            Peer(actualHost, j.optInt("port", 2324), j.optBoolean("tls")).apply {
                id = j.optString("id")
                name = j.optString("name", "")
                version = j.optString("version")
            }
    }
}
