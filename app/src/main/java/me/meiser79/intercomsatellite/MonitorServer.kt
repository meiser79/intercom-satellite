package me.meiser79.intercomsatellite

import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocketFactory
import org.json.JSONObject

/**
 * This phone as the sender of a baby monitor, in the protocol of the baby monitor plugin (its
 * README), so the app's monitor and a kiosk's plugin listen to it as to a kiosk:
 * `GET /babymonitor/identity` and the WebSocket `/babymonitor/listen`. Each listener has a gate of
 * its own; the room reaches it only while that gate is open, or always if it asks for that. PCM,
 * over TLS with the app's own certificate when the app is set to TLS, which listeners take
 * unchecked as kiosks take each other's. A listener that asks for G.722, through the gateway's
 * relay while the phone sends away from home, gets the room and sends its voice that way.
 */
internal class MonitorServer(
    port: Int,
    private val room: Room,
    /** The app's certificate with TLS on, else null for plain connections. */
    private val tls: SSLServerSocketFactory?,
) : NanoWSD(port) {
    /** What the server needs from the phone. */
    interface Room {
        /** The intercom key's fingerprint, as a listener compares it. */
        fun fingerprint(): String

        /** Who sent a valid, unused baby monitor token, or null. */
        fun verify(token: String?): String?

        fun listeners(count: Int)

        /** A listener started or stopped talking back. */
        fun talking(on: Boolean)

        /** A piece of a listener's voice, 16 kHz PCM16. */
        fun talk(pcm: ByteArray)

        /** Whether any listener's gate is open: the room makes a sound. */
        fun sound(on: Boolean)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    /** One for all listeners: they hear the same room. Only the microphone thread uses it. */
    private val probes = HashMap<String?, Long>()
    private val pings: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "monitor-ping").apply { isDaemon = true } }
    @Volatile private var paused: String? = null
    @Volatile private var talker: Listener? = null
    /** Whether any gate was open after the last frame, as the room was told. */
    private var sound = false
    /** Who the token of the request on this thread came from, for its socket. */
    private val from = ThreadLocal<String>()

    /** Whether listeners connect with TLS. */
    val secure: Boolean
        get() = tls != null

    /** Opens the port and pings the listeners. */
    fun open() {
        if (tls != null) makeSecure(tls, null)
        start(READ_TIMEOUT_MS, true)
        pings.scheduleWithFixedDelay(
            { for (l in listeners) l.ping() },
            PING_MS,
            PING_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    override fun stop() {
        pings.shutdownNow()
        for (l in listeners) l.end()
        listeners.clear()
        super.stop()
    }

    private fun anyGateOpen(): Boolean = listeners.any { it.gate.isOpen() }

    /** One frame of the room from the microphone thread. Never blocks. */
    fun feed(pcm: ByteArray) {
        if (talker != null || listeners.isEmpty()) return
        for (l in listeners) l.feed(pcm)
        sound()
    }

    private fun sound() {
        val now = anyGateOpen()
        synchronized(this) {
            if (now == sound) return
            sound = now
        }
        room.sound(now)
    }

    /** The microphone stopped, with a reason for the listeners, or null once it is back. */
    fun paused(reason: String?) {
        if (reason == paused) return
        paused = reason
        val msg = if (reason == null) Wire.obj("type", "resumed") else Wire.obj("type", "paused", "reason", reason)
        for (l in listeners) l.text(msg.toString())
    }

    override fun serve(s: IHTTPSession): Response {
        if (s.method != Method.GET) return IntercomServer.json(405, Wire.obj("error", "method"))
        return when (s.uri) {
            "/babymonitor/identity" -> {
                if (!probe(s.remoteIpAddress)) IntercomServer.json(429, Wire.obj("error", "too many probes"))
                else
                    IntercomServer.json(
                        200,
                        Wire.obj("version", VERSION, "key", room.fingerprint(), "listeners", listeners.size, "tls", secure),
                    )
            }
            "/babymonitor/listen" -> {
                @Suppress("DEPRECATION") val token = s.parms["token"]
                val who =
                    if ("websocket".equals(s.headers["upgrade"], ignoreCase = true)) room.verify(token) else null
                when {
                    who == null -> IntercomServer.json(403, Wire.obj("error", "refused"))
                    listeners.size >= MAX_LISTENERS -> IntercomServer.json(503, Wire.obj("error", "busy"))
                    else -> {
                        from.set(who)
                        try {
                            super.serve(s)
                        } finally {
                            from.remove()
                        }
                    }
                }
            }
            else -> IntercomServer.json(404, Wire.obj("error", "not found"))
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Listener(handshake, from.get() ?: "")

    private fun probe(address: String?): Boolean =
        // The relay hands every listener's stream over from 127.0.0.1; the gateway stands in for
        // them, so they do not share one probe a second.
        address == "127.0.0.1" ||
        synchronized(probes) {
            val now = System.currentTimeMillis()
            probes.entries.removeIf { it.value < now - 1000 }
            if (probes.containsKey(address) || probes.size > 256) return false
            probes[address] = now
            true
        }

    private fun gone(l: Listener) {
        if (listeners.remove(l)) {
            room.listeners(listeners.size)
            sound()
        }
        if (talker === l) {
            talker = null
            room.talking(false)
        }
    }

    /** One listener: its gate, what waits for it, and a thread that writes. */
    private inner class Listener(handshake: IHTTPSession, val who: String) : WebSocket(handshake) {
        val gate = VoxGate()
        /** The listener offered G.722, which NanoWSD answers with: a quarter of the data. */
        private val g722 =
            handshake.headers[G722.HEADER.lowercase()]?.split(",")?.firstOrNull()?.trim() == G722.NAME
        private val encoder = if (g722) G722.Encoder() else null
        private val decoder = if (g722) G722.Decoder() else null
        private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "monitor-send").apply { isDaemon = true } }
        private val preRoll = ArrayDeque<ByteArray>()
        private val queued = AtomicInteger()
        @Volatile private var always = false
        @Volatile private var levels = false
        @Volatile private var closed = false
        private var wasOpen = false
        private var frames = 0

        override fun onOpen() {
            listeners.add(this)
            room.listeners(listeners.size)
            text(
                Wire.obj(
                        "type", "hello",
                        "version", VERSION,
                        "codec", if (g722) "g722" else "pcm16",
                        "aboveFloorDb", gate.aboveFloorDb(),
                    )
                    .toString()
            )
            paused?.let { text(Wire.obj("type", "paused", "reason", it).toString()) }
        }

        /**
         * On the microphone thread: the gate, then the room as it is. Not louder, unlike the
         * plugin's: the phone's microphone hears far more than a kiosk's behind its echo canceller,
         * and even 12 dB more brought a whisper up to a shout and the listener back as feedback.
         */
        fun feed(pcm: ByteArray) {
            val open = gate.feed(pcm)
            if (open != wasOpen) {
                wasOpen = open
                text(Wire.obj("type", "gate", "open", open).toString())
            }
            if (open || always) {
                while (preRoll.isNotEmpty()) audio(preRoll.poll()!!)
                audio(pcm)
            } else {
                preRoll.add(pcm)
                if (preRoll.size > PRE_ROLL_FRAMES) preRoll.poll()
            }
            if (levels && ++frames % LEVEL_EVERY == 0) {
                text(
                    Wire.obj(
                            "type", "level",
                            "db", gate.levelDb(),
                            "floor", gate.floorDb(),
                            "threshold", gate.thresholdDb(),
                            "open", open,
                        )
                        .toString()
                )
            }
        }

        fun text(json: String) = enqueue { send(json) }

        private fun audio(pcm: ByteArray) {
            // Older frames go to a slow listener's head of line; beyond the limit new ones drop.
            if (queued.incrementAndGet() > QUEUE_FRAMES) {
                queued.decrementAndGet()
                return
            }
            // Encoded here, in order, on the microphone thread: G.722 keeps state across frames.
            val out = encoder?.encode(pcm) ?: pcm
            enqueue {
                try {
                    send(out)
                } finally {
                    queued.decrementAndGet()
                }
            }
        }

        fun ping() = enqueue { ping(ByteArray(0)) }

        /** The phone stopped sending: the listener hears a goodbye, as from a plugin that stops. */
        fun end() {
            enqueue { close(WebSocketFrame.CloseCode.GoingAway, "stopped", false) }
            writer.shutdown()
        }

        private fun enqueue(write: () -> Unit) {
            try {
                writer.execute {
                    try {
                        write()
                    } catch (e: IOException) {
                        failed()
                    }
                }
            } catch (shut: RejectedExecutionException) {
                // Closed; nothing left to send.
            }
        }

        override fun onMessage(frame: WebSocketFrame) {
            when (frame.opCode) {
                WebSocketFrame.OpCode.Text -> command(frame.textPayload)
                WebSocketFrame.OpCode.Binary ->
                    if (talker === this) room.talk(decoder?.decode(frame.binaryPayload) ?: frame.binaryPayload)
                else -> {}
            }
        }

        private fun command(text: String) {
            val m =
                try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return
                }
            when (m.optString("type")) {
                "gate" -> {
                    if (m.has("aboveFloorDb")) gate.setAboveFloorDb(m.optDouble("aboveFloorDb"))
                    if (m.has("always")) always = m.optBoolean("always")
                }
                "levels" -> levels = m.optBoolean("on")
                "talk" -> {
                    val on = m.optBoolean("on")
                    synchronized(this@MonitorServer) {
                        if (on && talker == null) {
                            talker = this
                            room.talking(true)
                        } else if (!on && talker === this) {
                            talker = null
                            room.talking(false)
                        }
                    }
                }
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, remote: Boolean) = failed()

        override fun onPong(frame: WebSocketFrame?) {}

        override fun onException(e: IOException?) = failed()

        private fun failed() {
            if (closed) return
            closed = true
            writer.shutdown()
            gone(this)
        }
    }

    companion object {
        const val PORT = 2360
        const val VERSION = "1"
        const val MAX_LISTENERS = 8
        /** About a second of room before the gate opens, so the first cry is not cut off. */
        const val PRE_ROLL_FRAMES = 12
        /** Levels twice a second: every sixth frame of 80 ms. */
        const val LEVEL_EVERY = 6
        const val QUEUE_FRAMES = 50
        const val PING_MS = 15000L
        /** Without anything from a listener for this long, its socket is closed. */
        const val READ_TIMEOUT_MS = 45000
    }
}
