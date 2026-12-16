package me.meiser79.intercomsatellite

import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/** A call taken on a headset, car or watch, through Telecom; hardware audio is replaced. */
class TelecomAnswerTest {
    private lateinit var engine: Engine
    private lateinit var audio: AudioPipe
    private lateinit var kiosk: MockWebServer
    private val remote = Wire("shared")

    @Before
    fun setup() {
        kiosk = MockWebServer()
        kiosk.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setBody("{\"ok\":true}")
            }
        kiosk.start()
        val config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.speakerDefault()).thenReturn(true)
        audio = mock(AudioPipe::class.java)
        `when`(audio.microphoneAvailable).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, audio)
        engine.running = true
        assertEquals(
            "ringing",
            engine
                .incoming(
                    Wire.obj(
                        "call", "first",
                        "from", Wire.obj("id", "kiosk", "name", "Kitchen", "port", kiosk.port, "tls", false),
                    ),
                    remote.token("first", "kiosk"),
                    "127.0.0.1",
                )
                .optString("status"),
        )
    }

    @After
    fun cleanup() {
        engine.stop()
        engine.io.awaitTermination(5, TimeUnit.SECONDS)
        kiosk.shutdown()
    }

    @Test
    fun takenRemotelyTheMicrophoneOpensAndTheRouteStays() {
        engine.answerRemotely()
        assertEquals(CallState.CONNECTING, engine.state)
        verify(audio).start(true)
        engine.attach("first", mock(IntercomServer.Link::class.java))
        assertTrue(engine.handsFree)
        assertTrue(engine.sending)
        // The loudspeaker default is for calls taken on the phone, not in the car.
        assertFalse(engine.speaker)
    }

    @Test
    fun telecomMuteClosesAndOpensTheMicrophone() {
        engine.answerRemotely()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        engine.telecomMute(true)
        assertFalse(engine.sending)
        // Muted, not push-to-talk.
        assertTrue(engine.handsFree)
        engine.telecomMute(false)
        assertTrue(engine.sending)
        assertTrue(engine.handsFree)
    }

    @Test
    fun movedToAWatchTheLoudspeakerGoesOff() {
        engine.answerRemotely()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        engine.speaker = true
        clearInvocations(audio)
        engine.telecomRoute("Watch")
        assertFalse(engine.speaker)
        verify(audio).speaker(false)
    }

    @Test
    fun movedToAWatchPushToTalkTurnsHandsFree() {
        engine.answer()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        assertFalse(engine.handsFree)
        engine.telecomRoute("Watch")
        assertTrue(engine.handsFree)
        assertTrue(engine.sending)
    }

    @Test
    fun movedToAWatchAMuteThereStays() {
        engine.answer()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        engine.telecomMute(true)
        engine.telecomRoute("Watch")
        assertTrue(engine.handsFree)
        assertFalse(engine.sending)
    }

    @Test
    fun muteBeforeTheVoiceLinkIsKept() {
        engine.telecomMute(true)
        engine.answerRemotely()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        assertTrue(engine.handsFree)
        assertFalse(engine.sending)
    }

    @Test
    fun answeredInTheAppPushToTalkStays() {
        engine.answer()
        engine.attach("first", mock(IntercomServer.Link::class.java))
        assertFalse(engine.handsFree)
        assertFalse(engine.sending)
        assertFalse(engine.answeredRemotely)
    }

    @Test
    fun theEndForgetsTheRemoteAnswer() {
        engine.telecomMute(true)
        engine.answerRemotely()
        engine.finish("Call ended", true)
        assertFalse(engine.answeredRemotely)
        assertFalse(engine.telecomMuted)
    }
}
