package me.meiser79.intercomsatellite

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AnnouncementReceptionTest {
    private lateinit var config: Config
    private lateinit var audio: AudioPipe
    private lateinit var engine: Engine
    private val caller = Wire("shared")

    @Before
    fun setup() {
        config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        audio = mock(AudioPipe::class.java)
        engine = Engine(null, TestMessages(), config, {}, audio)
        engine.running = true
    }

    @After
    fun cleanup() {
        engine.stop()
    }

    private fun invite(id: String, kind: String): JSONObject =
        engine.incoming(
            Wire.obj("call", id, "kind", kind, "from", Wire.obj("id", "kitchen", "name", "Kitchen", "port", 2324)),
            caller.token(id, "kitchen"),
            "127.0.0.1",
        )

    @Test
    fun disabledAnnouncementsRefuseAudioButOrdinaryCallsStillRing() {
        `when`(config.acceptAnnouncements()).thenReturn(false)
        assertEquals("dnd", invite("broadcast-1", "broadcast").optString("status"))
        assertEquals(CallState.IDLE, engine.state)
        verify(audio, never()).start(anyBoolean())
        assertEquals("ringing", invite("call-1", "call").optString("status"))
        assertFalse(engine.broadcast)
    }

    @Test
    fun enabledAnnouncementIsReceiveOnly() {
        `when`(config.acceptAnnouncements()).thenReturn(true)
        assertEquals("listening", invite("broadcast-1", "broadcast").optString("status"))
        verify(audio).start(false)
        assertFalse(engine.sending)
    }

    @Test
    fun enabledAnnouncementsStillRespectDndAndQuietHourPolicy() {
        `when`(config.acceptAnnouncements()).thenReturn(true)
        `when`(config.blocks("kitchen")).thenReturn(true)
        assertEquals("dnd", invite("broadcast-1", "broadcast").optString("status"))
        verify(audio, never()).start(anyBoolean())
        assertEquals(CallState.IDLE, engine.state)
    }
}
