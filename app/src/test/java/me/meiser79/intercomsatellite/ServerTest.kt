package me.meiser79.intercomsatellite

import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerTest {
    private lateinit var server: IntercomServer
    private lateinit var client: OkHttpClient
    private val phone = Wire("shared-key")
    private val kiosk = Wire("shared-key")
    @Volatile private var active = ""
    @Volatile private var receivedAction = ""
    @Volatile private var attached = false
    @Volatile private var identityPort = 0
    @Volatile private var heard = 0

    @Before
    fun start() {
        client = OkHttpClient.Builder().readTimeout(3, TimeUnit.SECONDS).build()
        server =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject {
                        identityPort = port
                        return Wire.obj(
                            "id", "phone",
                            "name", "Phone",
                            "enabled", true,
                            "key", Wire.fingerprint("shared-key"),
                            "dnd", false,
                            "endpoint", Wire.obj("port", server.listeningPort, "tls", false),
                        )
                    }

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
                        val id = body.optString("call")
                        if (phone.verify(token, id) == null) return Wire.obj("code", 403, "status", "key")
                        active = id
                        return Wire.obj("status", "ringing")
                    }

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject {
                        if (phone.verify(token, id) == null || id != active) return Wire.obj("code", 403, "ok", false)
                        receivedAction = body.optString("action")
                        return Wire.obj("ok", true)
                    }

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean =
                        id == active && phone.verify(token, id) != null

                    override fun attach(id: String, link: IntercomServer.Link) {
                        attached = true
                        link.text("{\"type\":\"talk\",\"on\":false}")
                    }

                    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {
                        if (bytes != null) {
                            heard = bytes.size
                            link.bytes(bytes)
                        } else link.text(text!!)
                    }

                    override fun disconnected(id: String, link: IntercomServer.Link) {}
                },
                false,
                false,
            )
        server.start(5000, true)
    }

    @After
    fun stop() {
        server.stop()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    private fun url(path: String): String = "http://127.0.0.1:" + server.listeningPort + path

    private fun get(path: String): Response = client.newCall(Request.Builder().url(url(path)).build()).execute()

    private fun post(path: String, body: String, token: String): Response =
        client
            .newCall(
                Request.Builder()
                    .url(url(path))
                    .header("Authorization", "Bearer $token")
                    .post(body.toRequestBody(JSON))
                    .build()
            )
            .execute()

    /** Through the relay all kiosks probe from 127.0.0.1 at once; none is turned away. */
    @Test
    fun relayedProbesAreNotLimited() {
        server.relayed = true
        repeat(3) { get("/api/intercom/identity").use { assertEquals(200, it.code) } }
    }

    @Test
    fun publicIdentityMatchesKioskContractAndLimitsProbes() {
        get("/api/intercom/identity").use { r ->
            assertEquals(200, r.code)
            val j = JSONObject(r.body!!.string())
            assertEquals("Phone", j.getString("name"))
            assertTrue(j.getBoolean("enabled"))
            assertEquals(8, j.getString("key").length)
            assertEquals(server.listeningPort, j.getJSONObject("endpoint").getInt("port"))
        }
        get("/api/intercom/identity").use { assertEquals(429, it.code) }
    }

    /** The identity learns the asker's port, which tells streams through the relay apart. */
    @Test
    fun identityKnowsTheAskersPort() {
        Socket("127.0.0.1", server.listeningPort).use { s ->
            s.getOutputStream()
                .write(
                    "GET /api/intercom/identity HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
            assertTrue(String(s.getInputStream().readAllBytes()).startsWith("HTTP/1.1 200"))
            assertEquals(s.localPort, identityPort)
        }
    }

    @Test
    fun callAndHangupUseFreshAuthenticatedTokens() {
        val token = kiosk.token("call-1", "kitchen")
        post("/api/intercom/call", "{\"call\":\"call-1\",\"kind\":\"call\",\"from\":{\"id\":\"kitchen\"}}", token)
            .use { r ->
                assertEquals(200, r.code)
                assertEquals("ringing", JSONObject(r.body!!.string()).getString("status"))
            }
        post("/api/intercom/call/call-1", "{\"action\":\"hangup\"}", token).use { assertEquals(403, it.code) }
        post("/api/intercom/call/call-1", "{\"action\":\"hangup\"}", kiosk.token("call-1", "kitchen")).use {
            assertEquals(200, it.code)
            assertEquals("hangup", receivedAction)
        }
    }

    @Test
    fun chunkedAnswerCallbackIsAccepted() {
        active = "chunked-call"
        val body =
            object : RequestBody() {
                override fun contentType(): MediaType = JSON

                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("{\"action\":\"answer\"}")
                }
            }
        client
            .newCall(
                Request.Builder()
                    .url(url("/api/intercom/call/$active"))
                    .header("Authorization", "Bearer " + kiosk.token(active, "kitchen"))
                    .post(body)
                    .build()
            )
            .execute()
            .use {
                assertEquals(200, it.code)
                assertEquals("answer", receivedAction)
            }
    }

    @Test
    fun binaryPcmAndTalkControlRoundTripOverRealWebSocket() {
        active = "audio-1"
        val binary = CountDownLatch(1)
        val talk = CountDownLatch(1)
        val expected = ByteArray(2560) { (it % 251).toByte() }
        var failure: Throwable? = null
        val socket =
            client.newWebSocket(
                Request.Builder()
                    .url(
                        url(
                            "/api/intercom/audio/audio-1?token=" +
                                URLEncoder.encode(kiosk.token("audio-1", "kitchen"), "UTF-8")
                        )
                    )
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(expected.toByteString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("talk")) talk.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (!expected.contentEquals(bytes.toByteArray())) failure = AssertionError("PCM changed")
                        binary.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        failure = t
                        binary.countDown()
                    }
                },
            )
        assertTrue(binary.await(5, TimeUnit.SECONDS))
        assertNull(failure)
        assertEquals(2560, heard)
        assertTrue(talk.await(2, TimeUnit.SECONDS))
        assertTrue(attached)
        socket.close(1000, "done")
    }

    /** Offered G.722 by the gateway, the phone takes it: the voice comes and goes coded, PCM inside. */
    @Test
    fun audioTakesTheGatewaysG722Offer() {
        active = "audio-2"
        val pcm = ByteArray(2560) { (it % 251).toByte() }
        val coded = G722.Encoder().encode(pcm)
        val back = CountDownLatch(1)
        var answer: String? = null
        var got = 0
        val socket =
            client.newWebSocket(
                Request.Builder()
                    .url(
                        url(
                            "/api/intercom/audio/audio-2?token=" +
                                URLEncoder.encode(kiosk.token("audio-2", "kitchen"), "UTF-8")
                        )
                    )
                    .header(G722.HEADER, G722.NAME)
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        answer = response.header(G722.HEADER)
                        webSocket.send(coded.toByteString())
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        got = bytes.size
                        back.countDown()
                    }
                },
            )
        assertTrue(back.await(5, TimeUnit.SECONDS))
        assertEquals(G722.NAME, answer)
        assertEquals(2560, heard)
        assertEquals(640, got)
        socket.close(1000, "done")
    }

    @Test
    fun unauthenticatedSocketAndOversizedBodyAreRefused() {
        client
            .newCall(
                Request.Builder()
                    .url(url("/api/intercom/audio/call-1?token=bad"))
                    .header("Upgrade", "websocket")
                    .header("Connection", "Upgrade")
                    .build()
            )
            .execute()
            .use { assertEquals(403, it.code) }
        post("/api/intercom/call", "x".repeat(65537), "invalid").use { assertEquals(413, it.code) }
    }

    @Test
    fun tlsRequiredDoesNotAcceptPlaintextInvites() {
        val secureOnly =
            IntercomServer(
                0,
                object : IntercomServer.Listener {
                    override fun identity(host: String?, port: Int): JSONObject = Wire.obj("enabled", true)

                    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject =
                        throw AssertionError()

                    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject =
                        throw AssertionError()

                    override fun allowAudio(id: String, token: String?, host: String?): Boolean =
                        throw AssertionError()

                    override fun attach(id: String, link: IntercomServer.Link) {}

                    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {}

                    override fun disconnected(id: String, link: IntercomServer.Link) {}
                },
                false,
                true,
            )
        try {
            secureOnly.start(5000, true)
            client
                .newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:" + secureOnly.listeningPort + "/api/intercom/call")
                        .post("{}".toRequestBody(JSON))
                        .build()
                )
                .execute()
                .use { assertEquals(426, it.code) }
        } finally {
            secureOnly.stop()
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
