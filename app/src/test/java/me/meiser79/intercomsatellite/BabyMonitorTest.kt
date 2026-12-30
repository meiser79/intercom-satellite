package me.meiser79.intercomsatellite

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** The baby monitor against a fake of the kiosk's plugin, on real WebSockets. */
class BabyMonitorTest {
    private val server = MockWebServer()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val now = AtomicLong(1_000_000)
    private val kioskWire = Wire("shared")
    private lateinit var config: Config
    private lateinit var history: CallHistory
    private lateinit var monitor: BabyMonitor
    private lateinit var peer: Peer
    private val played = LinkedBlockingQueue<ByteArray>()
    private val fromPhone = LinkedBlockingQueue<String>()
    private val sockets = LinkedBlockingQueue<WebSocket>()
    @Volatile private var busy = false

    /** The phone's sockets, so a test can break the link the way a lost Wi-Fi does. */
    private val phoneSockets = LinkedBlockingQueue<Socket>()
    private val factory =
        object : SocketFactory() {
            private fun kept(s: Socket): Socket = s.also { phoneSockets.add(it) }

            override fun createSocket(): Socket = kept(Socket())

            override fun createSocket(host: String, port: Int): Socket = kept(Socket(host, port))

            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                kept(Socket(host, port, local, localPort))

            override fun createSocket(host: InetAddress, port: Int): Socket = kept(Socket(host, port))

            override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                kept(Socket(address, port, local, localPort))
        }

    private val audio =
        object : BabyMonitor.Audio {
            override fun play(pcm: ByteArray) {
                played.add(pcm)
            }

            override fun stopPlaying() {}

            override fun talk(on: Boolean, sink: (ByteArray) -> Unit) {
                if (on) sink(ByteArray(2560))
            }
        }

    /**
     * The plugin's side of one listener: checks the token, then hands the socket to the test. With
     * [g722] it takes the subprotocol, as for a listener through the relay.
     */
    private fun plugin(g722: Boolean = false): MockResponse =
        MockResponse().apply { if (g722) setHeader(G722.HEADER, G722.NAME) }.withWebSocketUpgrade(
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sockets.add(webSocket)
                    webSocket.send(
                        Wire.obj("type", "hello", "version", "1", "codec", if (g722) "g722" else "pcm16")
                            .toString()
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    fromPhone.add(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    fromPhone.add("audio:" + bytes.size)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }
        )

    @Before
    fun setup() {
        config = mock(Config::class.java)
        `when`(config.tls()).thenReturn(true)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        peer = Peer("127.0.0.1", 2324, false).apply { id = "kiosk" }
        `when`(config.display(peer)).thenReturn("Kids' Room")
        history = CallHistory(TestPreferences.create())
        server.useHttps(TestTls.sockets, false)
        server.start()
        monitor =
            BabyMonitor(
                TestMessages(), config, timer, Wire("shared"), history, audio, { busy }, {},
                clock = now::get, http = OkHttpClient.Builder().socketFactory(factory).build(),
                port = server.port, retryMs = 200, lostAlarmMs = 1_000,
            )
    }

    @After
    fun tearDown() {
        monitor.stop()
        timer.shutdownNow()
        server.shutdown()
    }

    /** The next message from the phone of a type, skipping others. */
    private fun next(type: String): JSONObject {
        while (true) {
            val m = fromPhone.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no $type from the phone")
            if (m.startsWith("{") && JSONObject(m).optString("type") == type) return JSONObject(m)
        }
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError(what)
            Thread.sleep(10)
        }
    }

    private fun listen(): WebSocket {
        server.enqueue(plugin())
        monitor.start(peer)
        val socket = sockets.poll(5, TimeUnit.SECONDS)
        assertNotNull(socket)
        waitFor("linked") { monitor.linked }
        return socket!!
    }

    @Test
    fun listensWithATokenOfTheIntercomKey() {
        listen()
        val path = server.takeRequest().requestUrl!!
        assertEquals("/babymonitor/listen", path.encodedPath)
        assertNotNull(kioskWire.verify(path.queryParameter("token"), Wire.MONITOR))
        val gate = next("gate")
        assertEquals(BabyMonitor.DEFAULT_ABOVE_FLOOR_DB, gate.getDouble("aboveFloorDb"), 0.0)
        assertFalse(gate.getBoolean("always"))
        // No levels while the monitor's screen does not show.
        assertFalse(next("levels").getBoolean("on"))
        monitor.levels(true)
        assertTrue(next("levels").getBoolean("on"))
    }

    @Test
    fun playsTheRoomButNotDuringACall() {
        val s = listen()
        s.send(ByteArray(2560).toByteString())
        assertEquals(2560, played.poll(5, TimeUnit.SECONDS)!!.size)
        busy = true
        s.send(ByteArray(2560).toByteString())
        s.send(Wire.obj("type", "gate", "open", true).toString())
        waitFor("gate") { monitor.gateOpen }
        assertTrue(played.isEmpty())
    }

    @Test
    fun aSoundAfterALongQuietAlerts() {
        val s = listen()
        now.addAndGet(BabyMonitor.QUIET_BEFORE_ALERT_MS)
        s.send(Wire.obj("type", "gate", "open", true).toString())
        waitFor("alert") { monitor.alerts == 1 }
        s.send(Wire.obj("type", "gate", "open", false).toString())
        waitFor("closed") { !monitor.gateOpen }
        // Soon again: it plays, but wakes nobody a second time.
        now.addAndGet(5_000)
        s.send(Wire.obj("type", "gate", "open", true).toString())
        waitFor("open") { monitor.gateOpen }
        assertEquals(1, monitor.alerts)
    }

    @Test
    fun aMutedMicrophoneAlarmsAtOnce() {
        val s = listen()
        s.send(Wire.obj("type", "paused", "reason", "muted").toString())
        waitFor("alarm") { monitor.alarm.isNotEmpty() }
        assertEquals("The microphone of Kids' Room is muted.", monitor.alarm)
        s.send(Wire.obj("type", "resumed").toString())
        waitFor("resumed") { monitor.paused.isEmpty() }
        // The alarm sounds until the user stops it.
        assertTrue(monitor.alarm.isNotEmpty())
        monitor.silence()
        assertEquals("", monitor.alarm)
    }

    @Test
    fun thePluginStoppingAlarmsAtOnceAndTheMonitorConnectsAgain() {
        val s = listen()
        server.enqueue(plugin())
        s.close(1001, "stopped")
        waitFor("alarm") { monitor.alarm.isNotEmpty() }
        assertEquals("The baby monitor on Kids' Room stopped.", monitor.alarm)
        assertNotNull(sockets.poll(5, TimeUnit.SECONDS))
        waitFor("linked again") { monitor.linked }
    }

    @Test
    fun aBrokenLinkAlarmsOnlyWhenItStaysBroken() {
        listen()
        // Broken, and back before the alarm.
        server.enqueue(plugin())
        phoneSockets.forEach { it.close() }
        waitFor("lost") { !monitor.linked }
        assertNotNull(sockets.poll(5, TimeUnit.SECONDS))
        waitFor("back") { monitor.linked }
        Thread.sleep(1_200)
        assertEquals("", monitor.alarm)
        // Broken for good: the kiosk does not take the monitor back.
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        phoneSockets.forEach { it.close() }
        waitFor("alarm") { monitor.alarm.isNotEmpty() }
        assertEquals("Baby monitor lost the connection to Kids' Room.", monitor.alarm)
    }

    @Test
    fun talkingBackSendsTheVoice() {
        listen()
        monitor.talk(true)
        assertTrue(next("talk").getBoolean("on"))
        assertEquals("audio:2560", fromPhone.poll(5, TimeUnit.SECONDS))
        monitor.talk(false)
        assertFalse(next("talk").getBoolean("on"))
    }

    @Test
    fun theThresholdGoesToThePluginAndIsKept() {
        listen()
        next("gate")
        monitor.setThresholdShare(0.5)
        // Half of the meter, -45 dBFS, above the lowest floor of -80 dBFS.
        assertEquals(35.0, next("gate").getDouble("aboveFloorDb"), 0.01)
        org.mockito.Mockito.verify(config).setMonitorThreshold("kiosk", 35.0)
    }

    @Test
    fun stoppingLeavesAnEntryInTheHistory() {
        listen()
        monitor.stop()
        assertFalse(monitor.running())
        val entry = history.entries().first()
        assertTrue(entry.optBoolean("monitor"))
        assertEquals("Baby monitor stopped", entry.optString("result"))
    }

    @Test
    fun theProbeTellsAKioskWithThePluginFromOneWithAnotherKey() {
        server.enqueue(MockResponse().setBody(Wire.obj("version", "1", "key", Wire.fingerprint("shared"), "listeners", 0).toString()))
        assertEquals(BabyMonitor.Probe.AVAILABLE, monitor.probe(peer))
        server.enqueue(MockResponse().setBody(Wire.obj("version", "1", "key", Wire.fingerprint("other"), "listeners", 0).toString()))
        assertEquals(BabyMonitor.Probe.OTHER_KEY, monitor.probe(peer))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(BabyMonitor.Probe.NONE, monitor.probe(peer))
        // Through the relay while its tunnel is down, nothing can be asked.
        peer.viaRelay = true
        assertEquals(BabyMonitor.Probe.NONE, monitor.probe(peer))
    }

    @Test
    fun aProbeAskedTooOftenKeepsTheLastAnswer() {
        peer.babyMonitor = BabyMonitor.Probe.AVAILABLE
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(BabyMonitor.Probe.AVAILABLE, monitor.probe(peer))
    }

    @Test
    fun throughTheRelayTheRoomComesAsG722() {
        monitor.stop()
        monitor =
            BabyMonitor(
                TestMessages(), config, timer, Wire("shared"), history, audio, { busy }, {},
                clock = now::get, http = OkHttpClient(), port = 1, retryMs = 200, lostAlarmMs = 1_000,
                relay = { factory },
            )
        // The port from the gateway's kiosk list, not the default.
        peer.viaRelay = true
        peer.monitorPort = server.port
        server.enqueue(plugin(g722 = true))
        monitor.start(peer)
        val s = sockets.poll(5, TimeUnit.SECONDS)!!
        waitFor("linked") { monitor.linked }
        assertEquals(G722.NAME, server.takeRequest().getHeader(G722.HEADER))
        // Through the tunnel's sockets.
        assertFalse(phoneSockets.isEmpty())

        s.send(G722.Encoder().encode(ByteArray(2560)).toByteString())
        assertEquals(2560, played.poll(5, TimeUnit.SECONDS)!!.size)
        monitor.talk(true)
        next("talk")
        assertEquals("audio:640", fromPhone.poll(5, TimeUnit.SECONDS))
        monitor.talk(false)
    }

    @Test
    fun throughTheRelayTheProbeAsksThePluginsPort() {
        monitor.stop()
        monitor =
            BabyMonitor(
                TestMessages(), config, timer, Wire("shared"), history, audio, { busy }, {},
                clock = now::get, http = OkHttpClient(), port = 1, relay = { factory },
            )
        peer.viaRelay = true
        peer.monitorPort = server.port
        server.enqueue(MockResponse().setBody(Wire.obj("version", "1", "key", Wire.fingerprint("shared"), "listeners", 0).toString()))
        assertEquals(BabyMonitor.Probe.AVAILABLE, monitor.probe(peer))
        assertFalse(phoneSockets.isEmpty())
    }
}
