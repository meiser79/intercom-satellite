package me.meiser79.intercomsatellite

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * In quiet hours that let some kiosks through, each kiosk sees the phone as its call would be
 * answered: the excepted ones ready, the others in do not disturb.
 */
class QuietIdentityTest {
    private lateinit var engine: Engine
    private lateinit var config: Config

    @Before
    fun setup() {
        config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.name()).thenReturn("Phone")
        // Quiet hours with the kitchen excepted.
        `when`(config.advertisedDnd()).thenReturn(false)
        `when`(config.blocks("kitchen")).thenReturn(false)
        `when`(config.blocks("hall")).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, mock(AudioPipe::class.java))
        peer("10.0.0.5", "kitchen")
        peer("10.0.0.6", "hall")
    }

    @After
    fun tearDown() {
        engine.io.shutdownNow()
        engine.checks.shutdownNow()
        engine.timer.shutdownNow()
    }

    private fun peer(host: String, id: String) {
        val p = Peer(host, 2324, false)
        p.id = id
        engine.peers[p.addressKey()] = p
    }

    @Test
    fun eachKioskSeesItsOwnAnswer() {
        assertFalse(engine.identity("10.0.0.5", 40000).getBoolean("dnd"))
        assertTrue(engine.identity("10.0.0.6", 40001).getBoolean("dnd"))
    }

    @Test
    fun anUnknownAskerSeesTheGeneralAnswer() {
        assertEquals("", engine.kioskAt("10.0.0.9", 40000))
        assertFalse(engine.identity("10.0.0.9", 40000).getBoolean("dnd"))
        `when`(config.advertisedDnd()).thenReturn(true)
        assertTrue(engine.identity("10.0.0.9", 40000).getBoolean("dnd"))
    }

    /** Through the relay every asker is 127.0.0.1; without a tunnel nobody is known there. */
    @Test
    fun withoutTheRelayLoopbackIsUnknown() {
        assertEquals("", engine.kioskAt("127.0.0.1", 40000))
    }
}
