package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.*;

/**
 * In quiet hours that let some kiosks through, each kiosk sees the phone as its call would be
 * answered: the excepted ones ready, the others in do not disturb.
 */
public class QuietIdentityTest {
    Engine engine;
    Config config;

    @Before
    public void setup() {
        config = mock(Config.class);
        when(config.key()).thenReturn("shared");
        when(config.id()).thenReturn("phone");
        when(config.name()).thenReturn("Phone");
        // Quiet hours with the kitchen excepted.
        when(config.advertisedDnd()).thenReturn(false);
        when(config.blocks("kitchen")).thenReturn(false);
        when(config.blocks("hall")).thenReturn(true);
        engine = new Engine(null, new TestMessages(), config, () -> {}, mock(AudioPipe.class));
        peer("10.0.0.5", "kitchen");
        peer("10.0.0.6", "hall");
    }

    @After
    public void tearDown() {
        engine.io.shutdownNow();
        engine.timer.shutdownNow();
    }

    private void peer(String host, String id) {
        Peer p = new Peer(host, 2324, false);
        p.id = id;
        engine.peers.put(p.addressKey(), p);
    }

    @Test
    public void eachKioskSeesItsOwnAnswer() throws Exception {
        assertFalse(engine.identity("10.0.0.5", 40000).getBoolean("dnd"));
        assertTrue(engine.identity("10.0.0.6", 40001).getBoolean("dnd"));
    }

    @Test
    public void anUnknownAskerSeesTheGeneralAnswer() throws Exception {
        assertEquals("", engine.kioskAt("10.0.0.9", 40000));
        assertFalse(engine.identity("10.0.0.9", 40000).getBoolean("dnd"));
        when(config.advertisedDnd()).thenReturn(true);
        assertTrue(engine.identity("10.0.0.9", 40000).getBoolean("dnd"));
    }

    /** Through the relay every asker is 127.0.0.1; without a tunnel nobody is known there. */
    @Test
    public void withoutTheRelayLoopbackIsUnknown() {
        assertEquals("", engine.kioskAt("127.0.0.1", 40000));
    }
}
