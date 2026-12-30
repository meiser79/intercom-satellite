package me.meiser79.intercomsatellite

import java.net.Proxy
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import javax.net.SocketFactory
import org.json.JSONObject

/**
 * The baby monitor: the phone listens to a kiosk's room through the Intercom Baby Monitor plugin,
 * beside the intercom, not as a call (docs/BabyMonitor.md). The plugin gates the room per listener,
 * so a quiet room sends nothing; this side plays what comes, keeps the link and raises the alarm
 * when the room can no longer be heard.
 */
internal class BabyMonitor(
    private val msg: Messages,
    private val config: Config,
    private val timer: ScheduledExecutorService,
    private val wire: Wire,
    private val history: CallHistory,
    private val audio: Audio,
    /** Whether an intercom call runs: it pauses the room's sound. */
    private val busy: () -> Boolean,
    private val changed: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val http: OkHttpClient = DEFAULT_CLIENT,
    private val port: Int = PORT,
    private val retryMs: Long = RETRY_MS,
    private val lostAlarmMs: Long = LOST_ALARM_MS,
    /** Sockets into the relay's tunnel while it is up, for a kiosk reached through it. */
    private val relay: () -> SocketFactory? = { null },
) {
    /** The room's sound and talking back, on the phone's audio. */
    interface Audio {
        /** 80 ms of the room, 16 kHz PCM16. */
        fun play(pcm: ByteArray)

        /** Nothing more to play for now. */
        fun stopPlaying()

        /** Starts or stops talking back; [sink] gets the microphone's frames. */
        fun talk(on: Boolean, sink: (ByteArray) -> Unit)
    }

    /** What a kiosk's plugin answered when asked. */
    /** What a kiosk's plugin answered: listening works, or why not. */
    enum class Probe { AVAILABLE, OTHER_KEY, OTHER_TLS, NONE }

    @Volatile var peer: Peer? = null
        private set

    /** When the monitor started, for its time and its entry in the history. */
    @Volatile var started = 0L
        private set

    /** Whether the link is up now. */
    @Volatile var linked = false
        private set

    /** Whether the link was ever up in this session: only then is a lost one an alarm. */
    @Volatile var everLinked = false
        private set

    /** Whether the room is heard now, by the plugin's gate. */
    @Volatile var gateOpen = false
        private set

    /** Since when the gate is open or closed. */
    @Volatile var gateSince = 0L
        private set

    /** How many times the gate opened after a long quiet: each one wakes the parents. */
    @Volatile var alerts = 0
        private set

    @Volatile var levelDb = SILENCE_DB
        private set
    @Volatile var floorDb = MIN_FLOOR_DB
        private set
    @Volatile var aboveFloorDb = DEFAULT_ABOVE_FLOOR_DB
        private set

    /** Whether the room plays continuously instead of only on a sound. */
    @Volatile var always = false
        private set

    /** Why the kiosk's microphone does not deliver, as the plugin says; empty while it does. */
    @Volatile var paused = ""
        private set

    /** Why the alarm sounds; empty while it does not. It sounds until the user stops it. */
    @Volatile var alarm = ""
        private set

    @Volatile var talking = false
        private set

    /** The level of the room as it arrives, in dBFS, for the notification and the widget. */
    @Volatile var heardDb = SILENCE_DB
        private set

    /** When the room last arrived. */
    @Volatile var heardAt = 0L
        private set

    /** When the arriving room last told the app, which shows it at most this often. */
    private var heardShown = 0L

    private var socket: WebSocket? = null
    private var generation = 0
    private var levels = false
    /** G.722 on this link, as through the relay; null for PCM. */
    private var encoder: G722.Encoder? = null
    private var decoder: G722.Decoder? = null
    private var retry: ScheduledFuture<*>? = null
    private var lostAlarm: ScheduledFuture<*>? = null

    fun running(): Boolean = peer != null

    /** Asks a kiosk whether its plugin listens, with this phone's key. Blocks for up to a few seconds. */
    fun probe(p: Peer): Probe {
        return try {
            identity(p, config.tls())
        } catch (e: Exception) {
            // A plugin set to the other encryption fails the handshake: asked the other way, it
            // answers, and is shown as such rather than as missing.
            try {
                identity(p, !config.tls())
                Probe.OTHER_TLS
            } catch (e: Exception) {
                Probe.NONE
            }
        }
    }

    /** Starts listening to [p]. */
    @Synchronized
    fun start(p: Peer) {
        if (peer != null) stop()
        peer = p
        started = clock()
        everLinked = false
        alarm = ""
        paused = ""
        alerts = 0
        always = false
        gateOpen = false
        gateSince = started
        levelDb = SILENCE_DB
        floorDb = MIN_FLOOR_DB
        val saved = config.monitorThreshold(p.id)
        aboveFloorDb = if (saved > 0) saved else DEFAULT_ABOVE_FLOOR_DB
        connect()
        changed()
    }

    /** Stops listening, as the user asked; nothing sounds. */
    @Synchronized
    fun stop() {
        val p = peer ?: return
        peer = null
        generation++
        retry?.cancel(false)
        lostAlarm?.cancel(false)
        talk(false)
        socket?.close(1000, "stopped")
        socket = null
        linked = false
        alarm = ""
        audio.stopPlaying()
        history.add(p, true, false, started, if (everLinked) started else 0, msg.get(R.string.monitor_stopped), monitor = true)
        changed()
    }

    /** The user heard the alarm. */
    @Synchronized
    fun silence() {
        if (alarm.isEmpty()) return
        alarm = ""
        changed()
    }

    /** Whether the plugin sends levels: only while the monitor's screen shows, to spare the battery. */
    @Synchronized
    fun levels(on: Boolean) {
        levels = on
        socket?.send(Wire.obj("type", "levels", "on", on).toString())
    }

    @Synchronized
    fun playAlways(on: Boolean) {
        always = on
        sendGate()
        changed()
    }

    /** Sets the threshold from a point on the meter and keeps it for this kiosk. */
    @Synchronized
    fun setThresholdShare(at: Double) {
        val db = METER_LOW_DB + at.coerceIn(0.0, 1.0) * (METER_HIGH_DB - METER_LOW_DB) - floorDb
        aboveFloorDb = db.coerceIn(MIN_ABOVE_FLOOR_DB, MAX_ABOVE_FLOOR_DB)
        peer?.let { config.setMonitorThreshold(it.id, aboveFloorDb) }
        sendGate()
    }

    fun levelShare(): Double = share(levelDb)

    fun thresholdShare(): Double = share(floorDb + aboveFloorDb)

    /** Talking back while the button is held; the plugin does not send the room meanwhile. */
    @Synchronized
    fun talk(on: Boolean) {
        val s = socket
        if (on == talking || (on && (s == null || !linked || busy()))) return
        talking = on
        if (on) {
            s!!.send(Wire.obj("type", "talk", "on", true).toString())
            audio.talk(true) { frame -> voice(frame) }
        } else {
            audio.talk(false) {}
            s?.send(Wire.obj("type", "talk", "on", false).toString())
        }
        changed()
    }

    /** One frame of the voice to the kiosk, coded as the link agreed. */
    @Synchronized
    private fun voice(frame: ByteArray) {
        val e = encoder
        socket?.send((e?.encode(frame) ?: frame).toByteString())
    }

    private fun sendGate() {
        socket?.send(Wire.obj("type", "gate", "aboveFloorDb", aboveFloorDb, "always", always).toString())
    }

    /**
     * The plugin's address. Its port comes from the gateway's kiosk list when the kiosk is in it,
     * which knows it from the plugin's announcement; else the default.
     */
    private fun identity(p: Peer, secure: Boolean): Probe {
        val quick = client(p, secure).newBuilder().callTimeout(PROBE_MS, TimeUnit.MILLISECONDS).build()
        quick.newCall(Request.Builder().url(base(p, secure) + "/babymonitor/identity").build()).execute().use { r ->
            if (r.code != 200) throw java.io.IOException("HTTP " + r.code)
            val key = JSONObject(r.body!!.string()).optString("key")
            return if (key == Wire.fingerprint(config.key())) Probe.AVAILABLE else Probe.OTHER_KEY
        }
    }

    /** With TLS as the app is set for calls, as the plugin's Encrypt is set. */
    private fun base(p: Peer, secure: Boolean = config.tls()): String =
        (if (secure) "https://" else "http://") + (if (p.host.contains(":")) "[${p.host}]" else p.host) + ":" +
            (if (p.monitorPort > 0) p.monitorPort else port)

    /** With TLS, taking the room's self-signed certificate as kiosks take each other's. */
    private val https: OkHttpClient = Tls.anyCertificate(http.newBuilder()).build()

    /** Directly at home; through the relay's tunnel for a kiosk reached there, which must be up. */
    private fun client(p: Peer, secure: Boolean = config.tls()): OkHttpClient {
        val c = if (secure) https else http
        if (!p.viaRelay) return c
        val sockets = relay() ?: throw java.io.IOException("relay not connected")
        // No proxy of the network's: the sockets go into the tunnel, and the gateway resolves names.
        return c.newBuilder().socketFactory(sockets).dns(RelayClient.NAMES).proxy(Proxy.NO_PROXY).build()
    }

    private fun connect() {
        val p = peer ?: return
        val gen = ++generation
        val url = base(p) + "/babymonitor/listen?token=" + wire.token(Wire.MONITOR, config.id())
        val client =
            try {
                client(p)
            } catch (e: java.io.IOException) {
                // Not reachable now: tried again as a broken link is.
                socket = null
                retry?.cancel(false)
                retry = schedule(retryMs) { synchronized(this) { if (peer != null && socket == null) connect() } }
                return
            }
        socket =
            client.newWebSocket(
                Request.Builder()
                    .url(url)
                    // Through the relay the room comes as G.722, a quarter of the data.
                    .apply { if (p.viaRelay) header(G722.HEADER, G722.NAME) }
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) =
                        opened(gen, response.header(G722.HEADER) == G722.NAME)

                    override fun onMessage(webSocket: WebSocket, text: String) = text(gen, text)

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = room(gen, bytes)

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        lost(gen, true)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                        lost(gen, false)
                },
            )
    }

    @Synchronized
    private fun room(gen: Int, bytes: ByteString) {
        if (gen != generation) return
        val coded = bytes.toByteArray()
        // Decoded even during a call, so G.722 keeps its state.
        val pcm = decoder?.decode(coded) ?: coded
        if (!busy()) audio.play(pcm)
        heardDb = dbfs(pcm)
        val now = clock()
        heardAt = now
        // The room's level on the notification, no faster than it can follow.
        if (now - heardShown >= HEARD_EVERY_MS) {
            heardShown = now
            changed()
        }
    }

    /** The room's level as it arrives, 0 to 1 on the meter's range; 0 while nothing arrives. */
    fun heardShare(): Double = if (clock() - heardAt > HEARD_STALE_MS) 0.0 else share(heardDb)

    @Synchronized
    private fun opened(gen: Int, g722: Boolean) {
        if (gen != generation) return
        encoder = if (g722) G722.Encoder() else null
        decoder = if (g722) G722.Decoder() else null
        linked = true
        everLinked = true
        lostAlarm?.cancel(false)
        lostAlarm = null
        sendGate()
        socket?.send(Wire.obj("type", "levels", "on", levels).toString())
        changed()
    }

    @Synchronized
    private fun text(gen: Int, text: String) {
        if (gen != generation) return
        val m =
            try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
        when (m.optString("type")) {
            "level" -> {
                levelDb = m.optDouble("db", SILENCE_DB)
                floorDb = m.optDouble("floor", MIN_FLOOR_DB)
            }
            "gate" -> gate(m.optBoolean("open"))
            "paused" -> {
                paused = m.optString("reason", "paused")
                raise(
                    msg.get(
                        if (paused == "muted") R.string.monitor_alarm_muted else R.string.monitor_alarm_paused,
                        name(),
                    )
                )
            }
            "resumed" -> paused = ""
            else -> return
        }
        changed()
    }

    private fun gate(open: Boolean) {
        if (open == gateOpen) return
        val now = clock()
        if (open && now - gateSince >= QUIET_BEFORE_ALERT_MS) alerts++
        gateOpen = open
        gateSince = now
        if (!open) audio.stopPlaying()
    }

    /**
     * The link went. The plugin closing it means it stopped (switched off, updated, the kiosk
     * restarting): the alarm sounds at once. A link that broke sounds after a while, unless it
     * came back. Either way the monitor tries again every few seconds; connecting makes no sound on
     * the kiosk.
     */
    @Synchronized
    private fun lost(gen: Int, closedByPlugin: Boolean) {
        if (gen != generation || peer == null) return
        generation++
        socket = null
        val was = linked
        linked = false
        if (talking) talk(false)
        if (gateOpen) gate(false)
        if (everLinked) {
            if (closedByPlugin) raise(msg.get(R.string.monitor_alarm_stopped, name()))
            else if (was && lostAlarm == null) {
                lostAlarm =
                    schedule(lostAlarmMs) {
                        synchronized(this) {
                            lostAlarm = null
                            if (peer != null && !linked) raise(msg.get(R.string.monitor_alarm_lost, name()))
                            changed()
                        }
                    }
            }
        }
        retry?.cancel(false)
        retry = schedule(retryMs) { synchronized(this) { if (peer != null && socket == null) connect() } }
        changed()
    }

    /** Tries again at once, as when the phone's network changed. */
    @Synchronized
    fun reconnectNow() {
        if (peer == null || linked) return
        retry?.cancel(false)
        socket?.cancel()
        socket = null
        connect()
    }

    private fun raise(reason: String) {
        if (alarm.isEmpty()) alarm = reason
    }

    private fun name(): String = peer?.let { config.display(it) } ?: msg.get(R.string.fallback_kiosk)

    private fun schedule(ms: Long, task: () -> Unit): ScheduledFuture<*>? =
        try {
            timer.schedule(task, ms, TimeUnit.MILLISECONDS)
        } catch (stopped: RejectedExecutionException) {
            null
        }

    companion object {
        /** The level of arriving sound tells the app at most this often. */
        const val HEARD_EVERY_MS = 500L

        /** Arriving sound older than this counts as none. */
        const val HEARD_STALE_MS = 1_000L

        /** The RMS level of PCM16 in dBFS. */
        fun dbfs(pcm: ByteArray): Double {
            val n = pcm.size / 2
            if (n == 0) return SILENCE_DB
            var sum = 0.0
            for (i in 0 until n) {
                val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 255)).toShort() / 32768.0
                sum += v * v
            }
            return if (sum <= 0) SILENCE_DB else maxOf(SILENCE_DB, 10 * kotlin.math.log10(sum / n))
        }

        /** The plugin's port. */
        const val PORT = 2360

        /** How long the menu waits for a kiosk's plugin to answer. */
        const val PROBE_MS = 3_000L

        /** How long a broken link may stay broken before the alarm sounds. */
        const val LOST_ALARM_MS = 20_000L

        /** How long after a lost link the monitor tries again. */
        const val RETRY_MS = 5_000L

        /** How long the room must have been quiet for a sound to alert. */
        const val QUIET_BEFORE_ALERT_MS = 30_000L

        const val DEFAULT_ABOVE_FLOOR_DB = 12.0
        const val MIN_ABOVE_FLOOR_DB = 3.0
        const val MAX_ABOVE_FLOOR_DB = 40.0
        const val SILENCE_DB = -90.0
        const val MIN_FLOOR_DB = -80.0

        /** The meter shows this range. */
        private const val METER_LOW_DB = -80.0
        private const val METER_HIGH_DB = -10.0

        private fun share(db: Double): Double =
            ((db - METER_LOW_DB) / (METER_HIGH_DB - METER_LOW_DB)).coerceIn(0.0, 1.0)

        private val DEFAULT_CLIENT: OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
    }
}
