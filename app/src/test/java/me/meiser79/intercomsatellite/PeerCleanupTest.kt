package me.meiser79.intercomsatellite

import java.net.ServerSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** Found devices that moved or went away leave the list; devices added by hand stay. */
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
        engine.timer.shutdownNow()
    }

    private fun peer(port: Int, id: String, manual: Boolean, seen: Long): Peer {
        val p = Peer("127.0.0.1", port, false)
        p.id = id
        p.manual = manual
        p.seen = seen
        engine.peers[p.addressKey()] = p
        return p
    }

    @Test
    fun aDeviceAtANewAddressReplacesItsOldEntry() {
        val now = System.currentTimeMillis()
        val old = peer(closedPort, "kiosk", false, now)
        val added = peer(closedPort + 1, "kiosk", true, 0)
        val current = peer(kiosk.listeningPort, "", false, now)
        engine.probe(current)
        assertTrue(current.ready)
        assertFalse(engine.peers.containsKey(old.addressKey()))
        assertTrue(engine.peers.containsKey(added.addressKey()))
    }

    @Test
    fun aFoundDeviceThatStopsAnsweringIsDropped() {
        val now = System.currentTimeMillis()
        val gone = peer(closedPort, "kiosk", false, now - Engine.STALE_MS - 1000)
        val recent = peer(closedPort + 1, "door", false, now)
        val added = peer(closedPort + 2, "garden", true, 0)
        engine.probe(gone)
        engine.probe(recent)
        engine.probe(added)
        assertFalse(engine.peers.containsKey(gone.addressKey()))
        assertEquals(Peer.Status.UNREACHABLE, recent.status)
        assertTrue(engine.peers.containsKey(recent.addressKey()))
        assertTrue(engine.peers.containsKey(added.addressKey()))
    }

    /**
     * A kiosk asked twice within a second answers 429: it stays as it was, not unreachable, and is
     * asked again a moment later.
     */
    @Test
    fun aKioskAskedTooOftenIsAskedAgain() {
        val p = peer(kiosk.listeningPort, "", false, System.currentTimeMillis())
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
