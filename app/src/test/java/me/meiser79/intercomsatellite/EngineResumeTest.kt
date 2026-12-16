package me.meiser79.intercomsatellite

import java.net.URLEncoder
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * A call to a kiosk that takes resume: a voice link lost without an end keeps the call, the phone
 * sends resume and opens the audio socket again; a kiosk that ended the call ends it here too.
 */
class EngineResumeTest {
    private lateinit var engine: Engine
    private lateinit var audio: AudioPipe
    private lateinit var phone: IntercomServer
    private lateinit var kiosk: IntercomServer
    private val client = OkHttpClient()
    private val kioskWire = Wire("shared")
    private val kioskLinks: BlockingQueue<IntercomServer.Link> = LinkedBlockingQueue()
    private val resumes: BlockingQueue<JSONObject> = LinkedBlockingQueue()
    @Volatile private var invitation: JSONObject? = null

    /** What the kiosk answers to resume: its status and HTTP code. */
    @Volatile private var resumeStatus = "resumed"
    @Volatile private var resumeCode = 200
    private lateinit var target: Peer

    @Before
    fun setup() {
        val config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        `when`(config.name()).thenReturn("Phone")
        audio = mock(AudioPipe::class.java)
        `when`(audio.microphoneAvailable).thenReturn(true)
        engine = Engine(null, TestMessages(), config, {}, audio)
        engine.running = true
        engine.localNetwork = { true }
        phone = IntercomServer(0, engine, false, false)
        phone.start(15000, true)
        kiosk =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject =
                        Wire.obj("id", "kiosk", "resume", true)

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
                        invitation = body
                        return Wire.obj("status", "ringing")
                    }

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject {
                        if (body.optString("action") == "resume") {
                            resumes.add(body)
                            return Wire.obj("code", resumeCode, "status", resumeStatus, "state", "in_call")
                        }
                        return Wire.obj("ok", kioskWire.verify(token, id) != null)
                    }

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean =
                        kioskWire.verify(token, id) != null

                    override fun attach(id: String, link: IntercomServer.Link) {
                        kioskLinks.add(link)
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
        target.resume = true
        engine.peers[target.addressKey()] = target
    }

    @After
    fun cleanup() {
        engine.stop()
        phone.stop()
        kiosk.stop()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    /** The phone calls the kiosk, the kiosk answers and takes the audio socket. */
    private fun connected(): IntercomServer.Link {
        engine.call(target)
        awaitState(CallState.CALLING)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (invitation == null && System.nanoTime() < until) Thread.sleep(20)
        assertNotNull(invitation)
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
            .use { assertEquals(200, it.code) }
        val l = kioskLinks.poll(10, TimeUnit.SECONDS)
        assertNotNull(l)
        awaitState(CallState.IN_CALL)
        return l!!
    }

    private fun awaitState(state: CallState) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (state != engine.state && System.nanoTime() < until) Thread.sleep(20)
        assertEquals(engine.diagnostics.report(), state, engine.state)
    }

    private fun awaitResumed() {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (engine.reconnecting && System.nanoTime() < until) Thread.sleep(20)
        assertFalse(engine.reconnecting)
    }

    @Test
    fun callSaysItReconnectsToAKioskThatTakesResume() {
        connected()
        assertTrue(invitation!!.getJSONObject("from").getBoolean("reconnects"))
        assertTrue(engine.resumable)
    }

    @Test
    fun lostVoiceLinkIsResumedAndOpenedAgain() {
        val first = connected()
        val id = engine.callId
        first.close() // no end: the link died
        val resume = resumes.poll(10, TimeUnit.SECONDS)
        assertNotNull(engine.diagnostics.report(), resume)
        assertEquals(engine.port(), resume!!.getJSONObject("from").getInt("port"))
        assertFalse(resume.getJSONObject("from").getBoolean("tls"))
        val second = kioskLinks.poll(10, TimeUnit.SECONDS)
        assertNotNull(engine.diagnostics.report(), second)
        awaitResumed()
        assertEquals(CallState.IN_CALL, engine.state)
        assertEquals(id, engine.callId)
        assertNotNull(engine.link)
    }

    @Test
    fun callTheKioskEndedEndsHere() {
        resumeStatus = "gone"
        resumeCode = 404
        val first = connected()
        first.close()
        assertNotNull(resumes.poll(10, TimeUnit.SECONDS))
        awaitState(CallState.IDLE)
    }

    @Test
    fun endFromTheKioskEndsTheCallWithoutResume() {
        val first = connected()
        first.text(Wire.obj("type", "end").toString())
        first.close()
        awaitState(CallState.IDLE)
        assertNull(resumes.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun callFromTheGatewaySayingResumeIsAnsweredWithReconnects() {
        val gateway = Wire("shared")
        val from = Wire.obj("id", "gateway", "name", "Door", "port", 2325, "resume", true)
        val out =
            engine.incoming(
                Wire.obj("call", "bridge-1", "kind", "call", "from", from),
                gateway.token("bridge-1", "gateway"),
                "127.0.0.1",
            )
        assertTrue(out.toString(), out.getBoolean("reconnects"))
        assertTrue(engine.resumable)
    }

    /**
     * The gateway calls for a bridge from no listed peer: a lost voice link is resumed at the
     * call's own address, and the phone opens the audio socket there.
     */
    @Test
    fun callFromTheGatewayIsResumedAtItsAddress() {
        engine.peers.clear()
        val gateway = Wire("shared")
        val from = Wire.obj("id", "gateway", "name", "Door", "port", kiosk.listeningPort, "resume", true)
        engine.incoming(
            Wire.obj("call", "bridge-3", "kind", "call", "from", from),
            gateway.token("bridge-3", "gateway"),
            "127.0.0.1",
        )
        awaitState(CallState.RINGING)
        engine.answer()
        val open = CountDownLatch(1)
        val first =
            client.newWebSocket(
                Request.Builder()
                    .url(
                        "ws://127.0.0.1:" + phone.listeningPort + "/api/intercom/audio/bridge-3?token=" +
                            URLEncoder.encode(gateway.token("bridge-3", "gateway"), "UTF-8")
                    )
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        open.countDown()
                    }
                },
            )
        assertTrue(open.await(10, TimeUnit.SECONDS))
        awaitState(CallState.IN_CALL)
        first.cancel() // the link dies, no end
        val resume = resumes.poll(10, TimeUnit.SECONDS)
        assertNotNull(engine.diagnostics.report(), resume)
        assertNotNull(engine.diagnostics.report(), kioskLinks.poll(10, TimeUnit.SECONDS))
        awaitResumed()
        assertEquals(CallState.IN_CALL, engine.state)
    }

    @Test
    fun callFromAnUnknownCallerIsAnsweredWithoutReconnects() {
        val gateway = Wire("shared")
        val from = Wire.obj("id", "gateway", "name", "Door", "port", 2325)
        val out =
            engine.incoming(
                Wire.obj("call", "bridge-2", "kind", "call", "from", from),
                gateway.token("bridge-2", "gateway"),
                "127.0.0.1",
            )
        assertFalse(out.toString(), out.optBoolean("reconnects"))
    }

    @Test
    fun kioskWithoutResumeEndsTheCallAtOnce() {
        target.resume = false
        val first = connected()
        assertFalse(invitation!!.getJSONObject("from").getBoolean("reconnects"))
        first.close()
        awaitState(CallState.IDLE)
        assertNull(resumes.poll(500, TimeUnit.MILLISECONDS))
    }
}
