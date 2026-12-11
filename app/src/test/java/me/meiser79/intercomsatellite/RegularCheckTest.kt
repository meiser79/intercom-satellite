package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.*;

/**
 * The check every 20 seconds spares the battery away from home: kiosks behind the relay only
 * while the app is on screen, kiosks on the home network not at all on mobile data alone.
 */
public class RegularCheckTest {
    Engine engine;

    @Before
    public void setup() {
        Config config = mock(Config.class);
        when(config.key()).thenReturn("shared");
        when(config.id()).thenReturn("phone");
        engine = new Engine(null, new TestMessages(), config, () -> {}, mock(AudioPipe.class));
        engine.running = true;
    }

    @After
    public void tearDown() {
        engine.running = false;
        engine.io.shutdownNow();
        engine.timer.shutdownNow();
    }

    private Peer peer(String host, boolean viaRelay, boolean ready) {
        Peer p = new Peer(host, 1, false);
        p.viaRelay = viaRelay;
        p.ready = ready;
        p.status = ready ? Peer.Status.READY : Peer.Status.CHECKING;
        engine.peers.put(p.addressKey(), p);
        return p;
    }

    /** Whether a check of the peer started within a moment; each check stamps it first. */
    private static boolean checked(Peer p) throws InterruptedException {
        for (int i = 0; i < 20 && p.checked == 0; i++) Thread.sleep(25);
        return p.checked != 0;
    }

    @Test
    public void kiosksBehindTheRelayAreCheckedOnlyOnScreen() throws Exception {
        Peer relayed = peer("10.0.0.5", true, true);
        engine.tick(true);
        assertFalse(checked(relayed));
        assertTrue(relayed.ready);

        engine.setVisible(true);
        assertTrue("coming on screen checks them at once", checked(relayed));
        relayed.checked = 0;
        engine.tick(true);
        assertTrue(checked(relayed));

        engine.setVisible(false);
        relayed.checked = 0;
        engine.tick(true);
        assertFalse(checked(relayed));
    }

    @Test
    public void onMobileDataTheHomeKiosksAreNotTried() throws Exception {
        Peer home = peer("10.0.0.6", false, true);
        engine.tick(false);
        assertFalse(checked(home));
        assertFalse(home.ready);
        assertEquals(Peer.Status.UNREACHABLE, home.status);

        engine.tick(true);
        assertTrue("on a local network they are tried again", checked(home));
    }
}
