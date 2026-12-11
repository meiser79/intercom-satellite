package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.json.JSONObject;
import org.junit.*;

import java.net.ServerSocket;

/** Found devices that moved or went away leave the list; devices added by hand stay. */
public class PeerCleanupTest {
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

    private Peer peer(int port, String id, boolean manual, long seen) {
        Peer p = new Peer("127.0.0.1", port, false);
        p.id = id;
        p.manual = manual;
        p.seen = seen;
        engine.peers.put(p.addressKey(), p);
        return p;
    }

    @Test
    public void aDeviceAtANewAddressReplacesItsOldEntry() {
        long now = System.currentTimeMillis();
        Peer old = peer(closedPort, "kiosk", false, now);
        Peer added = peer(closedPort + 1, "kiosk", true, 0);
        Peer current = peer(kiosk.getListeningPort(), "", false, now);
        engine.probe(current);
        assertTrue(current.ready);
        assertFalse(engine.peers.containsKey(old.addressKey()));
        assertTrue(engine.peers.containsKey(added.addressKey()));
    }

    @Test
    public void aFoundDeviceThatStopsAnsweringIsDropped() {
        long now = System.currentTimeMillis();
        Peer gone = peer(closedPort, "kiosk", false, now - Engine.STALE_MS - 1000);
        Peer recent = peer(closedPort + 1, "door", false, now);
        Peer added = peer(closedPort + 2, "garden", true, 0);
        engine.probe(gone);
        engine.probe(recent);
        engine.probe(added);
        assertFalse(engine.peers.containsKey(gone.addressKey()));
        assertEquals(Peer.Status.UNREACHABLE, recent.status);
        assertTrue(engine.peers.containsKey(recent.addressKey()));
        assertTrue(engine.peers.containsKey(added.addressKey()));
    }

    /**
     * A kiosk asked twice within a second answers 429: it stays as it was, not unreachable, and
     * is asked again a moment later.
     */
    @Test
    public void aKioskAskedTooOftenIsAskedAgain() throws Exception {
        Peer p = peer(kiosk.getListeningPort(), "", false, System.currentTimeMillis());
        engine.probe(p);
        assertTrue(p.ready);
        p.checked = 0;
        engine.probe(p); // within the kiosk's second
        assertTrue("a 429 took the kiosk offline", p.ready);
        assertEquals(Peer.Status.READY, p.status);
        long asked = p.checked;
        long deadline = System.currentTimeMillis() + Engine.BUSY_RETRY_MS + 3000;
        while (p.checked == asked && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertNotEquals("not asked again", asked, p.checked);
        while (System.currentTimeMillis() < deadline) {
            synchronized (p) {
                if (p.status == Peer.Status.READY && p.ready) return;
            }
            Thread.sleep(50);
        }
        fail("status after asking again: " + p.status);
    }
}
