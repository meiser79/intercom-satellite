package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.json.JSONObject;
import org.junit.*;

import java.net.ServerSocket;

/**
 * Back home from the relay: a kiosk reached through the tunnel that answers directly, or that
 * mDNS finds, becomes direct without flashing "checking" in the list.
 */
public class RelayHomeTest {
    Engine engine;
    IntercomServer kiosk;
    int closedPort;

    @Before
    public void setup() throws Exception {
        Config config = mock(Config.class);
        when(config.key()).thenReturn("shared");
        when(config.id()).thenReturn("phone");
        engine = new Engine(null, new TestMessages(), config, () -> {}, mock(AudioPipe.class));
        engine.running = true;
        kiosk =
                new IntercomServer(
                        0,
                        new IntercomServer.Listener() {
                            public JSONObject identity(String host, int port) {
                                return Wire.obj(
                                        "id", "kiosk", "name", "Kitchen", "enabled", true,
                                        "key", Wire.fingerprint("shared"));
                            }

                            public JSONObject incoming(JSONObject b, String t, String h) {
                                return Wire.obj("status", "off");
                            }

                            public JSONObject signal(String id, JSONObject b, String t, String h) {
                                return Wire.obj("ok", false);
                            }

                            public boolean allowAudio(String id, String t, String h) {
                                return false;
                            }

                            public void attach(String id, IntercomServer.Link l) {}

                            public void message(
                                    String id, IntercomServer.Link l, String t, byte[] b) {}

                            public void disconnected(String id, IntercomServer.Link l) {}
                        },
                        false,
                        false);
        kiosk.start(15000, true);
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
    }

    @After
    public void tearDown() {
        engine.running = false;
        kiosk.stop();
        engine.io.shutdownNow();
        engine.timer.shutdownNow();
    }

    private Peer relayed(int port, String id) {
        Peer p = new Peer("127.0.0.1", port, false);
        p.id = id;
        p.name = "Kitchen";
        p.viaRelay = true;
        p.ready = true;
        p.status = Peer.Status.READY;
        p.seen = System.currentTimeMillis();
        engine.peers.put(p.addressKey(), p);
        return p;
    }

    @Test
    public void aRelayedKioskThatAnswersDirectlyBecomesDirect() {
        Peer p = relayed(kiosk.getListeningPort(), "kiosk");
        engine.checkDirect(p);
        assertFalse(p.viaRelay);
        assertEquals(Peer.Status.READY, p.status);
        assertTrue(p.ready);
        assertSame(p, engine.peers.get(p.addressKey()));
    }

    /** Home without a change of network: the regular check finds the kiosk directly. */
    @Test
    public void theRegularCheckOnALocalNetworkAsksRelayedKiosksDirectly() throws Exception {
        Peer p = relayed(kiosk.getListeningPort(), "kiosk");
        engine.tick(false);
        Thread.sleep(300);
        assertTrue("not asked without a local network", p.viaRelay);
        engine.tick(true);
        long deadline = System.currentTimeMillis() + 5_000;
        while (p.viaRelay && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse(p.viaRelay);
        assertTrue(p.ready);
    }

    /** The keepalive alarm asks the kiosks from the relay directly before its keepalive. */
    @Test
    public void theKeepaliveAlarmAsksRelayedKiosksDirectly() {
        Peer p = relayed(kiosk.getListeningPort(), "kiosk");
        Peer gone = relayed(closedPort, "other");
        engine.checkRelayedDirect(false);
        assertTrue("not asked without a local network", p.viaRelay);
        engine.checkRelayedDirect(true);
        assertFalse(p.viaRelay);
        assertTrue(gone.viaRelay);
    }

    /** Home during a call: the relay pauses only after it, the call keeps the tunnel. */
    @Test
    public void theRelayPausesAfterTheCallNotDuringIt() throws Exception {
        RelayClient r = mock(RelayClient.class);
        when(r.state()).thenReturn(RelayClient.State.CONNECTED);
        engine.relay = r;
        engine.state = "in_call";
        Peer p = relayed(kiosk.getListeningPort(), "kiosk");
        engine.checkDirect(p);
        assertFalse(p.viaRelay);
        verify(r, never()).setPaused(true);

        engine.finish("ended", false);
        verify(r, after(Engine.AFTER_CALL_MS / 2).never()).setPaused(true);
        verify(r, timeout(Engine.AFTER_CALL_MS * 2)).setPaused(true);
    }

    /** A change of network during a call leaves the tunnel alone until the call is over. */
    @Test
    public void aChangeOfNetworkDuringACallWaitsForItsEnd() throws Exception {
        RelayClient r = mock(RelayClient.class);
        when(r.state()).thenReturn(RelayClient.State.CONNECTED);
        engine.relay = r;
        engine.state = "in_call";
        engine.networkChanged();
        verify(r, after(Engine.SETTLE_MS + 500).never()).reconnect();

        engine.finish("ended", false);
        verify(r, timeout(Engine.AFTER_CALL_MS + Engine.SETTLE_MS + 2_000)).reconnect();
    }

    @Test
    public void aRelayedKioskThatDoesNotAnswerStaysRelayed() {
        Peer p = relayed(closedPort, "kiosk");
        engine.checkDirect(p);
        assertTrue(p.viaRelay);
        assertTrue(p.ready);
    }

    @Test
    public void anotherDeviceAtTheAddressDoesNotTakeItsPlace() {
        Peer p = relayed(kiosk.getListeningPort(), "other");
        engine.checkDirect(p);
        assertTrue(p.viaRelay);
    }

    @Test
    public void foundOnTheNetworkKeepsWhatTheListShowed() {
        Peer p = relayed(kiosk.getListeningPort(), "kiosk");
        p.video = true;
        Peer found = new Peer("127.0.0.1", kiosk.getListeningPort(), false);
        found.id = "kiosk";
        engine.found(found);
        Peer now = engine.peers.get(p.addressKey());
        assertFalse(now.viaRelay);
        assertTrue(now.ready);
        assertEquals(Peer.Status.READY, now.status);
        assertTrue(now.video);
    }
}
