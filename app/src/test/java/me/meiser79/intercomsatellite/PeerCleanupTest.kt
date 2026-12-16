package me.meiser79.intercomsatellite

import java.net.ServerSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * A check never takes a kiosk out of the list: an address mDNS found that stays silent leaves only
 * that source, and the kiosk leaves the list when no other source names it.
 */
class PeerCleanupTest {
    private lateinit var engine: Engine
    private lateinit var kiosk: IntercomServer
    private var closedPort = 0

    @Before
    fun setup() {
        val config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        engine = Engine(null, TestMessages(), config, {}, mock(AudioPipe::class.java))
        engine.running = true
        engine.localNetwork = { true }
        kiosk =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject =
                        Wire.obj("id", "kiosk", "name", "Kitchen", "enabled", true, "key", Wire.fingerprint("shared"))

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject =
                        Wire.obj("status", "off")

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject =
                        Wire.obj("ok", false)

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean = false

                    override fun attach(id: String, link: IntercomServer.Link) {}

                    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {}

                    override fun disconnected(id: String, link: IntercomServer.Link) {}
                },
                false,
                false,
            )
        kiosk.start(15000, true)
        ServerSocket(0).use { closedPort = it.localPort }
    }

    @After
    fun tearDown() {
        engine.running = false
        kiosk.stop()
        engine.io.shutdownNow()
        engine.checks.shutdownNow()
        engine.timer.shutdownNow()
    }

    private fun peer(port: Int, id: String): Peer {
        val p = Peer("127.0.0.1", port, false)
        p.id = id
        engine.peers[p.addressKey()] = p
        return p
    }

    /** Found by mDNS long ago, as if Android still listed it; the time it was seen is 0. */
    private fun found(port: Int, id: String): Peer {
        engine.kiosks.found("ks-$id", Sighting(id, id, Endpoint("127.0.0.1", port, false)), 0)
        engine.reconcile()
        return engine.peers[id]!!
    }

    @Test
    fun aFoundKioskThatStopsAnsweringLeavesTheList() {
        val gone = found(closedPort, "kiosk")
        engine.check(gone, true, false, true)
        assertFalse(engine.peers.containsKey("kiosk"))
    }

    @Test
    fun aFoundKioskTheRelayNamesStaysWhenItStopsAnswering() {
        engine.kiosks.relayList(listOf(Sighting("kiosk", "Kitchen", Endpoint("127.0.0.1", closedPort, false))))
        val p = found(closedPort, "kiosk")
        engine.check(p, true, false, true)
        assertSame(p, engine.peers["kiosk"])
        assertEquals(Peer.Status.UNREACHABLE, p.status)
    }

    @Test
    fun anotherDeviceAtTheAddressIsNotTheKiosk() {
        val p = found(kiosk.listeningPort, "door")
        engine.check(p, true, false, true)
        assertEquals("door", p.id)
        assertFalse(p.ready)
        assertEquals(Peer.Status.UNREACHABLE, p.status)
    }

    @Test
    fun aFoundKioskThatAnswersIsReady() {
        val p = found(kiosk.listeningPort, "kiosk")
        engine.check(p, true, false, true)
        assertTrue(p.ready)
        assertEquals("Kitchen", p.name)
    }

    /**
     * A kiosk asked twice within a second answers 429: it stays as it was, not unreachable, and is
     * asked again a moment later.
     */
    @Test
    fun aKioskAskedTooOftenIsAskedAgain() {
        val p = peer(kiosk.listeningPort, "")
        engine.probe(p)
        assertTrue(p.ready)
        p.checked = 0
        engine.probe(p) // within the kiosk's second
        assertTrue("a 429 took the kiosk offline", p.ready)
        assertEquals(Peer.Status.READY, p.status)
        val asked = p.checked
        val deadline = System.currentTimeMillis() + Engine.BUSY_RETRY_MS + 3000
        while (p.checked == asked && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertNotEquals("not asked again", asked, p.checked)
        while (System.currentTimeMillis() < deadline) {
            synchronized(p) { if (p.status == Peer.Status.READY && p.ready) return }
            Thread.sleep(50)
        }
        fail("status after asking again: " + p.status)
    }
}
