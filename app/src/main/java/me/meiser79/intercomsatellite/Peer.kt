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
        CONFIRM_CERT(R.string.peer_confirm_cert),
    }

    var id = ""
    var name = ""
    var version = ""
    var candidatePin = ""
    var status = Status.CHECKING
    var adminPort = port
    var candidatePort = 2324
    var adminTls = tls
    var ready = false
    var manual = false

    /** Reached through the gateway's relay rather than directly on the network. */
    var viaRelay = false

    /** Whether the kiosk takes video calls. */
    var video = false

    /** Whether the kiosk takes a call back after the phone's network changed (resume). */
    var resume = false
    var checked = 0L

    /** When it last answered, or was found; found devices that stop answering are dropped. */
    var seen = 0L

    fun base(admin: Boolean): String =
        (if (if (admin) adminTls else tls) "https://" else "http://") +
            (if (host.contains(":")) "[$host]" else host) +
            ":" +
            (if (admin) adminPort else port)

    fun addressKey(): String = "$host:$adminPort"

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
