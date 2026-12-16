package me.meiser79.intercomsatellite

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AnnouncementTest {
    private lateinit var engine: Engine
    private lateinit var audio: AudioPipe
    private lateinit var accepting: IntercomServer
    private lateinit var declining: IntercomServer
    private val connected = CountDownLatch(1)
    private val wire = Wire("shared")
    private val goodInvites = AtomicInteger()
    private val badInvites = AtomicInteger()

    private fun kiosk(status: String, acceptsAudio: Boolean = true): IntercomServer.Listener =
        object : IntercomServer.Listener {
            override fun identity(host: String?, port: Int): JSONObject = Wire.obj("id", status)

            override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
                if (wire.verify(token, body.optString("call")) == null) return Wire.obj("code", 403)
                (if (status == "listening") goodInvites else badInvites).incrementAndGet()
                return Wire.obj("status", status)
            }

            override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject =
                Wire.obj("ok", wire.verify(token, id) != null)

            override fun allowAudio(id: String, token: String?, host: String?): Boolean =
                acceptsAudio && wire.verify(token, id) != null

            override fun attach(id: String, link: IntercomServer.Link) {
                connected.countDown()
            }

            override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {}

            override fun disconnected(id: String, link: IntercomServer.Link) {}
        }

    @Before
    fun setup() {
        val config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.name()).thenReturn("Phone")
        audio = mock(AudioPipe::class.java)
        `when`(audio.microphoneAvailable).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, audio)
        engine.running = true
        accepting = IntercomServer(0, kiosk("listening"), false, false)
        accepting.start(15000, true)
        declining = IntercomServer(0, kiosk("busy"), false, false)
        declining.start(15000, true)
        val good = Peer("127.0.0.1", accepting.listeningPort, false)
        good.id = "good"
        good.name = "Kitchen"
        good.ready = true
        val bad = Peer("127.0.0.1", declining.listeningPort, false)
        bad.id = "bad"
        bad.name = "Hall"
        bad.ready = true
        engine.peers[good.addressKey()] = good
        engine.peers[bad.addressKey()] = bad
    }

    @After
    fun cleanup() {
        engine.stop()
        accepting.stop()
        declining.stop()
    }

    @Test
    fun rejectionOfOneKioskKeepsOtherAnnouncementOpen() {
        engine.announce()
        awaitConnected()
        verify(audio).start(true)
        awaitDetail("Hall · Kiosk is busy")
        assertEquals(CallState.BROADCASTING, engine.state)
        engine.talk(true)
        assertTrue(engine.sending)
        verify(audio).sending(true)
        engine.finish("Announcement ended", true)
        assertEquals(CallState.IDLE, engine.state)
    }

    /**
     * The engine adds the link and then writes the room's status in one block under its own lock,
     * so the link is only checked under that lock; otherwise the status may still lag.
     */
    private fun awaitConnected() {
        assertTrue(connected.await(10, TimeUnit.SECONDS))
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            if (synchronized(engine) { engine.announcementLinks.isNotEmpty() }) break
            Thread.sleep(10)
        }
        assertEquals(CallState.BROADCASTING, engine.state)
        assertEquals(1, engine.announcementLinks.size)
    }

    private fun finishAndDrain() {
        engine.finish("Test ended", true)
        engine.io.shutdown()
        assertTrue(engine.io.awaitTermination(10, TimeUnit.SECONDS))
    }

    private fun awaitDetail(expected: String) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!engine.detail.contains(expected) && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(engine.detail, engine.detail.contains(expected))
    }

    @Test
    fun selectedGroupNeverInvitesOtherAvailableKiosks() {
        engine.announce(setOf("good"), "Ground floor")
        awaitConnected()
        assertEquals("Ground floor", engine.announcementTitle)
        assertTrue(engine.detail.contains("Kitchen · Connected"))
        assertFalse(engine.detail.contains("Hall"))
        finishAndDrain()
        assertEquals(1, goodInvites.get())
        assertEquals(0, badInvites.get())
    }

    @Test
    fun emptyOrOfflineGroupNeverFallsBackToEveryone() {
        engine.announce(setOf(), "Empty")
        assertEquals(CallState.IDLE, engine.state)
        engine.announce(setOf("offline"), "Offline")
        assertEquals(CallState.IDLE, engine.state)
        assertTrue(engine.detail.contains("reachable"))
        assertEquals(0, goodInvites.get())
        assertEquals(0, badInvites.get())
        verify(audio, never()).start(anyBoolean())
    }

    @Test
    fun sameIdentityOnTwoAddressesIsInvitedOnlyOnce() {
        val duplicate = Peer("localhost", accepting.listeningPort, false)
        duplicate.id = "good"
        duplicate.ready = true
        engine.peers[duplicate.addressKey()] = duplicate
        engine.announce(setOf("good"), "Kitchen")
        awaitConnected()
        finishAndDrain()
        assertEquals(1, goodInvites.get())
        assertEquals(0, badInvites.get())
    }

    @Test
    fun offlineMemberIsShownWithoutStoppingAvailableRoom() {
        val offline = Peer("192.0.2.10", 2324, false)
        offline.id = "bedroom"
        offline.name = "Bedroom"
        offline.status = Peer.Status.UNREACHABLE
        engine.peers[offline.addressKey()] = offline
        engine.announce(setOf("good", "bedroom"), "Downstairs")
        awaitConnected()
        assertTrue(engine.detail.contains("1 of 2 kiosks connected"))
        assertTrue(engine.detail.contains("Bedroom · Unreachable"))
    }

    @Test
    fun allRejectedEndsWithVisibleReasonButNoRoomNameInDiagnostics() {
        engine.announce(setOf("bad"), "Upstairs")
        awaitDetail("Announcement ended")
        assertEquals(CallState.IDLE, engine.state)
        assertTrue(engine.detail.contains("Hall · Kiosk is busy"))
        assertFalse(engine.diagnostics.report().contains("Hall"))
    }

    @Test
    fun failedAudioHandshakeDoesNotInterruptOtherRecipients() {
        val broken = IntercomServer(0, kiosk("listening", false), false, false)
        broken.start(15000, true)
        try {
            val peer = Peer("127.0.0.1", broken.listeningPort, false)
            peer.id = "broken"
            peer.name = "Office"
            peer.ready = true
            engine.peers[peer.addressKey()] = peer
            engine.announce(setOf("good", "broken"), "Downstairs")
            awaitConnected()
            awaitDetail("Office · Connection ended")
            assertEquals(CallState.BROADCASTING, engine.state)
            assertEquals(1, engine.announcementLinks.size)
            engine.talk(true)
            assertTrue(engine.sending)
        } finally {
            broken.stop()
        }
    }
}
