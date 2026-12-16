package me.meiser79.intercomsatellite

import org.json.JSONObject

/**
 * The video socket of a call, in both directions. A WebSocket buffers whatever it is given, so on a
 * slow link video would fall further and further behind. The far side acknowledges each frame:
 * past [maxInFlight] unacknowledged frames this side drops, then waits for a key frame so the
 * decoder never sees a gap, and asks the encoder for one as soon as there is room again rather
 * than waiting up to two seconds for the next. The drops also take the encoder's bitrate down
 * ([VideoRate]), up to [highest] at most, and so does a request for a key frame: the far side
 * lost frames, or the gateway dropped them on their way, as it acknowledges an intercom's frames
 * itself on the home network and drops what the tunnel does not carry. Through the relay an
 * acknowledgement takes longer than
 * six frames last, so there [maxInFlight] is [RELAYED_IN_FLIGHT], a second of frames.
 */
internal class VideoLink(
    val link: IntercomServer.Link,
    private val events: Events,
    highest: Int = CameraSender.quality(null)[3],
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxInFlight: Int = MAX_IN_FLIGHT,
) {
    interface Events {
        fun frame(frame: ByteArray)

        fun message(message: JSONObject)

        /** The link has room again after drops: the next frame should be a key frame. */
        fun wantKey() {}

        /** The encoder should send at [bitrate] bit/s now. */
        fun bitrate(bitrate: Int) {}
    }

    private val rate = VideoRate(highest)
    private var keyAsked = false

    private var sent = 0
    private var acked = 0
    private var received = 0
    private var dropped = 0
    private var waitingKey = false

    /** One message from the socket. */
    fun receive(text: String?, bytes: ByteArray?) {
        if (bytes != null) {
            val n = synchronized(this) { ++received }
            send(Wire.obj("type", "ack", "n", n))
            events.frame(bytes)
            return
        }
        if (text == null) return
        val message =
            try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
        if (message.optString("type") == "ack") {
            val n = message.optInt("n", -1)
            synchronized(this) { if (n > acked && n <= sent) acked = n }
            return
        }
        if (message.optString("type") == "key") {
            val next = synchronized(this) { rate.frame(true, clock()) }
            if (next > 0) events.bitrate(next)
        }
        events.message(message)
    }

    fun send(message: JSONObject) {
        try {
            link.text(message.toString())
        } catch (ignored: RuntimeException) {
        }
    }

    /** Sends [frame] unless the link has fallen behind. */
    fun sendFrame(frame: ByteArray) {
        val key = VideoWire.isKey(frame)
        var ask = false
        val send: Boolean
        val next: Int
        synchronized(this) {
            val full = sent - acked >= maxInFlight
            send = !full && (!waitingKey || key)
            if (send) {
                waitingKey = false
                keyAsked = false
                sent++
            } else {
                waitingKey = true
                dropped++
                if (!full && !keyAsked) {
                    keyAsked = true
                    ask = true
                }
            }
            next = rate.frame(!send, clock())
        }
        if (next > 0) events.bitrate(next)
        if (ask) events.wantKey()
        if (!send) return
        try {
            link.bytes(frame)
        } catch (ignored: RuntimeException) {
        }
    }

    @Synchronized fun sent(): Int = sent

    @Synchronized fun dropped(): Int = dropped

    @Synchronized fun received(): Int = received

    /** For the call's quality in the diagnostics. */
    @Synchronized
    fun stats(): String =
        "sent $sent frames, dropped $dropped, received $received, bitrate down to " +
            rate.low / 1000 + " kbit/s, last " + rate.rate / 1000 + " kbit/s"

    fun close() {
        link.close()
    }

    companion object {
        const val MAX_IN_FLIGHT = 6
        const val RELAYED_IN_FLIGHT = 15
    }
}
