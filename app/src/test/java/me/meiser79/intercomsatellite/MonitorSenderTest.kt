package me.meiser79.intercomsatellite

import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** This phone sending its room, heard by the app's own baby monitor on loopback, as another phone would. */
class MonitorSenderTest {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val played = LinkedBlockingQueue<ByteArray>()
    private lateinit var sender: MonitorSender
    private lateinit var monitor: BabyMonitor
    private lateinit var peer: Peer
    private var listening: Config? = null

    private val audio =
        object : BabyMonitor.Audio {
            override fun play(pcm: ByteArray) {
                played.add(pcm)
            }

            override fun stopPlaying() {}

            override fun talk(on: Boolean, sink: (ByteArray) -> Unit) {
                if (on) sink(frame(-20.0))
            }
        }

    private fun config(key: String, id: String, tls: Boolean = true): Config =
        mock(Config::class.java).also {
            `when`(it.tls()).thenReturn(tls)
            `when`(it.key()).thenReturn(key)
            `when`(it.id()).thenReturn(id)
            `when`(it.name()).thenReturn("Kids' phone")
        }

    @Before
    fun setup() {
        val port = ServerSocket(0).use { it.localPort }
        sender = MonitorSender(null, config("shared", "sender"), Wire("shared"), {}, port) { TestTls.server }
        val c = config("shared", "listener")
        listening = c
        peer = Peer("127.0.0.1", 2324, false).apply { id = "sender" }
        `when`(c.display(peer)).thenReturn("Kids' phone")
        monitor =
            BabyMonitor(
                TestMessages(), c, timer, Wire("shared"), CallHistory(TestPreferences.create()), audio, { false }, {},
                port = port, retryMs = 200, lostAlarmMs = 1_000,
            )
    }

    @After
    fun tearDown() {
        monitor.stop()
        sender.stop()
        timer.shutdownNow()
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError(what)
            Thread.sleep(10)
        }
    }

    @Test
    fun anotherPhoneListensToTheRoom() {
        assertTrue(sender.start())
        assertEquals(BabyMonitor.Probe.AVAILABLE, monitor.probe(peer))
        monitor.start(peer)
        waitFor("linked") { monitor.linked && sender.listeners == 1 }

        // A quiet room sends nothing; a sound opens the gate and plays the second before it too.
        repeat(125) { sender.feed(frame(-70.0)) }
        Thread.sleep(200)
        assertTrue(played.isEmpty())
        repeat(3) { sender.feed(frame(-25.0)) }
        waitFor("gate open") { monitor.gateOpen && sender.sound }
        // Twelve frames from before the sound and the one that opened the gate.
        assertEquals(2560, played.poll(5, TimeUnit.SECONDS)!!.size)
        waitFor("pre-roll") { played.size >= 12 }

        // Talking back: the room sends nothing meanwhile.
        monitor.talk(true)
        Thread.sleep(200)
        played.clear()
        repeat(3) { sender.feed(frame(-25.0)) }
        Thread.sleep(200)
        assertTrue(played.isEmpty())
        monitor.talk(false)

        // The phone stopping sends a goodbye: the alarm sounds at once, as for a plugin.
        sender.stop()
        waitFor("alarm") { !monitor.linked && monitor.alarm.isNotEmpty() }
        assertEquals(0, sender.listeners)
    }

    @Test
    fun aPhoneWithAnotherKeyIsTold() {
        assertTrue(sender.start())
        val other =
            BabyMonitor(
                TestMessages(), config("other", "x"), timer, Wire("other"), CallHistory(TestPreferences.create()),
                audio, { false }, {}, port = sender.port(),
            )
        assertEquals(BabyMonitor.Probe.OTHER_KEY, other.probe(peer))
    }

    /**
     * A listener through the gateway's relay, as when the phone sends away from home, asks for
     * G.722: the room comes encoded and plays as PCM, and its voice reaches the room decoded.
     */
    @Test
    fun aListenerThroughTheRelayGetsG722() {
        assertTrue(sender.start())
        val relayed = Peer("127.0.0.1", 2324, false).apply { id = "sender"; viaRelay = true; monitorPort = sender.port() }
        val far =
            BabyMonitor(
                TestMessages(), listening!!, timer, Wire("shared"), CallHistory(TestPreferences.create()), audio,
                { false }, {}, port = sender.port(), retryMs = 200, lostAlarmMs = 1_000,
                relay = { javax.net.SocketFactory.getDefault() },
            )
        `when`(listening!!.display(relayed)).thenReturn("Kids' phone")
        try {
            far.start(relayed)
            waitFor("linked") { far.linked && sender.listeners == 1 }
            repeat(3) { sender.feed(frame(-25.0)) }
            waitFor("gate open") { far.gateOpen }
            // G.722 is a quarter of the data; decoded, the room plays as 80 ms of PCM.
            assertEquals(2560, played.poll(5, TimeUnit.SECONDS)!!.size)
        } finally {
            far.stop()
        }
    }

    /**
     * The phone that sends leaves the home network and the gateway stands in for it at another
     * address and port: the listener follows at once, without waiting for the old link to break
     * and without an alarm.
     */
    @Test
    fun theListenerFollowsAPhoneThatMoved() {
        assertTrue(sender.start())
        monitor.start(peer)
        waitFor("linked") { monitor.linked && sender.listeners == 1 }
        val port = ServerSocket(0).use { it.localPort }
        val there = MonitorSender(null, config("shared", "sender"), Wire("shared"), {}, port) { TestTls.server }
        try {
            assertTrue(there.start())
            val moved = Peer("127.0.0.1", 2324, false).apply { id = "sender"; monitorPort = port }
            `when`(listening!!.display(moved)).thenReturn("Kids' phone")
            monitor.follow(moved)
            waitFor("followed") { monitor.linked && there.listeners == 1 }
            // The same way again changes nothing.
            monitor.follow(moved)
            Thread.sleep(200)
            assertEquals(1, there.listeners)
            assertTrue(monitor.alarm.isEmpty())
        } finally {
            there.stop()
        }
    }

    /** Listeners through the relay all come from 127.0.0.1 and may ask at once. */
    @Test
    fun probesFromTheRelayAreNotLimited() {
        assertTrue(sender.start())
        repeat(3) { assertEquals(BabyMonitor.Probe.AVAILABLE, monitor.probe(peer.apply { monitorPort = sender.port() })) }
    }

    /** The room moves to a way that does not answer: the alarm sounds as for a link that broke. */
    @Test
    fun aMoveToAWayThatFailsSoundsTheAlarm() {
        assertTrue(sender.start())
        monitor.start(peer)
        waitFor("linked") { monitor.linked && sender.listeners == 1 }
        val nowhere = Peer("127.0.0.1", 2324, false).apply { id = "sender"; monitorPort = ServerSocket(0).use { it.localPort } }
        `when`(listening!!.display(nowhere)).thenReturn("Kids' phone")
        monitor.follow(nowhere)
        waitFor("alarm") { monitor.alarm.isNotEmpty() }
        assertFalse(monitor.linked)
    }

    /**
     * The listening phone's network changes: its link goes at once and comes back, and while the
     * room has no new way, the time does not count toward the alarm.
     */
    @Test
    fun theListenersOwnNetworkChangeSoundsNoAlarm() {
        assertTrue(sender.start())
        monitor.start(peer)
        waitFor("linked") { monitor.linked && sender.listeners == 1 }
        monitor.networkChanged()
        waitFor("back") { monitor.linked && sender.listeners == 1 }
        // Again, with no way to the room on the new network: longer than its alarm time stays quiet.
        peer.monitorPort = ServerSocket(0).use { it.localPort }
        monitor.networkChanged()
        Thread.sleep(2_500)
        assertFalse(monitor.linked)
        assertTrue(monitor.alarm, monitor.alarm.isEmpty())
    }

    @Test
    fun aListenerSetToAnotherEncryptionIsTold() {
        assertTrue(sender.start())
        val plain =
            BabyMonitor(
                TestMessages(), config("shared", "x", tls = false), timer, Wire("shared"),
                CallHistory(TestPreferences.create()), audio, { false }, {}, port = sender.port(),
            )
        assertEquals(BabyMonitor.Probe.OTHER_TLS, plain.probe(peer))
    }

    @Test
    fun withoutTlsBothSidesListenPlain() {
        sender.stop()
        val port = ServerSocket(0).use { it.localPort }
        val open = MonitorSender(null, config("shared", "sender", tls = false), Wire("shared"), {}, port) { null }
        try {
            assertTrue(open.start())
            val plain =
                BabyMonitor(
                    TestMessages(), config("shared", "x", tls = false), timer, Wire("shared"),
                    CallHistory(TestPreferences.create()), audio, { false }, {}, port = port,
                )
            assertEquals(BabyMonitor.Probe.AVAILABLE, plain.probe(peer))
            assertEquals(BabyMonitor.Probe.OTHER_TLS, monitor.probe(peer.also { it.monitorPort = port }))
        } finally {
            open.stop()
        }
    }

    @Test
    fun aSecondStartKeepsSendingAndAStopEndsIt() {
        assertTrue(sender.start())
        assertTrue(sender.start())
        assertTrue(sender.running)
        sender.stop()
        assertFalse(sender.running)
        assertEquals(BabyMonitor.Probe.NONE, monitor.probe(peer))
    }

    companion object {
        /** 80 ms of a 440 Hz tone at [db] dBFS RMS. */
        fun frame(db: Double): ByteArray {
            val amplitude = 32768.0 * 10.0.pow(db / 20) * 1.4142
            val out = ByteArray(Wire.FRAME_BYTES)
            for (i in 0 until Wire.FRAME_BYTES / 2) {
                val v = (amplitude * sin(2 * PI * 440 * i / Wire.RATE)).roundToInt()
                out[2 * i] = v.toByte()
                out[2 * i + 1] = (v shr 8).toByte()
            }
            return out
        }
    }
}
