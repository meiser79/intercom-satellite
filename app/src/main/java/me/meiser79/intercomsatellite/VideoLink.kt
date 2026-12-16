package me.meiser79.intercomsatellite

import org.json.JSONObject

/**
 * The video socket of a call, in both directions. A WebSocket buffers whatever it is given, so on a
 * slow link video would fall further and further behind. The far side acknowledges each frame:
 * past [MAX_IN_FLIGHT] unacknowledged frames this side drops, then waits for a key frame so the
 * decoder never sees a gap.
 */
internal class VideoLink(val link: IntercomServer.Link, private val events: Events) {
    interface Events {
        fun frame(frame: ByteArray)

        fun message(message: JSONObject)
    }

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
        synchronized(this) {
            if (sent - acked >= MAX_IN_FLIGHT || (waitingKey && !key)) {
                waitingKey = true
                dropped++
                return
            }
            waitingKey = false
            sent++
        }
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
    fun stats(): String = "sent $sent frames, dropped $dropped, received $received"

    fun close() {
        link.close()
    }

    companion object {
        const val MAX_IN_FLIGHT = 6
    }
}
