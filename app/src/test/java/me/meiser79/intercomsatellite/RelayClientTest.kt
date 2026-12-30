package me.meiser79.intercomsatellite

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * The relay client against a fake Home Assistant and a fake gateway on one MockWebServer: the
 * sign-in, the ingress session, the hello, and streams in both directions.
 */
class RelayClientTest {
    /** A frame from the phone. */
    private class Frame(val type: Byte, val id: Int, val payload: ByteArray) {
        val text: String
            get() = String(payload, Charsets.UTF_8)
    }

    private val server = MockWebServer()
    private val frames: BlockingQueue<ByteArray> = LinkedBlockingQueue()
    private val hello = CompletableFuture<JSONObject>()

    /** Every hello, in order. */
    private val hellos: BlockingQueue<JSONObject> = LinkedBlockingQueue()

    /** What the fake gateway got per stream when resumed. */
    @Volatile private var resumeGot: JSONObject? = null
    @Volatile private var gateway: WebSocket? = null
    @Volatile private var cookie: String? = ""
    @Volatile private var slug = SLUG
    @Volatile private var closeReason: String? = null

    /** Whether the tunnel closes before the welcome, as Home Assistant's while the gateway is down. */
    @Volatile private var closeAtOnce = false

    /** Whether the fake gateway answers the keepalive, as the gateway does since it knows it. */
    @Volatile private var pongs = true

    /** How many tunnel requests the fake proxy in front of the gateway fails with 502. */
    private val failTunnels = AtomicInteger()
    private val haOpen = AtomicInteger()
    private val commands: MutableList<String> = CopyOnWriteArrayList()
    private var client: RelayClient? = null
    private lateinit var appServer: ServerSocket

    /** The ports the app's server saw connections come from. */
    private val accepted: BlockingQueue<Int> = LinkedBlockingQueue()
    /** What the phone told the gateway of its baby monitor. */
    private val monitors: BlockingQueue<JSONObject> = LinkedBlockingQueue()
    /** The phone's baby monitor server: it only counts who connects. */
    private lateinit var monitorServer: ServerSocket
    private val monitorAccepted: BlockingQueue<Int> = LinkedBlockingQueue()

    @Before
    fun setUp() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/api/websocket") return MockResponse().withWebSocketUpgrade(FakeHa())
                    if ((INGRESS + "relay/tunnel").replace("//", "/") == request.path) {
                        cookie = request.getHeader("Cookie")
                        if (failTunnels.getAndUpdate { maxOf(0, it - 1) } > 0)
                            return MockResponse().setResponseCode(502)
                        return MockResponse().withWebSocketUpgrade(FakeGateway())
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
        server.start()
        // The app's own intercom server: here it sends back what it gets.
        appServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val echo = Thread {
            while (!appServer.isClosed) {
                try {
                    val c = appServer.accept()
                    accepted.offer(c.port)
                    Thread { echo(c) }.start()
                } catch (e: IOException) {
                    return@Thread
                }
            }
        }
        echo.isDaemon = true
        echo.start()
        monitorServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        Thread {
                while (!monitorServer.isClosed) {
                    try {
                        monitorAccepted.offer(monitorServer.accept().port)
                    } catch (e: IOException) {
                        return@Thread
                    }
                }
            }
            .apply { isDaemon = true }
            .start()
    }

    @After
    fun tearDown() {
        client?.stop()
        appServer.close()
        monitorServer.close()
        server.shutdown()
    }

    private fun start(haToken: String, key: String): RelayClient {
        val wire = Wire(key)
        val c =
            RelayClient(
                server.url("/").toString(),
                haToken,
                "phone-1",
                "Phone",
                "test",
                false,
                appServer.localPort,
                { wire.token("relay", "phone-1") },
                slug,
                {},
                {},
                monitorServer.localPort,
            )
        client = c
        c.start()
        return c
    }

    private fun send(type: Byte, id: Int, payload: String) {
        gateway!!.send(frame(type, id, payload.toByteArray(Charsets.UTF_8)).toByteString())
    }

    /** The next frame from the phone. */
    private fun next(): Frame {
        val f = frames.poll(10, TimeUnit.SECONDS)
        assertNotNull("no frame from the phone", f)
        val b = ByteBuffer.wrap(f!!)
        val type = b.get()
        val id = b.getInt()
        return Frame(type, id, f.copyOfRange(5, f.size))
    }

    private fun connected(haToken: String = HA_TOKEN, key: String = KEY): RelayClient {
        val c = start(haToken, key)
        await("the tunnel") { c.state() == RelayClient.State.CONNECTED }
        return c
    }

    private fun failed(haToken: String = HA_TOKEN, key: String = KEY): RelayClient {
        val c = start(haToken, key)
        await("the failure") { c.state() == RelayClient.State.FAILED }
        return c
    }

    @Test
    fun connectsThroughIngress() {
        val c = connected()
        assertEquals("ingress_session=$SESSION", cookie)
        val h = hello.get(5, TimeUnit.SECONDS)
        assertEquals("phone-1", h.getString("id"))
        assertEquals("Phone", h.getString("name"))
        assertFalse(h.getBoolean("tls"))
        assertEquals(2331, c.port())
        assertEquals(1, c.kiosks().length())
        assertNotNull(c.socketFactory())
    }

    @Test
    fun reportsARejectedToken() {
        val c = failed(haToken = "bad-token")
        assertEquals(RelayClient.Problem.TOKEN, c.problem())
        assertNull(c.socketFactory())
    }

    /** The slug is all the app asks Home Assistant about; there is no searching. */
    @Test
    fun asksOnlyForItsOwnApp() {
        connected()
        assertFalse(commands.contains("get_panels"))
        assertFalse(commands.contains("get_states"))
    }

    @Test
    fun reportsAnUnknownSlug() {
        slug = ""
        assertEquals(RelayClient.Problem.NO_SLUG, failed().problem())
    }

    @Test
    fun reportsAMissingGateway() {
        slug = "a0d7b954_gone"
        assertEquals(RelayClient.Problem.NO_GATEWAY, failed().problem())
    }

    /** A tunnel that closes before its welcome failed: while the gateway restarts, it is not up. */
    @Test
    fun aTunnelClosedBeforeTheWelcomeFailed() {
        closeAtOnce = true
        val c = start(HA_TOKEN, KEY)
        await("the failure") { c.problem() == RelayClient.Problem.GATEWAY_FAILED }
        assertTrue(c.state() != RelayClient.State.CONNECTED)
        // While the gateway restarts the phone tries every 5 s, not 5, 10, 20.
        assertNotNull(hellos.poll(7, TimeUnit.SECONDS))
        assertNotNull(hellos.poll(7, TimeUnit.SECONDS))
        assertNotNull(hellos.poll(7, TimeUnit.SECONDS))
        closeAtOnce = false
        await("the tunnel") { c.state() == RelayClient.State.CONNECTED }
    }

    @Test
    fun reportsAnotherIntercomKey() {
        assertEquals(RelayClient.Problem.KEY, failed(key = "falscher-schluessel").problem())
    }

    /** At home the tunnel pauses and its sockets go away; away it connects again. */
    @Test
    fun pausesAtHome() {
        val c = connected()
        val tunnels = server.requestCount
        c.setPaused(true)
        await("the pause") { c.state() == RelayClient.State.PAUSED }
        await("the close frame") { closeReason != null }
        assertEquals("paused, kiosks reached directly", closeReason)
        assertNull(c.socketFactory())
        assertEquals(0, c.port())
        Thread.sleep(300)
        assertEquals("connected while paused", tunnels, server.requestCount)
        c.setPaused(false)
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
        assertEquals(2331, c.port())
    }

    /** A kiosk calling the phone: the gateway's stream reaches the app's own server. */
    @Test
    fun carriesIncomingStreams() {
        connected()
        send(RelayClient.OPEN, 2, "")
        var f = next()
        assertEquals(RelayClient.OPENED, f.type)
        assertEquals(2, f.id)
        send(RelayClient.DATA, 2, "GET /api/intercom/identity")
        val got = StringBuilder()
        while (got.length < "GET /api/intercom/identity".length) {
            f = next()
            assertEquals(RelayClient.DATA, f.type)
            assertEquals(2, f.id)
            got.append(f.text)
        }
        assertEquals("GET /api/intercom/identity", got.toString())
        send(RelayClient.CLOSE, 2, "")
    }

    /**
     * The gateway names the kiosk behind its stream; the phone knows it by the port its own
     * connection comes from, until the stream ends.
     */
    @Test
    fun knowsWhichKioskAStreamComesFrom() {
        val c = connected()
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        val port = accepted.poll(5, TimeUnit.SECONDS)
        assertNotNull(port)
        assertEquals("10.0.0.5", c.sourceOf(port!!))
        send(RelayClient.CLOSE, 2, "")
        await("the stream to be forgotten") { c.sourceOf(port).isEmpty() }
        assertEquals("", c.sourceOf(1))
    }

    /**
     * The phone sends a room away from home: the gateway hears of it with the tunnel, a listener's
     * stream marked for the baby monitor reaches the phone's baby monitor server, and stopping is
     * told too.
     */
    @Test
    fun carriesTheBabyMonitor() {
        val c = start(HA_TOKEN, KEY)
        c.monitor(true, true)
        await("the tunnel") { c.state() == RelayClient.State.CONNECTED }
        val on = monitors.poll(5, TimeUnit.SECONDS)
        assertNotNull(on)
        assertTrue(on!!.getBoolean("on") && on.getBoolean("tls"))
        assertEquals(MonitorServer.VERSION, on.optString("version"))

        send(RelayClient.OPEN, 2, "10.0.0.5 babymonitor")
        assertEquals(RelayClient.OPENED, next().type)
        assertNotNull(monitorAccepted.poll(5, TimeUnit.SECONDS))
        assertTrue(accepted.isEmpty())
        send(RelayClient.CLOSE, 2, "")

        c.monitor(false, false)
        val off = monitors.poll(5, TimeUnit.SECONDS)
        assertNotNull(off)
        assertFalse(off!!.getBoolean("on"))
    }

    /**
     * A resumed tunnel is told that the phone does not send, as sending may have stopped while the
     * tunnel was away, when the gateway could not hear of it; a new tunnel needs no word.
     */
    @Test
    fun aResumedTunnelHearsThatNoRoomIsSent() {
        val c = connected()
        assertNull(monitors.poll(300, TimeUnit.MILLISECONDS))
        resumeGot = JSONObject()
        c.reconnect()
        val off = monitors.poll(10, TimeUnit.SECONDS)
        assertNotNull(off)
        assertFalse(off!!.getBoolean("on"))
    }

    /** The phone calling a kiosk: an HTTP request on the tunnel's sockets goes into the tunnel. */
    @Test
    fun carriesOutgoingStreams() {
        val c = connected()
        val http =
            OkHttpClient.Builder()
                .socketFactory(c.socketFactory()!!)
                .dns(RelayClient.NAMES)
                .proxy(Proxy.NO_PROXY)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        val body = CompletableFuture<String>()
        Thread {
                try {
                    http.newCall(Request.Builder().url("http://10.0.0.5:2324/api/intercom/identity").build())
                        .execute()
                        .use { body.complete(it.body!!.string()) }
                } catch (e: Exception) {
                    body.completeExceptionally(e)
                }
            }
            .start()

        var f = next()
        assertEquals(RelayClient.OPEN, f.type)
        val id = f.id
        assertEquals(1, id % 2)
        assertEquals("10.0.0.5:2324", f.text)
        send(RelayClient.OPENED, id, "")
        val request = StringBuilder()
        while (!request.contains("\r\n\r\n")) {
            f = next()
            assertEquals(RelayClient.DATA, f.type)
            request.append(f.text)
        }
        assertTrue(request.startsWith("GET /api/intercom/identity HTTP/1.1"))
        send(RelayClient.DATA, id, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
        send(RelayClient.CLOSE, id, "")
        assertEquals("ok", body.get(10, TimeUnit.SECONDS))

        // A target the gateway refuses fails the request.
        val refused = CompletableFuture<Throwable?>()
        Thread {
                try {
                    http.newCall(Request.Builder().url("http://10.0.0.9:22/").build()).execute().use {
                        refused.complete(null)
                    }
                } catch (e: Exception) {
                    refused.complete(e)
                }
            }
            .start()
        do f = next() // the first stream's close may come first: OkHttp closes it too
        while (f.type == RelayClient.CLOSE && f.id == id)
        assertEquals(RelayClient.OPEN, f.type)
        send(RelayClient.CLOSE, f.id, "not a kiosk")
        assertNotNull("the refused request succeeded", refused.get(10, TimeUnit.SECONDS))
    }

    /**
     * Once the tunnel is up, the connection to Home Assistant closes, so its pings every minute do
     * not wake the phone; the keepalive signs in anew to confirm the session.
     */
    @Test
    fun keepaliveConfirmsTheSessionWithAShortSignIn() {
        val c = connected()
        await("Home Assistant's connection to close") { haOpen.get() == 0 }
        c.keepalive()
        assertFalse(commands.contains("supervisor/ingress/validate_session"))
        c.validateEvery = 0
        c.keepalive()
        assertTrue(commands.contains("supervisor/ingress/validate_session"))
        await("the short sign-in to end") { haOpen.get() == 0 }
        assertEquals(RelayClient.State.CONNECTED, c.state())
    }

    /** A gateway that does not answer the keepalive: the tunnel is gone. */
    @Test
    fun silentKeepaliveOpensTheTunnelAnew() {
        val c = connected()
        c.keepalive()
        val tunnels = server.requestCount
        pongs = false
        c.keepalive()
        await("a new tunnel") { server.requestCount > tunnels }
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
    }

    /** On a new network the tunnel is opened anew at once. */
    @Test
    fun reconnectsOnANewNetwork() {
        val c = connected()
        val tunnels = server.requestCount
        c.reconnect()
        await("a new tunnel") { server.requestCount > tunnels }
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
    }

    /** Reads the stream's data frames until want arrived; acks on the way are left out. */
    private fun data(id: Int, want: String): String {
        val got = StringBuilder()
        while (got.length < want.length) {
            val f = next()
            if (f.type == RelayClient.ACK) continue
            assertEquals(RelayClient.DATA, f.type)
            assertEquals(id, f.id)
            got.append(f.text)
        }
        return got.toString()
    }

    /**
     * A tunnel that breaks keeps its streams: the next one resumes it, says what arrived and sends
     * again what the gateway did not get; the app's own connection stays.
     */
    @Test
    fun resumesABrokenTunnel() {
        val c = connected()
        assertEquals("", hellos.take().getString("resume"))
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        assertNotNull(accepted.poll(5, TimeUnit.SECONDS))
        send(RelayClient.DATA, 2, "ping")
        assertEquals("ping", data(2, "ping"))

        // The gateway got none of it: the echo is lost with the tunnel, cut by a new network.
        resumeGot = JSONObject().put("2", 0)
        c.reconnect()
        val again = hellos.poll(10, TimeUnit.SECONDS)
        assertNotNull("no second hello", again)
        assertEquals(SECRET, again!!.getString("resume"))
        assertEquals(4, again.getJSONObject("got").getLong("2"))
        assertEquals("ping", data(2, "ping"))
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
        send(RelayClient.DATA, 2, "more")
        assertEquals("more", data(2, "more"))
        assertNull("a new connection to the app's server", accepted.poll(200, TimeUnit.MILLISECONDS))
    }

    /**
     * Data the gateway leaves unacknowledged for 5 seconds means the tunnel stands still: a new one
     * resumes the streams and sends the data again; acks that keep coming keep the tunnel.
     */
    @Test
    fun aTunnelStandingStillIsResumed() {
        connected()
        assertEquals("", hellos.take().getString("resume"))
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        assertNotNull(accepted.poll(5, TimeUnit.SECONDS))
        // Acknowledged each second: the tunnel stays.
        var sent = 0L
        repeat(7) {
            send(RelayClient.DATA, 2, "tick")
            assertEquals("tick", data(2, "tick"))
            sent += 4
            gateway!!.send(frame(RelayClient.ACK, 2, ByteBuffer.allocate(8).putLong(sent).array()).toByteString())
            Thread.sleep(1_000)
        }
        assertNull("a new tunnel while acks came", hellos.poll(0, TimeUnit.SECONDS))
        // Then none: after 5 seconds a new tunnel takes over.
        resumeGot = JSONObject().put("2", sent)
        send(RelayClient.DATA, 2, "lost")
        assertEquals("lost", data(2, "lost"))
        assertNull("a new tunnel too soon", hellos.poll(3, TimeUnit.SECONDS))
        val again = hellos.poll(6, TimeUnit.SECONDS)
        assertNotNull("no new tunnel", again)
        assertEquals(SECRET, again!!.getString("resume"))
        assertEquals("lost", data(2, "lost"))
    }

    /**
     * A try to resume that fails, e.g. with a 502 from a proxy while the network changes, keeps the
     * streams: the next try resumes them.
     */
    @Test
    fun aFailedTryToResumeKeepsTheStreams() {
        val c = connected()
        hellos.take()
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        assertNotNull(accepted.poll(5, TimeUnit.SECONDS))
        send(RelayClient.DATA, 2, "ping")
        assertEquals("ping", data(2, "ping"))

        resumeGot = JSONObject().put("2", 4)
        failTunnels.set(1)
        c.reconnect()
        val again = hellos.poll(20, TimeUnit.SECONDS)
        assertNotNull("no hello after the failed try", again)
        assertEquals(SECRET, again!!.getString("resume"))
        assertTrue("stream 2 given up", again.getJSONObject("got").has("2"))
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
        send(RelayClient.DATA, 2, "more")
        assertEquals("more", data(2, "more"))
    }

    /** Only who knows the secret gets through the tunnel's proxy: other apps reach 127.0.0.1 too. */
    @Test
    fun theProxyWantsTheSecret() {
        val c = connected()
        val port = (c.socketFactory() as RelayClient.Sockets).port()

        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write(byteArrayOf(5, 1, 0)) // no authentication
            val input = s.getInputStream()
            assertEquals(5, input.read())
            assertEquals(0xFF, input.read())
        }
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5000
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(byteArrayOf(5, 1, 2))
            assertEquals(5, input.read())
            assertEquals(2, input.read())
            out.write(byteArrayOf(1, 5) + "relay".toByteArray() + byteArrayOf(5) + "guess".toByteArray())
            assertEquals(1, input.read())
            assertEquals(1, input.read())
        }
        Socket("127.0.0.1", port).use { s -> // SOCKS 4
            s.soTimeout = 5000
            s.getOutputStream().write(byteArrayOf(4, 1, 9, 4, 10, 0, 0, 5, 0))
            assertEquals(-1, s.getInputStream().read())
        }
        assertNull("a stream was opened", frames.poll(300, TimeUnit.MILLISECONDS))
    }

    /** A gateway that does not resume: the streams of the broken tunnel are closed. */
    @Test
    fun dropsTheStreamsWhenNotResumed() {
        val c = connected()
        hellos.take()
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        resumeGot = null
        c.reconnect()
        val again = hellos.poll(10, TimeUnit.SECONDS)
        assertNotNull("no second hello", again)
        assertEquals(SECRET, again!!.getString("resume"))
        await("the tunnel again") { c.state() == RelayClient.State.CONNECTED }
        // The stream is gone: data for it goes nowhere, and a new one with its id is taken.
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
    }

    /** A tunnel the gateway closes on purpose is not resumed. */
    @Test
    fun aClosedTunnelIsNotResumed() {
        connected()
        hellos.take()
        gateway!!.close(1000, "the intercom connected again")
        val again = hellos.poll(10, TimeUnit.SECONDS)
        assertNotNull("no second hello", again)
        assertEquals("", again!!.getString("resume"))
    }

    /** The phone acknowledges what arrived, after 64 KB at the latest. */
    @Test
    fun acknowledges() {
        connected()
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        val chunk = "x".repeat(30_000)
        repeat(3) { send(RelayClient.DATA, 2, chunk) }
        var acked = 0L
        while (acked == 0L) {
            val f = next()
            if (f.type == RelayClient.ACK) acked = ByteBuffer.wrap(f.payload).getLong()
        }
        assertTrue("acked $acked", acked >= RelayClient.ACK_EVERY)
    }

    /**
     * A video socket's data waits while much is on its way, so the voice goes first; the gateway's
     * acks let it on.
     */
    @Test
    fun videoWaitsForTheGatewaysAcks() {
        connected()
        send(RelayClient.OPEN, 2, "10.0.0.5")
        assertEquals(RelayClient.OPENED, next().type)
        val request = "GET /api/intercom/video/c1 HTTP/1.1\r\n\r\n"
        val total = request.length + 100_000
        send(RelayClient.DATA, 2, request)
        repeat(10) { send(RelayClient.DATA, 2, "v".repeat(10_000)) }

        // The app's server echoes it; without an ack the echo stops after the backlog.
        var got = 0
        val quiet = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < quiet) {
            val f = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
            if (f[0] == RelayClient.DATA) got += f.size - 5
        }
        assertTrue("got $got of $total without an ack", got in 1..(24 * 1024 + 32 * 1024))
        while (got < total) {
            val n = ByteBuffer.allocate(8).putLong(got.toLong()).array()
            gateway!!.send(frame(RelayClient.ACK, 2, n).toByteString())
            val f = frames.poll(5, TimeUnit.SECONDS)
            assertNotNull("stuck at $got of $total", f)
            if (f!![0] == RelayClient.DATA) got += f.size - 5
        }
        assertEquals(total, got)
    }

    @Test
    fun checksTheUrl() {
        assertTrue(RelayClient.validUrl("https://ha.example.org"))
        assertFalse(RelayClient.validUrl("ha.example.org"))
        // The token would cross the internet in plain text.
        assertFalse(RelayClient.validUrl("http://ha.example.org"))
    }

    /** Home Assistant's WebSocket API as far as the relay uses it. */
    private inner class FakeHa : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            haOpen.incrementAndGet()
            webSocket.send("{\"type\":\"auth_required\",\"ha_version\":\"2026.12.0\"}")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            haOpen.decrementAndGet()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            haOpen.decrementAndGet()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val m = JSONObject(text)
            val type = m.getString("type")
            if (type == "auth") {
                webSocket.send(
                    if (HA_TOKEN == m.getString("access_token")) "{\"type\":\"auth_ok\"}"
                    else "{\"type\":\"auth_invalid\",\"message\":\"Invalid access token or password\"}"
                )
                return
            }
            commands.add(type)
            val id = m.getInt("id")
            val result: Any =
                when (type) {
                    "supervisor/ingress/info" -> {
                        if (SLUG != m.getString("slug")) {
                            webSocket.send(
                                Wire.obj(
                                        "id", id,
                                        "type", "result",
                                        "success", false,
                                        "error",
                                        Wire.obj("code", "unknown_error", "message", "Addon is not installed"),
                                    )
                                    .toString()
                            )
                            return
                        }
                        Wire.obj("slug", m.getString("slug"), "ingress_url", INGRESS)
                    }
                    "supervisor/ingress/session" -> Wire.obj("session", SESSION)
                    "supervisor/ingress/validate_session" -> JSONObject()
                    else -> {
                        webSocket.send(
                            Wire.obj("id", id, "type", "result", "success", false, "error", Wire.obj("code", "unknown_command"))
                                .toString()
                        )
                        return
                    }
                }
            webSocket.send(Wire.obj("id", id, "type", "result", "success", true, "result", result).toString())
        }
    }

    /** The gateway's tunnel: checks the hello and records the phone's frames. */
    private inner class FakeGateway : WebSocketListener() {
        /** Like the real gateway, it answers the phone's close and ends the connection. */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closeReason = reason
            webSocket.close(1000, null)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val m = JSONObject(text)
            if (m.optString("type") == "ping") {
                if (pongs) webSocket.send("{\"type\":\"pong\"}")
                return
            }
            if (m.optString("type") == "monitor") {
                monitors.add(m)
                return
            }
            hello.complete(m)
            hellos.add(m)
            if (closeAtOnce) {
                webSocket.close(1001, null)
                return
            }
            if (Wire(KEY).verify(m.getString("token"), "relay") == null) {
                webSocket.send("{\"type\":\"error\",\"message\":\"wrong intercom key\"}")
                webSocket.close(1000, null)
                return
            }
            gateway = webSocket
            val welcome =
                JSONObject(
                    "{\"type\":\"welcome\",\"gateway\":\"g1\",\"version\":\"test\",\"port\":2331," +
                        "\"kiosks\":[{\"id\":\"a1b2\",\"name\":\"Flur\",\"address\":\"10.0.0.5\",\"port\":2324,\"tls\":false}]}"
                )
            // Like the gateway since it can resume: a session for who asks, and on resume what it
            // got.
            welcome.put("session", SECRET)
            val got = resumeGot
            if (SECRET == m.optString("resume") && got != null) welcome.put("resumed", true).put("got", got)
            webSocket.send(welcome.toString())
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            frames.add(bytes.toByteArray())
        }
    }

    private companion object {
        const val KEY = "relay-schluessel"
        const val HA_TOKEN = "good-token"
        const val SESSION = "S1"
        const val SLUG = "9eecc701_intercom_gateway"
        const val INGRESS = "/api/hassio_ingress/TOK/"

        /** The fake gateway's secret to resume with. */
        const val SECRET = "geheim"

        fun await(what: String, ok: () -> Boolean) {
            val until = System.currentTimeMillis() + 10_000
            while (!ok()) {
                if (System.currentTimeMillis() > until) fail("timed out waiting for $what")
                Thread.sleep(20)
            }
        }

        fun frame(type: Byte, id: Int, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(5 + payload.size).put(type).putInt(id).put(payload).array()

        fun echo(c: Socket) {
            try {
                c.use { s ->
                    val input: InputStream = s.getInputStream()
                    val out: OutputStream = s.getOutputStream()
                    val b = ByteArray(1024)
                    while (true) {
                        val n = input.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                    }
                }
            } catch (_: IOException) {}
        }
    }
}
