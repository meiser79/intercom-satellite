package me.meiser79.intercomsatellite

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLinkTest {
    /** A socket that keeps what is sent; the engine's video tests use it too. */
    internal class FakeLink : IntercomServer.Link {
        val texts = ArrayList<String>()
        val bytes = ArrayList<ByteArray>()
        var closed = false

        override fun text(text: String) {
            texts.add(text)
        }

        override fun bytes(bytes: ByteArray) {
            this.bytes.add(bytes)
        }

        override fun close() {
            closed = true
        }

        override fun ping() {}
    }

    private val socket = FakeLink()
    private val frames = ArrayList<ByteArray>()
    private val messages = ArrayList<JSONObject>()
    private var keysWanted = 0
    private val rates = ArrayList<Int>()
    private var now = 1_000L
    private val link =
        VideoLink(
            socket,
            object : VideoLink.Events {
                override fun frame(frame: ByteArray) {
                    frames.add(frame)
                }

                override fun message(message: JSONObject) {
                    messages.add(message)
                }

                override fun wantKey() {
                    keysWanted++
                }

                override fun bitrate(bitrate: Int) {
                    rates.add(bitrate)
                }
            },
            500_000,
            { now },
        )

    @Test
    fun acknowledgesEachFrameReceived() {
        link.receive(null, frame(true))
        link.receive(null, frame(false))
        assertEquals(2, frames.size)
        assertEquals(2, socket.texts.size)
        val ack = JSONObject(socket.texts[1])
        assertEquals("ack", ack.getString("type"))
        assertEquals(2, ack.getInt("n"))
    }

    @Test
    fun fallsBackToTheNextKeyFrameWhenTooFarBehind() {
        link.sendFrame(frame(true))
        for (i in 1 until VideoLink.MAX_IN_FLIGHT) link.sendFrame(frame(false))
        assertEquals(VideoLink.MAX_IN_FLIGHT, socket.bytes.size)
        link.sendFrame(frame(false))
        assertEquals(1, link.dropped())
        assertEquals(0, keysWanted)
        // Acknowledged, but the decoder would see a gap: only a key frame goes next, asked for
        // once at once.
        link.receive("{\"type\":\"ack\",\"n\":6}", null)
        link.sendFrame(frame(false))
        link.sendFrame(frame(false))
        assertEquals(VideoLink.MAX_IN_FLIGHT, socket.bytes.size)
        assertEquals(1, keysWanted)
        link.sendFrame(frame(true))
        assertEquals(VideoLink.MAX_IN_FLIGHT + 1, socket.bytes.size)
        link.sendFrame(frame(false))
        assertEquals(VideoLink.MAX_IN_FLIGHT + 2, socket.bytes.size)
    }

    /** A second with drops takes the bitrate down; clean seconds bring it back up, step by step. */
    @Test
    fun dropsTakeTheBitrateDownAndCleanSecondsUp() {
        for (i in 0..VideoLink.MAX_IN_FLIGHT) link.sendFrame(frame(i == 0))
        assertEquals(1, link.dropped())
        now += 1_000
        link.sendFrame(frame(false))
        assertEquals(listOf(350_000), rates)
        // Room again, and three clean seconds: 20 % up.
        link.receive("{\"type\":\"ack\",\"n\":6}", null)
        var n = 6
        for (s in 1..3) {
            now += 1_000
            link.sendFrame(frame(true))
            link.receive("{\"type\":\"ack\",\"n\":" + ++n + "}", null)
        }
        assertEquals(listOf(350_000, 420_000), rates)
        assertTrue(link.stats().endsWith("bitrate down to 350 kbit/s, last 420 kbit/s"))
    }

    /**
     * A key frame asked for means frames were lost on the way, as the gateway drops what the tunnel
     * does not carry while it acknowledges each frame itself: the bitrate comes down as for a drop.
     */
    @Test
    fun aKeyRequestTakesTheBitrateDown() {
        link.sendFrame(frame(true))
        link.receive("{\"type\":\"ack\",\"n\":1}", null)
        link.receive("{\"type\":\"key\"}", null)
        now += 1_000
        link.sendFrame(frame(true))
        assertEquals(listOf(350_000), rates)
        assertEquals("the encoder still makes the key frame", "key", messages.last().optString("type"))
        assertEquals(0, link.dropped())
    }

    @Test
    fun theBitrateStaysBetweenTheLowestAndTheQualitys() {
        val r = VideoRate(500_000)
        var t = 1L
        r.frame(true, t)
        repeat(20) {
            t += 1_000
            r.frame(true, t)
        }
        assertEquals(VideoRate.LOWEST, r.rate)
        repeat(60) {
            t += 1_000
            r.frame(false, t)
        }
        assertEquals(500_000, r.rate)
        assertEquals(VideoRate.LOWEST, r.low)
    }

    /** Through the relay an acknowledgement takes longer: a second of frames may be on its way. */
    @Test
    fun relayedVideoHasMoreFramesOnItsWay() {
        val relayed = FakeLink()
        val far =
            VideoLink(
                relayed,
                object : VideoLink.Events {
                    override fun frame(frame: ByteArray) {}

                    override fun message(message: JSONObject) {}
                },
                maxInFlight = VideoLink.RELAYED_IN_FLIGHT,
            )
        for (i in 0..VideoLink.RELAYED_IN_FLIGHT) far.sendFrame(frame(i == 0))
        assertEquals(VideoLink.RELAYED_IN_FLIGHT, relayed.bytes.size)
        assertEquals(1, far.dropped())
    }

    @Test
    fun ignoresAcknowledgementsOfFramesNeverSent() {
        link.receive("{\"type\":\"ack\",\"n\":100}", null)
        for (i in 0 until VideoLink.MAX_IN_FLIGHT + 1) link.sendFrame(frame(i == 0))
        assertEquals(VideoLink.MAX_IN_FLIGHT, socket.bytes.size)
    }

    @Test
    fun passesOtherMessagesOnAndSkipsGarbage() {
        link.receive("{\"type\":\"camera\",\"on\":true}", null)
        link.receive("not json", null)
        assertEquals(1, messages.size)
        assertTrue(messages[0].getBoolean("on"))
        assertTrue(socket.texts.isEmpty())
    }

    companion object {
        fun frame(key: Boolean): ByteArray = byteArrayOf(if (key) 1 else 0, 0, 16, 0, 16, 0, 0, 0, 0, 0x41)
    }
}
