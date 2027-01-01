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
        engine.localNetwork = { false }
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

    /** A kiosk only the relay names, reached through it. */
    private fun relayed(port: Int, id: String): Peer {
        engine.kiosks.relayList(listOf(Sighting(id, "Kitchen", Endpoint("127.0.0.1", port, false))))
        engine.reconcile()
        val p = engine.peers[id]!!
        assertTrue(p.viaRelay)
        p.ready = true
        p.status = Peer.Status.READY
        return p
    }

    private fun checkDirect(p: Peer) {
        engine.check(p, true, false, true)
    }

    @Test
    fun aRelayedKioskThatAnswersDirectlyBecomesDirect() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        checkDirect(p)
        assertFalse(p.viaRelay)
        assertEquals(Peer.Status.READY, p.status)
        assertTrue(p.ready)
        assertSame(p, engine.peers["kiosk"])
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
        engine.kiosks.relayList(
            listOf(
                Sighting("kiosk", "Kitchen", Endpoint("127.0.0.1", kiosk.listeningPort, false)),
                Sighting("other", "Hall", Endpoint("127.0.0.1", closedPort, false)),
            )
        )
        engine.reconcile()
        val p = engine.peers["kiosk"]!!
        val gone = engine.peers["other"]!!
        assertTrue(p.viaRelay && gone.viaRelay)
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
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.relay = r
        engine.state = CallState.IN_CALL
        checkDirect(p)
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
        engine.state = CallState.IN_CALL
        engine.networkChanged()
        verify(r, after(Engine.SETTLE_MS + 500).never()).reconnect()

        engine.finish("ended", false)
        verify(r, timeout(Engine.AFTER_CALL_MS + Engine.SETTLE_MS + 2_000)).reconnect()
    }

    @Test
    fun aRelayedKioskThatDoesNotAnswerStaysRelayed() {
        val p = relayed(closedPort, "kiosk")
        checkDirect(p)
        assertTrue(p.viaRelay)
        assertTrue("its path through the relay was not asked", p.ready)
    }

    @Test
    fun anotherDeviceAtTheAddressDoesNotTakeItsPlace() {
        val p = relayed(kiosk.listeningPort, "other")
        checkDirect(p)
        assertTrue(p.viaRelay)
    }

    /** Found by mDNS, it keeps what the list showed until its direct check settles. */
    @Test
    fun foundOnTheNetworkKeepsWhatTheListShowed() {
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.localNetwork = { true }
        val found = Peer("127.0.0.1", kiosk.listeningPort, false)
        found.id = "kiosk"
        engine.found("ks-kiosk", found)
        assertSame(p, engine.peers["kiosk"])
        assertEquals(1, engine.peers.size)
        assertTrue(p.ready)
        val deadline = System.currentTimeMillis() + 5_000
        while (p.viaRelay && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse(p.viaRelay)
        assertTrue(p.ready)
        assertEquals(Peer.Status.READY, p.status)
    }

    /**
     * Started at home, the relay paused before the gateway named any kiosk: leaving the Wi-Fi takes
     * the kiosks mDNS found out of the list, and with none left to turn unreachable the relay must
     * still come back.
     */
    @Test
    fun leavingTheWifiWithAnEmptyListResumesTheRelay() {
        engine.kiosks.found("ks-kiosk", Sighting("kiosk", "Kitchen", Endpoint("192.0.2.1", 2324, false)), 0)
        engine.reconcile()
        val p = engine.peers["kiosk"]!!
        p.ready = true
        p.status = Peer.Status.READY
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.PAUSED)
        engine.relay = r
        engine.lost("ks-kiosk")
        assertTrue(engine.peers.isEmpty())
        engine.tick(false)
        verify(r).setPaused(false)
    }

    /**
     * Back on the Wi-Fi at home, a kiosk already answers directly when the change of network
     * settles, such as at the end of a call: the relay pauses, without a new tunnel first.
     */
    @Test
    fun backHomeTheRelayPausesWithoutANewTunnel() {
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.CONNECTED)
        val p = relayed(kiosk.listeningPort, "kiosk")
        engine.relay = r
        engine.state = CallState.IN_CALL
        checkDirect(p)
        assertFalse(p.viaRelay)
        engine.localNetwork = { true }
        engine.networkChanged()
        engine.state = CallState.IDLE
        verify(r, timeout(Engine.SETTLE_MS + 2_000)).setPaused(true)
        verify(r, never()).reconnect()
    }

    private fun ready(host: String, home: String?): Peer =
        Peer(host, 2324, false).apply {
            this.ready = true
            relayed = home?.let { Endpoint(it, 2324, false, relay = true) }
        }

    @Test
    fun aKioskAtItsHomeAddressMeansHome() {
        assertTrue(Engine.atHome(listOf(ready("10.0.0.5", "10.0.0.5"))))
    }

    @Test
    fun aKioskThatCameAlongToAnotherNetworkDoesNotMeanHome() {
        // Both on a friend's Wi-Fi: the gateway names the kiosk's address at home.
        assertFalse(Engine.atHome(listOf(ready("192.168.1.20", "10.0.0.5"))))
        // Nor does one the gateway does not know.
        assertFalse(Engine.atHome(listOf(ready("192.168.1.21", null), ready("10.0.0.6", "10.0.0.6").apply { this.ready = false })))
    }

    @Test
    fun beforeTheGatewayNamesItsKiosksNoneMeansHome() {
        // Started on a friend's Wi-Fi with a kiosk that came along: the relay connects first.
        assertFalse(Engine.atHome(listOf(ready("192.168.1.20", null))))
    }
}
