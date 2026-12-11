package me.meiser79.intercomsatellite

import java.net.ServerSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.after
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/**
 * Back home from the relay: a kiosk reached through the tunnel that answers directly, or that mDNS
 * finds, becomes direct without flashing "checking" in the list.
 */
class RelayHomeTest {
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

    private fun relayed(port: Int, id: String): Peer {
        val p = Peer("127.0.0.1", port, false)
        p.id = id
        p.name = "Kitchen"
        p.viaRelay = true
        p.ready = true
        p.status = Peer.Status.READY
        p.seen = System.currentTimeMillis()
        engine.peers[p.addressKey()] = p
        return p
    }

    @Test
    fun aRelayedKioskThatAnswersDirectlyBecomesDirect() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.checkDirect(p)
        assertFalse(p.viaRelay)
        assertEquals(Peer.Status.READY, p.status)
        assertTrue(p.ready)
        assertSame(p, engine.peers[p.addressKey()])
    }

    /** Home without a change of network: the regular check finds the kiosk directly. */
    @Test
    fun theRegularCheckOnALocalNetworkAsksRelayedKiosksDirectly() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.tick(false)
        Thread.sleep(300)
        assertTrue("not asked without a local network", p.viaRelay)
        engine.tick(true)
        val deadline = System.currentTimeMillis() + 5_000
        while (p.viaRelay && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse(p.viaRelay)
        assertTrue(p.ready)
    }

    /** The keepalive alarm asks the kiosks from the relay directly before its keepalive. */
    @Test
    fun theKeepaliveAlarmAsksRelayedKiosksDirectly() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        val gone = relayed(closedPort, "other")
        engine.checkRelayedDirect(false)
        assertTrue("not asked without a local network", p.viaRelay)
        engine.checkRelayedDirect(true)
        assertFalse(p.viaRelay)
        assertTrue(gone.viaRelay)
    }

    /** Home during a call: the relay pauses only after it, the call keeps the tunnel. */
    @Test
    fun theRelayPausesAfterTheCallNotDuringIt() {
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.CONNECTED)
        engine.relay = r
        engine.state = "in_call"
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.checkDirect(p)
        assertFalse(p.viaRelay)
        verify(r, never()).setPaused(true)

        engine.finish("ended", false)
        verify(r, after(Engine.AFTER_CALL_MS / 2).never()).setPaused(true)
        verify(r, timeout(Engine.AFTER_CALL_MS * 2)).setPaused(true)
    }

    /** A change of network during a call leaves the tunnel alone until the call is over. */
    @Test
    fun aChangeOfNetworkDuringACallWaitsForItsEnd() {
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.CONNECTED)
        engine.relay = r
        engine.state = "in_call"
        engine.networkChanged()
        verify(r, after(Engine.SETTLE_MS + 500).never()).reconnect()

        engine.finish("ended", false)
        verify(r, timeout(Engine.AFTER_CALL_MS + Engine.SETTLE_MS + 2_000)).reconnect()
    }

    @Test
    fun aRelayedKioskThatDoesNotAnswerStaysRelayed() {
        val p = relayed(closedPort, "kiosk")
        engine.checkDirect(p)
        assertTrue(p.viaRelay)
        assertTrue(p.ready)
    }

    @Test
    fun anotherDeviceAtTheAddressDoesNotTakeItsPlace() {
        val p = relayed(kiosk.listeningPort, "other")
        engine.checkDirect(p)
        assertTrue(p.viaRelay)
    }

    @Test
    fun foundOnTheNetworkKeepsWhatTheListShowed() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        p.video = true
        val found = Peer("127.0.0.1", kiosk.listeningPort, false)
        found.id = "kiosk"
        engine.found(found)
        val now = engine.peers[p.addressKey()]!!
        assertFalse(now.viaRelay)
        assertTrue(now.ready)
        assertEquals(Peer.Status.READY, now.status)
        assertTrue(now.video)
    }
}
