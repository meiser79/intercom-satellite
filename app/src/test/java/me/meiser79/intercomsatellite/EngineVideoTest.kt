package me.meiser79.intercomsatellite

import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/** Video signalling between this phone and a kiosk, with the camera and decoder replaced. */
class EngineVideoTest {
    private lateinit var config: Config
    private lateinit var audio: AudioPipe
    private lateinit var video: VideoPipe
    private lateinit var engine: Engine
    private val kioskWire = Wire("shared")
    private val socket = VideoLinkTest.FakeLink()

    @Before
    fun setup() {
        config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.name()).thenReturn("Phone")
        `when`(config.video()).thenReturn(true)
        `when`(config.videoQuality()).thenReturn("medium")
        audio = mock(AudioPipe::class.java)
        video = mock(VideoPipe::class.java)
        `when`(video.hasCamera()).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, audio, video)
        engine.running = true
    }

    @After
    fun cleanup() {
        engine.stop()
    }

    private fun invite(id: String, offer: JSONObject?): JSONObject {
        val body = Wire.obj("call", id, "kind", "call", "from", Wire.obj("id", "kitchen", "name", "Kitchen", "port", 2324))
        if (offer != null) body.put("video", offer)
        return engine.incoming(body, kioskWire.token(id, "kitchen"), "127.0.0.1")
    }

    /** The loudspeaker switched off while it rang stays off when the picture opens full screen. */
    @Test
    fun theLoudspeakerChosenByHandOutlastsThePicture() {
        invite("call-1", Wire.obj("camera", true))
        engine.speakerForPicture()
        assertTrue(engine.speaker)
        engine.chooseSpeaker(false)
        engine.speakerForPicture()
        assertFalse(engine.speaker)
        // The next call starts afresh.
        engine.finish("ended", false)
        invite("call-2", Wire.obj("camera", true))
        engine.speakerForPicture()
        assertTrue(engine.speaker)
    }

    @Test
    fun identityAdvertisesVideoCalls() {
        assertTrue(engine.identity("", 0).getBoolean("video"))
        `when`(config.video()).thenReturn(false)
        assertFalse(engine.identity("", 0).getBoolean("video"))
    }

    @Test
    fun ringingWithTheCallersCameraShowsItsPicture() {
        val reply = invite("call-1", Wire.obj("camera", true))
        assertEquals("ringing", reply.getString("status"))
        assertTrue(reply.getBoolean("video"))
        assertTrue(engine.peerVideo)
        assertTrue(engine.farCamera)
        verify(video).openFar()
        assertFalse(engine.cameraOn)
    }

    @Test
    fun voiceOnlyWhenVideoIsOffHere() {
        `when`(config.video()).thenReturn(false)
        val reply = invite("call-1", Wire.obj("camera", true))
        assertFalse(reply.getBoolean("video"))
        assertFalse(engine.peerVideo)
        assertFalse(engine.allowVideo("call-1", kioskWire.token("call-1", "kitchen"), "127.0.0.1"))
        assertFalse(engine.camera(true))
        verify(video, never()).openFar()
    }

    @Test
    fun onlyTheCallersTokenOpensTheVideoSocket() {
        invite("call-1", Wire.obj("camera", false))
        assertTrue(engine.allowVideo("call-1", kioskWire.token("call-1", "kitchen"), "127.0.0.1"))
        assertFalse(engine.allowVideo("call-1", kioskWire.token("call-1", "hall"), "127.0.0.1"))
        assertFalse(engine.allowVideo("call-2", kioskWire.token("call-2", "kitchen"), "127.0.0.1"))
        assertFalse(engine.allowVideo("call-1", Wire("other").token("call-1", "kitchen"), "127.0.0.1"))
    }

    @Test
    fun videoSocketCarriesCameraStateFramesAndKeyRequests() {
        invite("call-1", Wire.obj("camera", false))
        engine.attachVideo("call-1", socket)
        assertEquals("{\"type\":\"camera\",\"on\":false}", socket.texts[0])

        engine.videoMessage("call-1", socket, "{\"type\":\"camera\",\"on\":true}", null)
        assertTrue(engine.farCamera)
        verify(video).openFar()
        val frame = VideoLinkTest.frame(true)
        engine.videoMessage("call-1", socket, null, frame)
        verify(video).receive(frame)
        assertTrue(engine.lastFarFrame > 0)

        engine.videoMessage("call-1", socket, "{\"type\":\"key\"}", null)
        verify(video).keyFrame()

        engine.videoMessage("call-1", socket, "{\"type\":\"camera\",\"on\":false}", null)
        assertFalse(engine.farCamera)
        verify(video).closeFar()
    }

    @Test
    fun cameraOnlyGoesOnWhenAskedAndTellsTheOtherSide() {
        invite("call-1", Wire.obj("camera", false))
        engine.attachVideo("call-1", socket)
        assertTrue(engine.camera(true))
        assertTrue(engine.cameraOn)
        verify(video).startCamera("medium")
        assertEquals("{\"type\":\"camera\",\"on\":true}", socket.texts[1])
        assertTrue(engine.camera(false))
        verify(video).stopCamera()
        assertEquals("{\"type\":\"camera\",\"on\":false}", socket.texts[2])
    }

    @Test
    fun noCameraNoSending() {
        `when`(video.hasCamera()).thenReturn(false)
        invite("call-1", Wire.obj("camera", true))
        assertTrue(engine.peerVideo)
        assertFalse(engine.camera(true))
        verify(video, never()).startCamera(anyString())
    }

    @Test
    fun announcementsNeverCarryVideo() {
        `when`(config.acceptAnnouncements()).thenReturn(true)
        val body =
            Wire.obj(
                "call", "b-1",
                "kind", "broadcast",
                "from", Wire.obj("id", "kitchen", "name", "Kitchen", "port", 2324),
                "video", Wire.obj("camera", true),
            )
        engine.incoming(body, kioskWire.token("b-1", "kitchen"), "127.0.0.1")
        assertFalse(engine.peerVideo)
        assertFalse(engine.camera(true))
    }

    @Test
    fun answeringRemotelyLeavesTheCameraOff() {
        val kiosk = MockWebServer()
        kiosk.enqueue(MockResponse().setBody("{\"ok\":true}"))
        kiosk.start()
        try {
            val body =
                Wire.obj(
                    "call", "call-1",
                    "kind", "call",
                    "from", Wire.obj("id", "kitchen", "name", "Kitchen", "port", kiosk.port),
                    "video", Wire.obj("camera", true),
                )
            engine.incoming(body, kioskWire.token("call-1", "kitchen"), "127.0.0.1")
            engine.answerRemotely()
            assertEquals(CallState.CONNECTING, engine.state)
            assertNotNull(kiosk.takeRequest(10, TimeUnit.SECONDS))
            assertFalse(engine.cameraOn)
            assertTrue(engine.farCamera)
            verify(video, never()).startCamera(anyString())
        } finally {
            kiosk.shutdown()
        }
    }

    @Test
    fun endingTheCallStopsVideoAndClosesItsSocket() {
        invite("call-1", Wire.obj("camera", true))
        engine.attachVideo("call-1", socket)
        engine.camera(true)
        engine.finish("Call ended", true)
        assertTrue(socket.closed)
        assertFalse(engine.peerVideo)
        assertFalse(engine.cameraOn)
        assertFalse(engine.farCamera)
        verify(video, atLeastOnce()).stop()
    }

    @Test
    fun callerOpensTheVideoSocketWhileTheKioskRings() {
        val opened = CountDownLatch(1)
        val received: BlockingQueue<String> = LinkedBlockingQueue()
        val offers: BlockingQueue<JSONObject> = LinkedBlockingQueue()
        val kiosk =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject = Wire.obj("id", "kiosk")

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
                        offers.add(body.optJSONObject("video"))
                        return Wire.obj("status", "ringing", "video", true)
                    }

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject =
                        Wire.obj("ok", true)

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean = false

                    override fun attach(id: String, link: IntercomServer.Link) {}

                    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {}

                    override fun disconnected(id: String, link: IntercomServer.Link) {}

                    override fun allowVideo(id: String, token: String?, host: String?): Boolean =
                        kioskWire.verify(token, id) != null

                    override fun attachVideo(id: String, link: IntercomServer.Link) {
                        opened.countDown()
                    }

                    override fun videoMessage(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {
                        if (text != null) received.add(text)
                    }
                },
                false,
                false,
            )
        kiosk.start(15000, true)
        try {
            val target = Peer("127.0.0.1", kiosk.listeningPort, false)
            target.id = "kiosk"
            target.name = "Kiosk"
            target.ready = true
            target.video = true
            engine.call(target, true)
            val offer = offers.poll(10, TimeUnit.SECONDS)
            assertNotNull(offer)
            assertTrue(offer!!.getBoolean("camera"))
            assertTrue(opened.await(10, TimeUnit.SECONDS))
            assertEquals("{\"type\":\"camera\",\"on\":true}", received.poll(10, TimeUnit.SECONDS))
            assertTrue(engine.peerVideo)
            assertTrue(engine.cameraOn)
            verify(video).startCamera("medium")
        } finally {
            kiosk.stop()
        }
    }
}
