package me.meiser79.intercomsatellite

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/**
 * Exercise the production call controller and both real HTTP/WebSocket listeners. Only Android's
 * hardware audio is replaced, so answer-to-audio transitions are tested.
 */
class EngineCallTest {
    private lateinit var engine: Engine
    private lateinit var audio: AudioPipe
    private lateinit var config: Config
    private lateinit var phone: IntercomServer
    private lateinit var kiosk: IntercomServer
    private val client = OkHttpClient()
    private val kioskWire = Wire("shared")
    private val invited = CountDownLatch(1)
    private val socketOpened = CountDownLatch(1)
    private lateinit var target: Peer

    @Before
    fun setup() {
        config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.name()).thenReturn("Phone")
        audio = mock(AudioPipe::class.java)
        `when`(audio.microphoneAvailable).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, audio)
        engine.running = true
        phone = IntercomServer(0, engine, false, false)
        phone.start(15000, true)
        kiosk =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject = Wire.obj("id", "kiosk")

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
                        if (kioskWire.verify(token, body.optString("call")) == null) return Wire.obj("code", 403)
                        invited.countDown()
                        return Wire.obj("status", "ringing")
                    }

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject =
                        Wire.obj("ok", kioskWire.verify(token, id) != null)

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean =
                        kioskWire.verify(token, id) != null

                    override fun attach(id: String, link: IntercomServer.Link) {
                        socketOpened.countDown()
                        link.text("{\"type\":\"talk\",\"on\":false}")
                    }

                    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {}

                    override fun disconnected(id: String, link: IntercomServer.Link) {}
                },
                false,
                false,
            )
        kiosk.start(15000, true)
        target = Peer("127.0.0.1", kiosk.listeningPort, false)
        target.id = "kiosk"
        target.name = "Kiosk"
        target.ready = true
    }

    @After
    fun cleanup() {
        engine.stop()
        phone.stop()
        kiosk.stop()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    private fun answerFromKiosk() {
        engine.call(target)
        assertTrue(invited.await(10, TimeUnit.SECONDS))
        val id = engine.callId
        client
            .newCall(
                Request.Builder()
                    .url("http://127.0.0.1:" + phone.listeningPort + "/api/intercom/call/" + id)
                    .header("Authorization", "Bearer " + kioskWire.token(id, "kiosk"))
                    .post("{\"action\":\"answer\"}".toRequestBody("application/json".toMediaType()))
                    .build()
            )
            .execute()
            .use { r ->
                assertEquals(200, r.code)
                assertTrue(JSONObject(r.body!!.string()).getBoolean("ok"))
            }
        assertTrue(socketOpened.await(10, TimeUnit.SECONDS))
    }

    private fun awaitState(state: CallState) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (state != engine.state && System.nanoTime() < until) Thread.sleep(20)
        assertEquals(engine.diagnostics.report(), state, engine.state)
    }

    /**
     * A call through the relay while its tunnel comes up again waits for it, asks for it at once,
     * and goes out as the relay says it is up.
     */
    @Test
    fun aCallThroughTheRelayWaitsForTheTunnel() {
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.FAILED)
        engine.relay = r
        target.viaRelay = true
        engine.call(target)
        assertFalse(invited.await(500, TimeUnit.MILLISECONDS))
        verify(r).retrySoon()
        assertEquals(CallState.CALLING, engine.state)
        `when`(r.state()).thenReturn(RelayClient.State.CONNECTED)
        // The test's kiosk listens here, with no tunnel in between.
        target.viaRelay = false
        engine.sendWaitingCall()
        assertTrue(invited.await(5, TimeUnit.SECONDS))
    }

    /**
     * A kiosk the list has at an address that no longer answers, as after leaving home, is called
     * through the relay instead: the call waits for the tunnel, which comes back from its pause.
     */
    @Test
    fun aCallWhoseKioskIsGoneTakesTheRelay() {
        val gone = java.net.ServerSocket(0).use { it.localPort }
        target.port = gone
        target.adminPort = gone
        target.direct = Endpoint("127.0.0.1", gone, false)
        target.relayed = Endpoint("127.0.0.1", gone, false, true)
        val r = mock(RelayClient::class.java)
        `when`(r.state()).thenReturn(RelayClient.State.PAUSED)
        engine.relay = r
        engine.call(target)
        verify(r, timeout(5000)).retrySoon()
        // Also the check of the kiosk on its new path may ask for it.
        verify(r, atLeastOnce()).setPaused(false)
        assertTrue(target.viaRelay)
        assertEquals(CallState.CALLING, engine.state)
        `when`(r.state()).thenReturn(RelayClient.State.CONNECTED)
        // The test's kiosk listens here, with no tunnel in between.
        target.port = kiosk.listeningPort
        target.viaRelay = false
        engine.sendWaitingCall()
        assertTrue(invited.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun ringbackWaitsForTheKioskToRing() {
        engine.call(target)
        assertFalse(engine.kioskRings)
        assertTrue(invited.await(10, TimeUnit.SECONDS))
        val until = System.currentTimeMillis() + 10000
        while (!engine.kioskRings && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(engine.kioskRings)
        assertEquals(CallState.CALLING, engine.state)
    }

    @Test
    fun theSpeakerChosenWhileDialingStaysWhenTheKioskAnswers() {
        `when`(config.speakerDefault()).thenReturn(true)
        engine.call(target)
        assertTrue(engine.speaker)
        engine.speaker = false
        engine.audio.speaker(false)
        assertTrue(invited.await(10, TimeUnit.SECONDS))
        val id = engine.callId
        client
            .newCall(
                Request.Builder()
                    .url("http://127.0.0.1:" + phone.listeningPort + "/api/intercom/call/" + id)
                    .header("Authorization", "Bearer " + kioskWire.token(id, "kiosk"))
                    .post("{\"action\":\"answer\"}".toRequestBody("application/json".toMediaType()))
                    .build()
            )
            .execute()
            .close()
        awaitState(CallState.IN_CALL)
        assertFalse(engine.speaker)
    }

    @Test
    fun outgoingCallStaysConnectedAfterKioskAccepts() {
        answerFromKiosk()
        awaitState(CallState.IN_CALL)
        assertNotNull(engine.link)
        verify(audio).start(true)
        engine.talk(true)
        assertTrue(engine.sending)
        verify(audio).sending(true)
        engine.finish("Call ended", true)
        assertEquals(CallState.IDLE, engine.state)
    }

    @Test
    fun unavailableMicrophoneKeepsListeningConnectionOpen() {
        `when`(audio.microphoneAvailable).thenReturn(false)
        `when`(audio.microphoneProblem).thenReturn("AudioRecord unavailable")
        answerFromKiosk()
        awaitState(CallState.IN_CALL)
        assertNotNull(engine.link)
        engine.talk(true)
        assertFalse(engine.sending)
        verify(audio).sending(false)
        assertTrue(engine.diagnostics.report().contains("Call connected"))
    }

    @Test
    fun fatalAudioFailureKeepsStageAndExceptionForDiagnosis() {
        `when`(audio.startupStep).thenReturn("playback")
        doThrow(IllegalStateException("secret-token-do-not-log")).`when`(audio).start(true)
        answerFromKiosk()
        awaitState(CallState.IDLE)
        val report = engine.diagnostics.report()
        assertTrue(report.contains("playback"))
        assertTrue(report.contains("IllegalStateException"))
        assertFalse(report.contains("secret-token-do-not-log"))
        assertTrue(engine.detail.contains("playback"))
    }
}
