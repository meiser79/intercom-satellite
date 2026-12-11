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
            },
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
        // Acknowledged, but the decoder would see a gap: only a key frame goes next.
        link.receive("{\"type\":\"ack\",\"n\":6}", null)
        link.sendFrame(frame(false))
        assertEquals(VideoLink.MAX_IN_FLIGHT, socket.bytes.size)
        link.sendFrame(frame(true))
        assertEquals(VideoLink.MAX_IN_FLIGHT + 1, socket.bytes.size)
        link.sendFrame(frame(false))
        assertEquals(VideoLink.MAX_IN_FLIGHT + 2, socket.bytes.size)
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
