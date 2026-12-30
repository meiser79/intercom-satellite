package me.meiser79.intercomsatellite

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.util.Log
import androidx.core.content.edit
import java.io.IOException
import java.net.URLEncoder
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

internal class Engine(
    private val context: Context?,
    val msg: Messages,
    val config: Config,
    val observer: Observer,
    suppliedAudio: AudioPipe? = null,
    suppliedVideo: VideoPipe? = null,
    suppliedMonitorAudio: BabyMonitor.Audio? = null,
) : IntercomServer.Listener {
    fun interface Observer {
        fun changed()
    }

    constructor(c: Context, config: Config, observer: Observer) : this(c, Messages(c), config, observer)

    val appVersion: String = AppInfo.versionName(context)
    val wire = Wire(config.key())
    val tls = Tls(config)
    /** The kiosks in the list, by id, or by address while one has not said its id. */
    val peers = ConcurrentHashMap<String, Peer>()

    /** The sources [peers] is computed from. */
    val kiosks = KioskList { config.id() }
    val io: ExecutorService = Executors.newFixedThreadPool(4)
    /**
     * The checks of the kiosks, apart from [io]: a check waits up to the connect timeout for a
     * kiosk that is not there, and a call must not wait behind it.
     */
    val checks: ExecutorService = Executors.newFixedThreadPool(4)
    val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    val diagnostics = CallDiagnostics()
    val history = CallHistory(config.prefs)
    @Volatile var state = CallState.IDLE
    @Volatile var detail = ""
    @Volatile var callId = ""
    @Volatile var peer: Peer? = null

    /** The last call that rang here and was not taken, counted so each one is reported once. */
    @Volatile var missedPeer: Peer? = null
    @Volatile var missed = 0
    @Volatile var outgoing = false

    /** Whether the kiosk of an outgoing call has said it rings, for the ringback tone. */
    @Volatile var kioskRings = false
    @Volatile var broadcast = false
    @Volatile var sending = false
    @Volatile var handsFree = false
    @Volatile var speaker = false

    /** Whether the loudspeaker was switched on the call screen in this call; a picture leaves it then. */
    @Volatile private var speakerChosen = false
    @Volatile var running = false

    /**
     * Whether a headset, car or watch took the call, through Telecom: it runs hands-free, as
     * Telecom's mute says, and keeps the route Telecom chose.
     */
    @Volatile var answeredRemotely = false
    @Volatile var telecomMuted = false
    @Volatile var endedLocally = false

    /** Whether the other side takes video, this side's camera sends and the other side's does. */
    @Volatile var peerVideo = false
    @Volatile var cameraOn = false
    @Volatile var farCamera = false

    /** When the last video frame arrived, to tell a stalled picture from a slow one. */
    @Volatile var lastFarFrame = 0L

    /**
     * Whether the kiosk of the call takes it back after the phone's network changed: the phone
     * then sends resume from its new path and opens the call's sockets again.
     */
    @Volatile var resumable = false

    /** Whether the voice link of the call is gone and the phone is bringing it back. */
    @Volatile var reconnecting = false

    /** The call whose resume is under way, so only one runs at a time. */
    private var resuming = ""
    @Volatile private var videoLink: VideoLink? = null
    private var videoRetry: ScheduledFuture<*>? = null
    @Volatile var since = 0L
    @Volatile var link: IntercomServer.Link? = null
    val announcementLinks = ConcurrentHashMap<String, IntercomServer.Link>()
    val announcementPeers = ConcurrentHashMap<String, Peer>()
    private val announcementNames = LinkedHashMap<String, String?>()
    private val announcementStates = LinkedHashMap<String, String>()
    @Volatile var announcementTitle: String = msg.get(R.string.announce_title_all)
    @Volatile var started = 0L
    private var plain: IntercomServer? = null
    private var encrypted: IntercomServer? = null
    private var timeout: ScheduledFuture<*>? = null
    private var discovery: Discovery? = null

    /** The tunnel through Home Assistant to the gateway, while it is switched on. */
    @Volatile var relay: RelayClient? = null

    /** How many kiosks the relay brings, as the list counts them. */
    @Volatile var relayKiosks = 0

    /** Whether the app's window is on screen; kiosks behind the relay are checked only then. */
    @Volatile private var visible = false

    /** The gateway's kiosk list as last checked; a new one checks its kiosks again. */
    private var relayListChecked = ""
    private var incomingWake: PowerManager.WakeLock? = null

    val audio: AudioPipe =
        suppliedAudio
            ?: AudioPipe(
                context!!,
                object : AudioPipe.Sink {
                    override fun frame(bytes: ByteArray) {
                        if (!sending) return
                        if (state == CallState.BROADCASTING) {
                            for (l in announcementLinks.values) l.bytes(bytes)
                        } else {
                            link?.bytes(bytes)
                        }
                    }

                    override fun failed(message: String) {
                        diagnostics.event(message)
                        io.execute { finish(message, true) }
                    }

                    override fun routed() {
                        changed()
                    }
                },
            )

    val video: VideoPipe =
        suppliedVideo
            ?: VideoPipe(
                context,
                object : VideoPipe.Sink {
                    override fun frame(frame: ByteArray) {
                        val l = videoLink
                        if (l != null && cameraOn) l.sendFrame(frame)
                    }

                    override fun requestKey() {
                        videoLink?.send(Wire.obj("type", "key"))
                    }

                    override fun failed(message: String) {
                        diagnostics.event("Camera stopped: $message")
                        io.execute { camera(false) }
                    }

                    override fun changed() {
                        this@Engine.changed()
                    }
                },
            )

    /** The baby monitor, beside the intercom (docs/BabyMonitor.md). */
    val monitor =
        BabyMonitor(
            msg,
            config,
            timer,
            wire,
            history,
            suppliedMonitorAudio ?: MonitorAudio(context),
            { active() },
            { changed() },
            relay = { tls.relay },
            local = { localNetwork() },
        )

    /** This phone as the baby monitor in a room, sending to other phones and kiosks at home. */
    val sender =
        MonitorSender(context, config, wire, { changed() }, sending = { on, secure -> relay?.monitor(on, secure) })

    init {
        diagnostics.setVersion(appVersion)
        audio.diagnostics(diagnostics)
    }

    fun start() {
        try {
            val p = IntercomServer(2324, this, false, config.tls())
            plain = p
            p.start(45000, true)
            if (config.tls()) {
                val e = IntercomServer(2325, this, true, true)
                encrypted = e
                e.makeSecure(tls.server(), null)
                e.start(45000, true)
            }
            running = true
            val saved = JSONArray(config.prefs.getString("peers", "[]"))
            for (i in 0 until saved.length()) {
                val j = saved.getJSONObject(i)
                kiosks.addManual(Endpoint(j.getString("host"), j.getInt("port"), j.optBoolean("tls")))
            }
            reconcile()
            discovery = Discovery(context!!, this).also { it.start() }
            startRelay()
            timer.scheduleWithFixedDelay(
                { tick(localNetwork()) },
                1,
                20,
                TimeUnit.SECONDS,
            )
            timer.scheduleWithFixedDelay(
                {
                    // mDNS finds nothing on mobile data alone.
                    val d = discovery
                    if (d != null && localNetwork()) d.again()
                },
                60,
                60,
                TimeUnit.SECONDS,
            )
            timer.scheduleWithFixedDelay(
                {
                    link?.ping()
                    for (other in announcementLinks.values) other.ping()
                },
                15,
                15,
                TimeUnit.SECONDS,
            )
            changed()
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun changed() {
        observer.changed()
        // The room listened to may be reached another way now; not under this thread's locks.
        if (monitor.peer != null)
            try {
                timer.execute { monitor.follow(monitorPeer()) }
            } catch (ignored: java.util.concurrent.RejectedExecutionException) {
            }
    }

    /** Where the room listened to is now (MonitorRooms.where). */
    private fun monitorPeer(): Peer? = MonitorRooms.where(peers.values, monitor.peer?.id, monitor.linked)

    /** The baby monitors announced on the network, which kiosks reached directly have by name. */
    private val monitorRooms = MonitorRooms()

    /** mDNS resolved a baby monitor's service. */
    fun monitorFound(service: String, name: String, host: String, port: Int) {
        Log.i(BabyMonitor.TAG, "announced: $name at $host:$port ($service)")
        monitorRooms.put(service, name, host, port)
        monitorPorts()
        changed()
    }

    /** Android no longer sees a baby monitor's service on the network. */
    fun monitorLost(service: String) {
        if (!monitorRooms.lost(service)) return
        Log.i(BabyMonitor.TAG, "announcement gone: $service")
        monitorPorts()
        changed()
    }

    /** The baby monitor's port by kiosk id, from the gateway's list through the relay. */
    @Volatile private var relayMonitors: Map<String, Int> = emptyMap()

    private fun monitorPorts() {
        for (p in peers.values) {
            val port = if (p.viaRelay) relayMonitors[p.id] ?: 0 else monitorRooms.port(p.name, p.host)
            if (port == p.monitorPort) continue
            Log.i(BabyMonitor.TAG, "${p.name} at ${p.host}" + (if (p.viaRelay) " via relay" else "") + ": baby monitor port $port")
            p.monitorPort = port
            // Whether it has a baby monitor there is asked at once, not with the next check.
            if (!p.viaRelay) checks.execute { probe(p) }
        }
    }

    fun active(): Boolean = state != CallState.IDLE

    fun port(): Int = if (config.tls()) 2325 else 2324

    /**
     * This phone as the asking kiosk should see it: in quiet hours that let some kiosks through,
     * those see it ready and the others in do not disturb, as their calls would be answered. A
     * kiosk is known by its address on the network, or through the relay by what the gateway says
     * of the connection; an unknown asker sees do not disturb unless the quiet hours let every
     * kiosk through.
     */
    override fun identity(host: String?, port: Int): JSONObject {
        val kiosk = kioskAt(host, port)
        return Wire.obj(
            "id", config.id(),
            "name", config.name(),
            "version", appVersion,
            "enabled", running && config.key().isNotEmpty(),
            "key", Wire.fingerprint(config.key()),
            "dnd", if (kiosk.isEmpty()) config.advertisedDnd() else config.blocks(kiosk),
            "video", videoEnabled(),
            "endpoint", Wire.obj("port", if (relayPort() > 0) relayPort() else port(), "tls", config.tls()),
        )
    }

    /** The id of the kiosk at this address, through the relay by its port; empty when unknown. */
    fun kioskAt(host: String?, port: Int): String {
        if (host.isNullOrEmpty()) return ""
        var at: String = host
        if (loopback(at)) {
            at = relay?.sourceOf(port) ?: ""
            if (at.isEmpty()) return ""
        }
        for (p in peers.values)
            if (p.id.isNotEmpty() && (at == p.host || at == p.direct?.host || at == p.relayed?.host))
                return p.id
        return ""
    }

    /** The port the gateway announces this phone at while the tunnel is up, else 0. */
    fun relayPort(): Int = relay?.port() ?: 0

    /** This phone as a kiosk should reach it: through the relay, the gateway's port P. */
    private fun self(target: Peer?): JSONObject {
        val relayPort = if (target != null && target.viaRelay) relayPort() else 0
        return Wire.obj(
            "id", config.id(),
            "name", config.name(),
            "address", Discovery.localIp(),
            "port", if (relayPort > 0) relayPort else port(),
            "version", appVersion,
            "tls", config.tls(),
            "reconnects", target != null && target.resume,
        )
    }

    /** mDNS resolved a kiosk's service; it is asked at once, directly. */
    fun found(service: String, p: Peer) {
        val at = Endpoint(p.host, p.port, p.tls)
        monitor.peer?.let { m ->
            if (p.id == m.id || p.name.equals(m.name, true))
                Log.i(BabyMonitor.TAG, "the room's kiosk announced: ${p.name} at ${p.host}:${p.port} ($service)")
        }
        kiosks.found(service, Sighting(p.id, p.name, at), System.currentTimeMillis())
        reconcile()
        peers.values.firstOrNull { it.direct == at }?.let { k -> checks.execute { check(k, true, false) } }
    }

    /** Android no longer sees a kiosk's service on the network. */
    fun lost(service: String) {
        kiosks.lost(service)
        reconcile()
    }

    fun add(address: String) {
        val url = (if (address.contains("://")) address else "http://$address").toHttpUrlOrNull()
        if (url == null ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            url.encodedPath != "/" ||
            url.query != null
        ) throw Exception(msg.get(R.string.error_address_invalid))
        var port = url.port
        if (port == 80 || port == 443) port = 2324
        kiosks.addManual(Endpoint(url.host, port, url.isHttps))
        savePeers()
        reconcile()
    }

    fun remove(p: Peer) {
        kiosks.removeManual(p)
        savePeers()
        reconcile()
    }

    fun savePeers() {
        val a = JSONArray()
        for (e in kiosks.manualList()) a.put(Wire.obj("host", e.host, "port", e.port, "tls", e.tls))
        config.prefs.edit { putString("peers", a.toString()) }
    }

    /**
     * Brings the list in line with its sources; new kiosks are checked. The only place that adds
     * kiosks to the list or takes them out.
     */
    fun reconcile() {
        val before = shown()
        val added = kiosks.reconcile(peers)
        val count = kiosks.relayCount()
        val moved = count != relayKiosks || shown() != before
        relayKiosks = count
        monitorPorts()
        for (p in added) checks.execute { probe(p) }
        if (moved) changed()
    }

    /** What the list shows of where its kiosks are, to tell whether reconciling changed it. */
    private fun shown(): String =
        peers.entries.sortedBy { it.key }.joinToString { (k, p) -> "$k=${p.host}${p.viaRelay}" }

    fun refresh() {
        if (!running) return
        for (p in peers.values) checks.execute { probe(p) }
    }

    /**
     * The regular check, every 20 seconds, kept cheap for the battery away from home. Kiosks behind
     * the relay are checked only while the app is on screen: each check goes through the tunnel
     * over mobile data, and the gateway tells of new and gone kiosks by itself. Without a local
     * network (mobile data alone) the kiosks reached directly are not tried at all, only shown as
     * unreachable, which also lets the relay take over at once.
     *
     * @param local whether the phone is on a local network: Wi-Fi, Ethernet or a VPN
     */
    fun tick(local: Boolean) {
        tick(local, visible)
    }

    /**
     * @param visible whether the kiosks reached through the relay are checked too
     * @param tunnel whether the relay may be tried at all; not right after a change of network,
     *   whose tunnel is most likely gone with it
     */
    private fun tick(local: Boolean, visible: Boolean, tunnel: Boolean = true) {
        if (!running) return
        reconcile()
        var gone = false
        // On a local network the kiosks from the relay are asked directly now and then too: the
        // phone may be home without a change of network telling it, e.g. when the tunnel came up
        // on mobile data just before the Wi-Fi took over.
        val now = System.currentTimeMillis()
        val due = local && now - askedDirect >= DIRECT_EVERY_MS
        if (due) {
            askedDirect = now
            // A kiosk dropped as unreachable, e.g. while it restarted, comes back without a new
            // announcement, which Android would not report again; asking for it brings it back.
            discovery?.again()
        }
        val up = tunnel && relayUp()
        for (p in peers.values) {
            val direct = local && p.direct != null && (!p.viaRelay || due)
            // Through the tunnel: a kiosk reached there while on screen, and one reached directly
            // so far when it does not answer there.
            val relayed = up && p.relayed != null && (visible || !p.viaRelay)
            if (!local && !p.viaRelay && (p.ready || p.status != Peer.Status.UNREACHABLE)) {
                // Not under the peer's lock: a check still running holds it, and this runs on the
                // timer that also ends calls.
                p.ready = false
                p.status = Peer.Status.UNREACHABLE
                gone = true
            }
            // A kiosk reached through the relay is asked directly on its own, as asking through the
            // relay first would answer and end the check.
            if (p.viaRelay && direct) checks.execute { check(p, true, false) }
            else if (direct || relayed) checks.execute { check(p, direct, relayed) }
        }
        // A paused relay comes back too when no kiosk is left to turn unreachable: started at
        // home, it paused before the gateway named any, and leaving the Wi-Fi took the kiosks
        // mDNS found out of the list.
        if (gone || relay?.state() == RelayClient.State.PAUSED) updateRelayMode()
        if (gone) changed()
    }

    /**
     * The phone's default network changed, e.g. it left the Wi-Fi: the kiosks at home are tried at
     * once or shown as unreachable, and the relay comes back on the new network. On a Wi-Fi the
     * kiosks from the relay are first asked directly; back home one answers, the relay pauses, and
     * the tunnel does not come up again only to go down at once. Otherwise it reconnects after
     * [SETTLE_MS].
     */
    fun networkChanged() {
        monitor.networkChanged()
        networkChanged(System.currentTimeMillis())
    }

    /** @param at when the network changed; a change caught up after a call keeps its time */
    private fun networkChanged(at: Long) {
        if (!running) return
        try {
            // After the check below, which shows the kiosks at home unreachable on mobile data.
            timer.execute { timer.execute { moveCall() } }
            reconnectLater?.cancel(false)
            reconnectLater =
                timer.schedule(
                    {
                        val r = relay ?: return@schedule
                        // A call keeps its path, e.g. the tunnel over mobile data, which Android
                        // keeps up next to the Wi-Fi; after it, all is caught up.
                        if (active()) {
                            heldNetwork = true
                            heldNetworkAt = at
                        }
                        // A tunnel opened since, e.g. for a call that moved into it, runs on the
                        // new network already. Back home, with a kiosk that answers directly, the
                        // relay pauses in place of a new tunnel that would go down at once.
                        else if (!r.upSince(at)) {
                            if (atHome(peers.values)) updateRelayMode()
                            else r.reconnect()
                        }
                    },
                    SETTLE_MS,
                    TimeUnit.MILLISECONDS,
                )
            timer.execute {
                val local = localNetwork()
                // The kiosks from the relay are asked directly too, but not through the old tunnel,
                // which is most likely gone with the network.
                askedDirect = 0
                tick(local, false, false)
            }
        } catch (stopped: RejectedExecutionException) {
        }
    }

    /**
     * Asks the kiosks from the relay directly, one after the other, on a local network; from the
     * keepalive alarm, so a sleeping phone notices it is home too. The regular check does the same
     * for a phone that is awake.
     */
    fun checkRelayedDirect() {
        checkRelayedDirect(localNetwork())
    }

    /** @param local whether the phone is on a local network: Wi-Fi, Ethernet or a VPN */
    fun checkRelayedDirect(local: Boolean) {
        if (!running || !local) return
        askedDirect = System.currentTimeMillis()
        for (p in peers.values) if (p.viaRelay && p.direct != null) check(p, true, false, true)
    }

    @Volatile private var askedDirect = 0L

    /**
     * A change of network, or the relay's pause at home, waits for the end of the call: either
     * would cut the tunnel the call may run through.
     */
    @Volatile private var heldNetwork = false
    @Volatile private var heldPause = false

    /** When the change of network the call held happened. */
    @Volatile private var heldNetworkAt = 0L

    /** Does what waited for the end of the call. */
    private fun afterCall() {
        val network = heldNetwork
        val pause = heldPause
        if (!network && !pause) return
        try {
            timer.schedule(
                {
                    if (active()) return@schedule // the next call holds it again
                    heldNetwork = false
                    heldPause = false
                    if (network) networkChanged(heldNetworkAt) else updateRelayMode()
                },
                AFTER_CALL_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (stopped: RejectedExecutionException) {
        }
    }

    @Volatile private var reconnectLater: ScheduledFuture<*>? = null

    /** The app's window came on screen or went away; on screen, every kiosk is checked now. */
    fun setVisible(on: Boolean) {
        visible = on
        if (on) refresh()
    }

    /** A kiosk asked too often answers 429: it is there, the check comes again shortly. */
    class Busy : Exception("HTTP 429")

    /** Whether the relay's tunnel is up, so kiosks can be reached through it. */
    private fun relayUp(): Boolean = relay?.state() == RelayClient.State.CONNECTED

    /** Checks a kiosk on every path there is now: directly on a local network, and the relay. */
    fun probe(p: Peer?) {
        check(p, localNetwork(), relayUp())
    }

    /**
     * Checks a kiosk on its paths, the one it is reached on first, as far as allowed.
     * The first that answers as this kiosk becomes its path and sets its status; when none does
     * and its path was among them, it is unreachable, else it stays as it was. A check never
     * takes a kiosk out of the list: an address mDNS found that stays silent only leaves that
     * source, and the kiosk stays as long as another one names it.
     *
     * @param force whether to ask even right after the last check, such as after a 429
     */
    fun check(p: Peer?, direct: Boolean, relayed: Boolean, force: Boolean = false) {
        if (p == null || !running) return
        var busy = false
        var sources = false
        synchronized(p) {
            val paths = ArrayList<Endpoint>()
            val d = p.direct
            val r = p.relayed
            if (direct && d != null) paths.add(d)
            // Its path first: a kiosk reached through the relay is not held up by its address at
            // home, which stays silent elsewhere until the connection times out.
            if (relayed && r != null) paths.add(if (p.viaRelay) 0 else paths.size, r)
            // A kiosk no source gives a path for is asked where it is.
            if (d == null && r == null) paths.add(p.path())
            if (paths.isEmpty()) return
            val now = System.currentTimeMillis()
            if (!force && now - p.checked < 1500) return
            p.checked = now
            val path = p.path()
            for (at in paths) {
                when (ask(p, at)) {
                    Answer.YES -> {
                        p.answered = now
                        if (!at.relay) sources = kiosks.direct(at, true, now, STALE_MS) or sources
                        if (kiosks.answered(at, p.id)) sources = true
                        break
                    }
                    Answer.BUSY -> {
                        // Kiosks answer one identity request a second from an address: another
                        // check was just before this one. The kiosk keeps what it showed and is
                        // asked once more after a moment; after a second 429 the next regular
                        // check tells.
                        busy = !force
                        break
                    }
                    Answer.SELF -> {
                        sources = kiosks.answered(at, config.id())
                        break
                    }
                    Answer.NO -> {
                        // The kiosk may be announced elsewhere now under the same name, such as by
                        // the gateway once it left home or by itself back home: Android does not
                        // report a name again, so it is resolved again at once, not with the
                        // minute's round.
                        if (!at.relay) for (service in kiosks.servicesAt(at)) discovery?.again(service)
                        if (!at.relay) sources = kiosks.direct(at, false, now, STALE_MS) or sources
                        if (at == path) {
                            p.status = Peer.Status.UNREACHABLE
                            p.ready = false
                        }
                    }
                }
            }
        }
        if (!busy) {
            // The baby monitor's plugin is asked where the kiosk was reached: at home, where a
            // kiosk without it refuses at once, or through the relay when the gateway heard it.
            // A check that did not ask the kiosk's way, such as one directly for a kiosk on the
            // relay, keeps what the plugin answered last.
            when {
                p.id.isEmpty() || p.status == Peer.Status.UNREACHABLE -> p.babyMonitor = BabyMonitor.Probe.NONE
                p.viaRelay && relayed ->
                    p.babyMonitor = if (p.monitorPort > 0) monitor.probe(p) else BabyMonitor.Probe.NONE
                !p.viaRelay && direct -> p.babyMonitor = monitor.probe(p)
            }
        }
        if (sources) reconcile()
        if (busy) {
            try {
                timer.schedule(
                    { checks.execute { check(p, direct, relayed, true) } },
                    BUSY_RETRY_MS,
                    TimeUnit.MILLISECONDS,
                )
            } catch (ignored: RejectedExecutionException) {
                // Stopping.
            }
            return
        }
        updateRelayMode()
        changed()
    }

    private enum class Answer {
        /** It answered as this kiosk, and is reached there now. */
        YES,

        /** It said to ask again in a moment. */
        BUSY,

        /** This phone answered: an address added by hand that leads here. */
        SELF,

        /** Nothing answered, or another device did. */
        NO,
    }

    /**
     * Asks the kiosk at [at] who it is; when it is this kiosk, [at] becomes its path and its
     * status is set from the answer. Ready stays as it was while the check runs, so the list
     * doesn't flicker offline. Called under the kiosk's lock.
     */
    private fun ask(p: Peer, at: Endpoint): Answer {
        val probe = Peer(at.host, at.port, at.tls).also { it.viaRelay = at.relay }
        try {
            val j = get(probe, true, "/api/intercom/identity")
            val id = j.getString("id")
            if (id == config.id()) return Answer.SELF
            // Another device at the address, such as after the kiosk moved: not this kiosk.
            if (p.id.isNotEmpty() && p.id != id) return Answer.NO
            if (p.viaRelay != at.relay) {
                val how = if (at.relay) "through the relay" else "directly"
                Log.i("IntercomRelay", "relay: " + p.name + " answers " + how)
                diagnostics.event("A kiosk answers $how now")
            }
            p.use(at)
            p.id = id
            p.name = j.optString("name", "")
            p.version = j.optString("version")
            p.video = j.optBoolean("video")
            p.resume = j.optBoolean("resume")
            val endpoint = j.optJSONObject("endpoint")
            p.port = endpoint?.getInt("port") ?: p.adminPort
            p.tls = endpoint?.getBoolean("tls") ?: p.adminTls
            if (p.port < 1 || p.port > 65535) throw Exception("Invalid port")
            var ready = false
            if (!j.optBoolean("enabled")) p.status = Peer.Status.OFF
            else if (Wire.fingerprint(config.key()) != j.optString("key"))
                p.status = Peer.Status.KEY_MISMATCH
            else if (p.tls != config.tls()) p.status = Peer.Status.TLS_MISMATCH
            else if (j.optBoolean("dnd")) p.status = Peer.Status.DND
            else {
                p.status = Peer.Status.READY
                ready = true
                // Widgets show the kiosk's name and, if it does video, a video button.
                if (config.remember(p) && context != null) KioskWidget.refreshAll(context)
            }
            p.ready = ready
            return Answer.YES
        } catch (b: Busy) {
            return Answer.BUSY
        } catch (e: Exception) {
            return Answer.NO
        }
    }

    /**
     * At home, with a kiosk answering directly, the tunnel pauses: the gateway then says goodbye
     * for this phone and the phone's own announcement stands alone. Away, it comes back. During a
     * call the pause waits for its end.
     */
    fun updateRelayMode() {
        val r = relay ?: return
        val home = atHome(peers.values)
        if (home && active() && r.state() != RelayClient.State.PAUSED) {
            heldPause = true
            return
        }
        r.setPaused(home)
    }

    /**
     * The relay changed: a new state or a new list from the gateway. Its list is kept while the
     * tunnel is down or paused, so its kiosks stay listed, unreachable; it goes only with the
     * relay. A new tunnel or a changed list checks its kiosks once, in place of the regular check
     * that skips them while the app is not on screen.
     */
    private fun relayChanged() {
        val r = relay
        val up = r != null && r.state() == RelayClient.State.CONNECTED
        var list = ""
        if (up) {
            val kiosks = r!!.kiosks()
            list = kiosks.toString()
            val named = ArrayList<Sighting>()
            for (i in 0 until kiosks.length()) {
                val k = kiosks.optJSONObject(i)
                if (k == null || k.optString("address").isEmpty()) continue
                val at = Endpoint(k.optString("address"), k.optInt("port", 2324), k.optBoolean("tls"))
                named.add(Sighting(k.optString("id"), k.optString("name"), at))
            }
            this.kiosks.relayList(named)
        } else if (r == null) this.kiosks.relayList(emptyList())
        reconcile()
        // The baby monitor's port, which the gateway heard the plugin announce.
        val monitors = HashMap<String, Int>()
        if (up) {
            val kiosks = r!!.kiosks()
            for (i in 0 until kiosks.length()) {
                val k = kiosks.optJSONObject(i) ?: continue
                if (k.optString("id").isNotEmpty()) monitors[k.optString("id")] = k.optInt("babymonitor")
            }
        }
        relayMonitors = monitors
        monitorPorts()
        if (list != relayListChecked) {
            relayListChecked = list
            if (up)
                for (p in peers.values)
                    if (p.relayed != null && (p.viaRelay || !p.ready)) checks.execute { probe(p) }
        }
    }

    /** Where to reach a kiosk whose call came through the tunnel, from 127.0.0.1. */
    private fun relayAddress(from: JSONObject): String {
        val kiosks = relay?.kiosks() ?: JSONArray()
        for (i in 0 until kiosks.length()) {
            val k = kiosks.optJSONObject(i)
            if (k != null && from.optString("id").isNotEmpty() && from.optString("id") == k.optString("id"))
                return k.optString("address")
        }
        return from.optString("address")
    }

    private fun get(p: Peer, admin: Boolean, path: String): JSONObject {
        val client = tls.client(p, admin)
        try {
            client.newCall(Request.Builder().url(p.base(admin) + path).build()).execute().use { r ->
                if (r.code == 429) throw Busy()
                if (r.code != 200) throw Exception("HTTP " + r.code)
                return JSONObject(r.body!!.string())
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun post(p: Peer, path: String, body: JSONObject, id: String): JSONObject {
        val (code, text) = request(p, path, body, id)
        if (code == 403) return Wire.obj("status", "key")
        if (code < 200 || code > 299) throw Refused(code)
        return JSONObject(text)
    }

    /** Posts to a kiosk with a token for the call; returns the HTTP code and the body. */
    private fun request(p: Peer, path: String, body: JSONObject, id: String): Pair<Int, String> {
        if (p.tls != config.tls()) throw Exception("TLS setting mismatch")
        val client = tls.client(p, false)
        try {
            client
                .newCall(
                    Request.Builder()
                        .url(p.base(false) + path)
                        .header("Authorization", "Bearer " + wire.token(id, config.id()))
                        .post(body.toString().toRequestBody(JSON))
                        .build()
                )
                .execute()
                .use { r ->
                    diagnostics.event("Call request answered (HTTP " + r.code + ")")
                    return Pair(r.code, r.body!!.string())
                }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    /** Whether calls here carry video at all. */
    fun videoEnabled(): Boolean = config.video()

    /** Whether this device can send video, not only show it. */
    fun cameraReady(): Boolean = videoEnabled() && video.hasCamera()

    @Synchronized
    fun call(target: Peer) {
        call(target, false)
    }

    /** Calls a kiosk; with [withCamera] the camera goes on once the kiosk rings. */
    @Synchronized
    fun call(target: Peer, withCamera: Boolean) {
        if (!running || active() || !target.ready) return
        resetVideo()
        val camera = withCamera && target.video && cameraReady()
        diagnostics.clear()
        diagnostics.event("Outgoing call")
        callId = UUID.randomUUID().toString()
        peer = target
        resumable = target.resume
        outgoing = true
        broadcast = false
        since = 0
        started = System.currentTimeMillis()
        handsFree = false
        sending = false
        // The loudspeaker default holds from the ringback on; the call screen can change it.
        speaker = config.speakerDefault() && !audio.headsetConnected()
        speakerChosen = false
        audio.speaker(speaker)
        state = CallState.CALLING
        kioskRings = false
        detail = ""
        val id = callId
        arm(id, 65000, msg.get(R.string.err_no_accept))
        changed()
        io.execute { invite(target, id, camera) }
    }

    /**
     * Invites the kiosk. Through the relay while its tunnel comes up again, as after a change of
     * network, the invitation waits for the tunnel instead of failing at once and goes out as it is
     * up ([sendWaitingCall]); the call's own timeout ends it should the tunnel not come.
     *
     * @param other whether the call took the kiosk's other path already, after the first failed
     */
    private fun invite(target: Peer, id: String, camera: Boolean, other: Boolean = false) {
        val r = relay
        if (target.viaRelay && r != null && r.state() != RelayClient.State.CONNECTED) {
            synchronized(this) {
                if (id != callId || state != CallState.CALLING) return
                waitingCall = Runnable { invite(target, id, camera, other) }
            }
            diagnostics.event("Waiting for the relay")
            // Paused at home, the relay comes back at once; during the call it does not pause
            // again.
            r.setPaused(false)
            r.retrySoon()
            // Up meanwhile, before the call waited: it goes now.
            if (r.state() == RelayClient.State.CONNECTED) takeWaitingCall()?.run()
            return
        }
        try {
            val body = Wire.obj("call", id, "kind", "call", "from", self(target))
            if (videoEnabled()) body.put("video", Wire.obj("camera", camera))
            val r = post(target, "/api/intercom/call", body, id)
            val status = r.optString("status")
            diagnostics.event("Invitation answered: " + reasonForDiagnostics(status))
            if (status != "ringing" && status != "auto") endIf(id, reason(status), false)
            else {
                if (status == "ringing") kioskRings(id)
                ringingWithVideo(target, id, r.optBoolean("video"), camera)
            }
        } catch (e: Exception) {
            diagnostics.error("Sending call", e)
            // The path the list had is gone, as after leaving home: the call takes the other.
            if (!other && e is IOException && e !is Refused && otherPath(target)) {
                diagnostics.event("Trying " + (if (target.viaRelay) "the relay" else "directly"))
                return invite(target, id, camera, true)
            }
            endIf(id, msg.get(R.string.err_peer_unreachable), false)
        }
    }

    /**
     * Moves a kiosk that did not answer on its path to the other one, the relay or its address
     * on a local network; false when there is none. Unreachable until a check or the call
     * reaches it there, which also lets the relay take over at home after the call.
     */
    private fun otherPath(p: Peer): Boolean {
        synchronized(p) {
            val at = if (p.viaRelay) p.direct?.takeIf { localNetwork() } else p.relayed?.takeIf { relay != null }
            if (at == null) return false
            p.use(at)
            p.ready = false
            p.status = Peer.Status.UNREACHABLE
        }
        changed()
        // Through a tunnel that is up already, the list shows it ready again before the call
        // rings; a tunnel yet to come checks it as it is up.
        try {
            checks.execute { probe(p) }
        } catch (stopped: RejectedExecutionException) {
        }
        return true
    }

    /** A kiosk answered a request with an HTTP error: it was reached, the path is fine. */
    private class Refused(code: Int) : IOException("HTTP $code")

    /** The invitation of a call made while the relay's tunnel was down, until it is up. */
    private var waitingCall: Runnable? = null

    @Synchronized
    private fun takeWaitingCall(): Runnable? = waitingCall.also { waitingCall = null }

    /** The relay changed: a call that waits for its tunnel goes out once it is up. */
    fun sendWaitingCall() {
        if (relay?.state() != RelayClient.State.CONNECTED) return
        val call = takeWaitingCall() ?: return
        diagnostics.event("Relay connected")
        io.execute(call)
    }

    @Synchronized
    private fun kioskRings(id: String) {
        if (id != callId || state != CallState.CALLING) return
        kioskRings = true
        changed()
    }

    /** The kiosk rings; when both take video the caller opens the video socket. */
    @Synchronized
    private fun ringingWithVideo(target: Peer, id: String, offered: Boolean, camera: Boolean) {
        if (id != callId || !videoLive()) return
        peerVideo = videoEnabled() && offered
        if (!peerVideo) return
        diagnostics.event("Kiosk takes video")
        if (camera) camera(true)
        io.execute { connectVideo(target, id) }
    }

    @Synchronized
    fun announce() {
        announce(null, msg.get(R.string.announce_title_all))
    }

    @Synchronized
    fun announce(selected: Set<String>?, title: String) {
        if (!running || active()) return
        if (selected != null && (selected.isEmpty() || selected.size > RoomGroups.MAX_MEMBERS)) {
            detail = msg.get(R.string.toast_select_1_32)
            changed()
            return
        }
        val available = TreeMap<String, Peer>()
        for (p in peers.values)
            if (p.id.isNotEmpty() && (selected == null || p.id in selected)) {
                val previous = available[p.id]
                if (previous == null || !previous.ready && p.ready) available[p.id] = p
            }
        announcementNames.clear()
        announcementStates.clear()
        val ids: Collection<String> = if (selected == null) available.keys else TreeSet(selected)
        val targets = ArrayList<Peer>()
        for (id in ids) {
            val p = available[id]
            if (selected == null && (p == null || !p.ready || targets.size >= RoomGroups.MAX_MEMBERS))
                continue
            // Nullable: settings mocked in the tests give no name.
            var name: String? = if (p == null) config.peerName(id) else config.display(p)
            if (name.isNullOrEmpty()) name = if (p == null) config.unknownKiosk() else p.name
            announcementNames[id] = name
            if (p != null && p.ready) {
                targets.add(p)
                announcementStates[id] = msg.get(R.string.ann_connecting)
            } else
                announcementStates[id] =
                    if (p == null) msg.get(R.string.ann_not_found) else msg.get(p.status.label)
        }
        if (targets.isEmpty()) {
            detail = msg.get(R.string.err_no_selected_reachable)
            changed()
            return
        }
        diagnostics.clear()
        diagnostics.event("Announcement to " + targets.size + " kiosks")
        callId = UUID.randomUUID().toString()
        peer = null
        resumable = false
        outgoing = true
        broadcast = true
        since = 0
        started = System.currentTimeMillis()
        speaker = false
        speakerChosen = false
        audio.speaker(false)
        handsFree = false
        sending = false
        state = CallState.BROADCASTING
        announcementTitle = title
        updateAnnouncementDetail()
        val id = callId
        arm(id, 12000, msg.get(R.string.err_no_kiosk_connected))
        changed()
        for (target in targets)
            io.execute {
                try {
                    val reply =
                        post(
                            target,
                            "/api/intercom/call",
                            Wire.obj("call", id, "kind", "broadcast", "from", self(target)),
                            id,
                        )
                    if (reply.optString("status") == "listening") {
                        synchronized(this) {
                            if (id == callId && state == CallState.BROADCASTING) {
                                announcementPeers[target.id] = target
                                connectAnnouncement(target, id)
                            } else notifyAnnouncementEnd(target, id)
                        }
                    } else announcementFailed(id, target, reason(reply.optString("status")))
                } catch (e: Exception) {
                    announcementFailed(id, target, msg.get(R.string.peer_unreachable))
                }
            }
    }

    private fun updateAnnouncementDetail() {
        val text =
            StringBuilder(
                msg.plural(
                    R.plurals.ann_progress,
                    announcementNames.size,
                    announcementLinks.size,
                    announcementNames.size,
                )
            )
        for (id in announcementNames.keys)
            text.append("\n").append(announcementNames[id]).append(" · ").append(announcementStates[id])
        detail = text.toString()
    }

    @Synchronized
    private fun announcementFailed(id: String, target: Peer, status: String) {
        if (id != callId || state != CallState.BROADCASTING) return
        announcementPeers.remove(target.id)
        announcementStates[target.id] = status
        updateAnnouncementDetail()
        changed()
        val pending = announcementStates.containsValue(msg.get(R.string.ann_connecting))
        if (announcementLinks.isEmpty() && !pending) {
            val recipients = detail
            finish(msg.get(R.string.err_no_more_kiosks), false)
            detail = msg.get(R.string.ann_ended, recipients)
            changed()
        }
    }

    private fun notifyAnnouncementEnd(target: Peer, id: String) {
        io.execute {
            try {
                post(target, "/api/intercom/call/$id", Wire.obj("action", "hangup"), id)
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * A link over an OkHttp WebSocket. With [g722] the gateway turns its audio into G.722 in the
     * tunnel: it goes out coded and comes in coded.
     */
    private class SocketLink(
        private val s: WebSocket,
        private val limited: Boolean,
        g722: Boolean = false,
        private val closed: () -> Unit = {},
    ) : IntercomServer.Link {
        private val encoder = if (g722) G722.Encoder() else null
        private val decoder = if (g722) G722.Decoder() else null

        /** The PCM in a binary message that came in; on the socket's reading thread only. */
        fun incoming(bytes: ByteArray): ByteArray = decoder?.decode(bytes) ?: bytes

        override fun text(text: String) {
            s.send(text)
        }

        override fun bytes(bytes: ByteArray) {
            val out = encoder?.encode(bytes) ?: bytes
            if (limited && s.queueSize() > out.size * 6L) {
                s.cancel()
                return
            }
            s.send(out.toByteString())
        }

        override fun close() {
            s.close(1000, "ended")
            closed()
        }

        override fun ping() {}
    }

    private fun mediaRequest(p: Peer, kind: String, id: String): Request =
        Request.Builder()
            .url(
                p.base(false) + "/api/intercom/" + kind + "/" + id + "?token=" +
                    URLEncoder.encode(wire.token(id, config.id()), "UTF-8")
            )
            // Through the relay the gateway can carry the voice as G.722 (G722.kt).
            .apply { if (kind == "audio") header(G722.HEADER, G722.NAME) }
            .build()

    /** Whether the gateway answered an audio socket's offer: it codes the voice as G.722. */
    private fun g722(response: Response): Boolean = response.header(G722.HEADER) == G722.NAME

    private fun connectAnnouncement(target: Peer, id: String) {
        try {
            val client = tls.client(target, false)
            client.newWebSocket(
                mediaRequest(target, "audio", id),
                object : WebSocketListener() {
                    var wrapped: IntercomServer.Link? = null

                    fun clean() {
                        client.dispatcher.executorService.shutdown()
                        client.connectionPool.evictAll()
                    }

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val l = SocketLink(webSocket, true, g722(response))
                        wrapped = l
                        synchronized(this@Engine) {
                            if (id != callId ||
                                state != CallState.BROADCASTING ||
                                !announcementPeers.containsKey(target.id)
                            ) {
                                l.close()
                                clean()
                                return
                            }
                            announcementLinks[target.id] = l
                            if (since == 0L) {
                                try {
                                    audio.start(true)
                                    timeout?.cancel(false)
                                    since = System.currentTimeMillis()
                                } catch (e: Exception) {
                                    audioFailed(e)
                                    return
                                }
                            }
                            announcementStates[target.id] = msg.get(R.string.status_connected)
                            updateAnnouncementDetail()
                            changed()
                        }
                        l.text(Wire.obj("type", "talk", "on", sending).toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            if (JSONObject(text).optString("type") == "end") {
                                drop()
                                webSocket.close(1000, "ended")
                            }
                        } catch (ignored: Exception) {
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        drop()
                        webSocket.close(1000, "ended")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        drop()
                        clean()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        drop()
                        clean()
                    }

                    fun drop() {
                        synchronized(this@Engine) {
                            if (id != callId || state != CallState.BROADCASTING) return
                            val l = wrapped
                            if (l != null && !announcementLinks.remove(target.id, l)) return
                            announcementFailed(id, target, msg.get(R.string.err_connection_ended))
                        }
                    }
                },
            )
        } catch (e: Exception) {
            announcementFailed(id, target, msg.get(R.string.err_audio_not_connected))
        }
    }

    /**
     * Keeps the CPU awake for a moment after a kiosk calls, so the call rings even when the phone
     * was asleep. Once it rings, the service keeps the CPU awake for the whole call.
     */
    private fun wakeForIncoming() {
        val wake =
            incomingWake
                ?: (context?.getSystemService(PowerManager::class.java) ?: return)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:incoming")
                    .also {
                        it.setReferenceCounted(false)
                        incomingWake = it
                    }
        wake.acquire(10_000)
    }

    @Synchronized
    override fun incoming(body: JSONObject, token: String, host: String?): JSONObject {
        wakeForIncoming()
        val id = body.optString("call")
        val from = body.optJSONObject("from")
        if (!Wire.validCallId(id) || from == null) return Wire.obj("code", 400, "status", "invalid")
        val claims = wire.verify(token, id)
        if (claims == null || claims.optString("from") != from.optString("id"))
            return Wire.obj("code", 403, "status", "key")
        if (!running) return Wire.obj("status", "off")
        if (from.optBoolean("tls") != config.tls()) return Wire.obj("code", 409, "status", "tls")
        if (config.blocks(from.optString("id"))) return Wire.obj("status", "dnd")
        if (active()) return Wire.obj("status", "busy")
        val relayed = loopback(host) && relay != null
        val caller = Peer.from(from, if (relayed) relayAddress(from) else host ?: "")
        caller.viaRelay = relayed
        if (relayed && (caller.host.isEmpty() || loopback(caller.host)))
            return Wire.obj("code", 400, "status", "invalid")
        if (caller.port < 1 || caller.port > 65535) return Wire.obj("code", 400, "status", "invalid")
        val kind = body.optString("kind", "call")
        if (kind != "call" && kind != "broadcast") return Wire.obj("code", 400, "status", "invalid")
        if (kind == "broadcast" && !config.acceptAnnouncements()) return Wire.obj("status", "dnd")
        diagnostics.clear()
        diagnostics.event("Incoming call")
        resetVideo()
        val offer = body.optJSONObject("video")
        peerVideo = kind == "call" && videoEnabled() && offer != null
        if (peerVideo && offer!!.optBoolean("camera")) {
            farCamera = true
            video.openFar()
        }
        peer = caller
        callId = id
        outgoing = false
        broadcast = kind == "broadcast"
        // A kiosk that takes resume reports it in its identity; the gateway, whose bridges call
        // from no listed peer, says it in the call.
        resumable = !broadcast && (takesResume(caller.id) || from.optBoolean("resume"))
        handsFree = false
        sending = false
        speaker = broadcast && !audio.headsetConnected()
        speakerChosen = false
        audio.speaker(speaker)
        since = 0
        started = System.currentTimeMillis()
        detail = ""
        if (broadcast) {
            state = CallState.LISTENING
            arm(id, 12000, msg.get(R.string.err_announcement_not_connected))
            try {
                audio.start(false)
            } catch (e: Exception) {
                finish(msg.get(R.string.err_playback_unavailable), false)
                return Wire.obj("status", "off")
            }
        } else {
            state = CallState.RINGING
            arm(id, 45000, msg.get(R.string.msg_call_missed))
        }
        changed()
        return Wire.obj(
            "status", if (broadcast) "listening" else "ringing",
            "video", videoEnabled(),
            "reconnects", resumable,
        )
    }

    /** Whether the kiosk with this id said it takes resume, as its last check showed. */
    private fun takesResume(id: String): Boolean =
        id.isNotEmpty() && peers.values.any { id == it.id && it.resume }

    @Synchronized
    fun answer() {
        answer(false)
    }

    /** Answers the ringing call; only a tap on Video answers with the camera on. */
    @Synchronized
    fun answer(withCamera: Boolean) {
        if (state != CallState.RINGING) return
        val p = peer!!
        val id = callId
        try {
            audio.start(true)
        } catch (e: Exception) {
            audioFailed(e)
            return
        }
        state = CallState.CONNECTING
        arm(id, 12000, msg.get(R.string.err_audio_connection_failed))
        if (withCamera) camera(true)
        changed()
        diagnostics.event("Sending accept to caller")
        io.execute {
            try {
                val r = post(p, "/api/intercom/call/$id", Wire.obj("action", "answer"), id)
                if (!r.optBoolean("ok", false)) endIf(id, msg.get(R.string.err_accept_failed), true)
            } catch (e: Exception) {
                diagnostics.error("Accept acknowledgement", e)
                endIf(id, msg.get(R.string.err_caller_unreachable), true)
            }
        }
    }

    @Synchronized
    override fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject {
        val claims = wire.verify(token, id)
        if (id == callId && state == CallState.BROADCASTING && claims != null) {
            val member = announcementPeers[claims.optString("from")]
            if (member != null) {
                val action = body.optString("action")
                if (action == "hangup" || action == "decline" || action == "cancel") {
                    announcementLinks.remove(member.id)?.close()
                    announcementFailed(id, member, msg.get(R.string.ann_closed))
                    return Wire.obj("ok", true)
                }
            }
        }
        val current = peer
        if (claims == null || id != callId || current == null || current.id != claims.optString("from")) {
            diagnostics.event("Call signal rejected: invalid credentials or call mismatch")
            return Wire.obj("code", 403, "ok", false)
        }
        val action = body.optString("action")
        if (action == "answer") {
            diagnostics.event("Accept received from kiosk")
            if (!outgoing || state != CallState.CALLING) return Wire.obj("code", 409, "ok", false)
            state = CallState.CONNECTING
            arm(id, 12000, msg.get(R.string.err_audio_connection_failed))
            changed()
            io.execute { connect(current, id) }
            return Wire.obj("ok", true)
        }
        if (action == "decline" || action == "missed" || action == "cancel" || action == "hangup") {
            diagnostics.event("Remote party ended: $action")
            finish(reason(action), false)
            return Wire.obj("ok", true)
        }
        return Wire.obj("code", 400, "ok", false)
    }

    @Synchronized
    override fun allowAudio(id: String, token: String?, host: String?): Boolean {
        val claims = wire.verify(token, id)
        val current = peer
        return claims != null &&
            id == callId &&
            !outgoing &&
            current != null &&
            current.id == claims.optString("from") &&
            state in setOf(CallState.CONNECTING, CallState.LISTENING) &&
            link == null
    }

    private fun connect(p: Peer, id: String) {
        try {
            diagnostics.event("Opening audio WebSocket")
            var client = tls.client(p, false)
            // The kiosk pings such a call every 5 seconds; the phone notices a dead link as soon.
            if (resumable) client = client.newBuilder().pingInterval(5, TimeUnit.SECONDS).build()
            val used = client
            fun clean() {
                used.dispatcher.executorService.shutdown()
                used.connectionPool.evictAll()
            }
            used.newWebSocket(
                mediaRequest(p, "audio", id),
                object : WebSocketListener() {
                    var wrapped: SocketLink? = null

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        diagnostics.event("Audio WebSocket connected (HTTP " + response.code + ")")
                        val coded = g722(response)
                        if (coded) diagnostics.event("Audio as G.722 through the relay")
                        val l = SocketLink(webSocket, true, coded) { clean() }
                        wrapped = l
                        attach(id, l)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        wrapped?.let { message(id, it, text, null) }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        wrapped?.let { message(id, it, null, it.incoming(bytes.toByteArray())) }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        diagnostics.event("Remote closes audio WebSocket (code $code)")
                        webSocket.close(1000, "ended")
                        wrapped?.let { disconnected(id, it) }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wrapped?.let { disconnected(id, it) }
                        clean()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        diagnostics.error(
                            "Audio WebSocket" + (if (response == null) "" else " HTTP " + response.code),
                            t,
                        )
                        val l = wrapped
                        if (l != null) disconnected(id, l)
                        else if (!retryResume(id))
                            endIf(
                                id,
                                msg.get(R.string.err_audio_interrupted) +
                                    (if (response == null) "" else " (HTTP " + response.code + ")"),
                                false,
                            )
                        clean()
                    }
                },
            )
        } catch (e: Exception) {
            diagnostics.error("Opening audio WebSocket", e)
            endIf(id, msg.get(R.string.err_audio_connection_failed), true)
        }
    }

    @Synchronized
    override fun attach(id: String, link: IntercomServer.Link) {
        val l = link
        if (reconnecting && id == callId && state == CallState.IN_CALL && this.link == null) {
            this.link = l
            reconnecting = false
            timeout?.cancel(false)
            detail = ""
            diagnostics.event("Voice link back")
            l.text(Wire.obj("type", "talk", "on", sending).toString())
            changed()
            return
        }
        if (id != callId ||
            state !in setOf(CallState.CONNECTING, CallState.LISTENING) ||
            this.link != null
        ) {
            l.close()
            return
        }
        try {
            audio.start(!broadcast)
        } catch (e: Exception) {
            l.close()
            audioFailed(e)
            return
        }
        this.link = l
        // Starting audio routes a call to the earpiece, unless the loudspeaker is the default or a
        // camera that went on while it rang already asked for it.
        if (!broadcast &&
            !outgoing &&
            !answeredRemotely &&
            config.speakerDefault() &&
            !audio.headsetConnected()
        )
            speaker = true
        if (speaker && !broadcast) audio.speaker(true)
        timeout?.cancel(false)
        since = System.currentTimeMillis()
        state = if (broadcast) CallState.LISTENING else CallState.IN_CALL
        if (!broadcast && !audio.microphoneAvailable)
            detail = msg.get(R.string.listen_only, audio.microphoneProblem)
        diagnostics.event("Call connected")
        if (answeredRemotely && !broadcast) {
            handsFree = true
            talk(!telecomMuted)
        } else if (!broadcast && config.handsFreeDefault() && audio.microphoneAvailable) {
            // Push to talk is off in Settings: the microphone opens with the call.
            handsFree = true
            talk(true)
        } else l.text(Wire.obj("type", "talk", "on", false).toString())
        changed()
    }

    override fun message(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {
        if (id != callId || link !== this.link) return
        if (bytes != null) {
            audio.receive(bytes)
            return
        }
        try {
            val j = JSONObject(text!!)
            if (j.optString("type") == "end") endIf(id, msg.get(R.string.msg_call_ended), false)
            else if (j.optString("type") == "talk") {
                detail = msg.get(if (j.optBoolean("on")) R.string.other_speaking else R.string.status_connected)
                changed()
            }
        } catch (ignored: Exception) {
        }
    }

    @Synchronized
    override fun disconnected(id: String, link: IntercomServer.Link) {
        if (link !== this.link) return
        if (resumable && id == callId && state == CallState.IN_CALL) linkLost(id)
        else endIf(id, msg.get(R.string.err_connection_ended), false)
    }

    // ---------------------------------------------------------------- resume

    /** Whether the phone is on a local network: Wi-Fi, Ethernet or a VPN. Tests set it. */
    var localNetwork: () -> Boolean = { onLocalNetwork() }

    /**
     * Whether the phone's default network is a Wi-Fi, Ethernet or a VPN. Not any Wi-Fi with an
     * address: the car's Wi-Fi of Android Auto has one too, but no way home; the phone's traffic
     * stays on mobile data there.
     */
    private fun onLocalNetwork(): Boolean {
        val c = context?.getSystemService(ConnectivityManager::class.java)
            ?: return Discovery.localIp().isNotEmpty()
        val caps = c.getNetworkCapabilities(c.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    /** The next try of resume, cancelled when one goes out sooner. */
    private var resumeRetry: ScheduledFuture<*>? = null

    /**
     * The voice link of a call the kiosk takes back dropped without an end, or the phone's network
     * changed under it: the call stays up while the phone sends resume from its path now and opens
     * the sockets again. The kiosk holds it as long; after that the call is lost.
     */
    @Synchronized
    private fun linkLost(id: String) {
        if (id != callId || state != CallState.IN_CALL) return
        val old = link
        link = null
        old?.close()
        val v = videoLink
        videoLink = null
        closeVideo(v)
        videoRetry?.cancel(false)
        if (!reconnecting) {
            reconnecting = true
            detail = msg.get(R.string.status_reconnecting)
            diagnostics.event("Voice link lost, resuming the call")
            arm(id, RESUME_MS, msg.get(R.string.err_connection_lost))
            changed()
        }
        startResume(id)
    }

    /** The phone's network changed: a call it reached directly moves to the path there is now. */
    @Synchronized
    private fun moveCall() {
        val p = peer
        if (!resumable || p == null || p.viaRelay) return
        if (state == CallState.IN_CALL) linkLost(callId)
        else if (state in setOf(CallState.CALLING, CallState.RINGING)) startResume(callId)
    }

    @Synchronized
    private fun startResume(id: String) {
        if (id != callId || id == resuming) return
        resumeRetry?.cancel(false) // this one goes first
        resuming = id
        try {
            io.execute { resume(id) }
        } catch (stopped: RejectedExecutionException) {
            resuming = ""
        }
    }

    /** A socket for a call under resume failed to open: resume is sent again. */
    @Synchronized
    private fun retryResume(id: String): Boolean {
        if (!reconnecting || id != callId) return false
        retryResumeLater(id)
        return true
    }

    @Synchronized
    private fun retryResumeLater(id: String) {
        resuming = ""
        try {
            resumeRetry = timer.schedule({ startResume(id) }, RESUME_RETRY_MS, TimeUnit.MILLISECONDS)
        } catch (stopped: RejectedExecutionException) {
        }
    }

    /**
     * The tunnel came up or its kiosk list changed: a call waiting for a path sends resume now, not
     * with its next try.
     */
    @Synchronized
    private fun resumeThroughRelay() {
        if (resumable && reconnecting && state == CallState.IN_CALL && relayPort() > 0 && resuming.isEmpty())
            startResume(callId)
    }

    private fun resumeLive(): Boolean =
        state in setOf(CallState.CALLING, CallState.RINGING) ||
            (state == CallState.IN_CALL && reconnecting)

    /** Sends resume over the path to the kiosk there is now, and tries again until one works. */
    private fun resume(id: String) {
        val call: Peer
        synchronized(this) {
            val current = peer
            if (id != callId || current == null || !resumeLive()) {
                if (id == resuming) resuming = ""
                return
            }
            call = current
        }
        val p = pathTo(call)
        var status = ""
        if (p != null) {
            val port = if (p.viaRelay) relayPort() else port()
            try {
                val (code, text) =
                    request(
                        p,
                        "/api/intercom/call/$id",
                        Wire.obj("action", "resume", "from", Wire.obj("port", port, "tls", config.tls())),
                        id,
                    )
                status =
                    when (code) {
                        200 -> JSONObject(text).optString("status")
                        403 -> "refused"
                        404 -> "gone"
                        409 -> "tls"
                        else -> ""
                    }
            } catch (e: Exception) {
                diagnostics.error("Resume", e)
            }
        }
        when (status) {
            "resumed" -> resumed(id, p!!)
            "gone" -> endIf(id, msg.get(R.string.msg_call_ended), false)
            "refused", "tls" -> endIf(id, msg.get(R.string.err_connection_lost), false)
            else -> retryResumeLater(id)
        }
    }

    /**
     * Where the kiosk of a call is reached now: directly on a local network, else through the
     * relay, which needs its port P so the kiosk reaches the phone back. Null while there is none.
     */
    private fun pathTo(call: Peer): Peer? {
        val local = localNetwork()
        val k = peers.values.firstOrNull { it.id == call.id }
        if (k != null) {
            if (k.ready && (if (k.viaRelay) relayPort() > 0 else local)) return k
            // Its path is gone, such as the Wi-Fi at home: through the relay, which the resume
            // itself tries, before the next check would turn the kiosk to it.
            val r = k.relayed ?: return null
            if (relayPort() <= 0) return null
            return Peer.from(k.json(), r.host).also {
                it.use(r)
                it.resume = k.resume
            }
        }
        if (call.viaRelay) return null
        // A caller that is no listed kiosk, such as the gateway calling for a bridge: its address
        // from the call, directly on a local network, else through the relay, which reaches the
        // gateway's own ports.
        if (local) return call
        if (relayPort() <= 0) return null
        val p = Peer.from(call.json(), call.host)
        p.viaRelay = true
        return p
    }

    /** The kiosk took the call's new path: signals go there, and a call opens its sockets anew. */
    @Synchronized
    private fun resumed(id: String, p: Peer) {
        if (id != callId || !resumeLive()) return
        resuming = ""
        peer = p
        diagnostics.event("Call resumed " + if (p.viaRelay) "through the relay" else "directly")
        changed()
        if (state != CallState.IN_CALL) return
        io.execute { connect(p, id) }
        if (peerVideo) io.execute { connectVideo(p, id) }
    }

    @Synchronized
    fun talk(on: Boolean) {
        if (state != CallState.IN_CALL && state != CallState.BROADCASTING) return
        sending = on && audio.microphoneAvailable
        audio.sending(sending)
        val message = Wire.obj("type", "talk", "on", sending).toString()
        if (state == CallState.BROADCASTING) {
            for (l in announcementLinks.values) l.text(message)
        } else link?.text(message)
        changed()
    }

    @Synchronized
    fun handsFree(on: Boolean) {
        handsFree = on
        talk(on)
    }

    /**
     * Muted or unmuted on a headset, car or watch, through Telecom: the microphone follows,
     * hands-free while it is open.
     */
    @Synchronized
    fun telecomMute(muted: Boolean) {
        telecomMuted = muted
        diagnostics.event((if (muted) "Muted" else "Unmuted") + " through Android, state " + state)
        if (state != CallState.IN_CALL) return
        // Muted from outside, hands-free stays on and shows the microphone muted; unmuted, the
        // microphone opens hands-free, as a watch or the car cannot hold a talk button.
        if (muted && sending) {
            talk(false)
        } else if (!muted && !sending && audio.microphoneAvailable) {
            handsFree = true
            talk(true)
        }
    }

    /**
     * Moved to a watch, the car or a headset through Telecom: the loudspeaker goes off, and push
     * to talk turns hands-free, as none of them can hold the talk button; a mute there stays.
     */
    @Synchronized
    fun telecomRoute(device: String) {
        diagnostics.event("Moved to $device through Android")
        if (speaker) {
            speaker = false
            audio.speaker(false)
        }
        if (state == CallState.IN_CALL && !handsFree && audio.microphoneAvailable) {
            handsFree = true
            talk(!telecomMuted)
        }
        changed()
    }

    /** Taken on a headset, car or watch, through Telecom: as a tap on Answer, hands-free. */
    @Synchronized
    fun answerRemotely() {
        if (state != CallState.RINGING) return
        answeredRemotely = true
        answer(false)
        if (state != CallState.CONNECTING) answeredRemotely = false
    }

    // ---------------------------------------------------------------- video

    private fun videoLive(): Boolean =
        state in setOf(CallState.CALLING, CallState.RINGING, CallState.CONNECTING, CallState.IN_CALL)

    @Synchronized
    override fun allowVideo(id: String, token: String?, host: String?): Boolean {
        val claims = wire.verify(token, id)
        val current = peer
        return claims != null &&
            id == callId &&
            !outgoing &&
            peerVideo &&
            videoLive() &&
            current != null &&
            current.id == claims.optString("from")
    }

    /** The video socket of a call, opened by the caller (either side). */
    @Synchronized
    override fun attachVideo(id: String, link: IntercomServer.Link) {
        if (id != callId || !peerVideo || !videoLive()) {
            link.close()
            return
        }
        closeVideo(videoLink)
        val next =
            VideoLink(
                link,
                object : VideoLink.Events {
                    override fun frame(frame: ByteArray) {
                        lastFarFrame = System.currentTimeMillis()
                        if (farCamera) video.receive(frame)
                    }

                    override fun message(message: JSONObject) {
                        when (message.optString("type")) {
                            "camera" -> farCamera(id, message.optBoolean("on"))
                            "key" -> video.keyFrame()
                        }
                    }

                    override fun wantKey() {
                        video.keyFrame()
                    }

                    override fun bitrate(bitrate: Int) {
                        video.bitrate(bitrate)
                    }
                },
                CameraSender.quality(config.videoQuality())[3],
                maxInFlight =
                    if (peer?.viaRelay == true) VideoLink.RELAYED_IN_FLIGHT else VideoLink.MAX_IN_FLIGHT,
            )
        // Each video socket starts at the chosen quality's bitrate.
        video.bitrate(0)
        videoLink = next
        next.send(Wire.obj("type", "camera", "on", cameraOn))
        if (cameraOn) video.keyFrame()
        diagnostics.event("Video connected")
    }

    override fun videoMessage(id: String, link: IntercomServer.Link, text: String?, bytes: ByteArray?) {
        val current = videoLink
        if (current != null && current.link === link && id == callId) current.receive(text, bytes)
    }

    @Synchronized
    override fun videoDisconnected(id: String, link: IntercomServer.Link) {
        val current = videoLink
        if (current == null || current.link !== link) return
        videoLink = null
        retryVideo(id)
    }

    /** The voice carries on without video; the caller keeps trying while the call lasts. */
    @Synchronized
    private fun retryVideo(id: String) {
        if (id != callId || !videoLive() || !outgoing || !peerVideo) return
        val p = peer
        videoRetry?.cancel(false)
        videoRetry =
            try {
                timer.schedule({ connectVideo(p, id) }, 2, TimeUnit.SECONDS)
            } catch (stopped: RejectedExecutionException) {
                null
            }
    }

    @Synchronized
    private fun farCamera(id: String, on: Boolean) {
        if (id != callId || farCamera == on) return
        farCamera = on
        lastFarFrame = 0
        if (on) video.openFar() else video.closeFar()
        changed()
    }

    /**
     * A picture is watched, not held to the ear: the loudspeaker, unless a headset is in or the
     * loudspeaker was switched by hand in this call, as while it rang.
     */
    @Synchronized
    fun speakerForPicture() {
        if (speaker || speakerChosen || broadcast || audio.headsetConnected()) return
        speaker = true
        audio.speaker(true)
    }

    /** The loudspeaker switched on the call screen; it stays so for the call. */
    @Synchronized
    fun chooseSpeaker(on: Boolean) {
        speakerChosen = true
        speaker = on
        audio.speaker(on)
    }

    /** Turns this device's camera on or off in the current call. Only a tap turns it on. */
    @Synchronized
    fun camera(on: Boolean): Boolean {
        if (on == cameraOn) return true
        if (on) {
            if (broadcast || !peerVideo || !cameraReady() || !videoLive()) return false
            cameraOn = true
            video.startCamera(config.videoQuality())
            speakerForPicture()
            diagnostics.event("Camera on")
        } else {
            cameraOn = false
            video.stopCamera()
            diagnostics.event("Camera off")
        }
        videoLink?.send(Wire.obj("type", "camera", "on", cameraOn))
        changed()
        return true
    }

    /** Switches the running camera between front and back. */
    fun switchCamera() {
        video.switchCamera(config.videoQuality())
    }

    private fun connectVideo(p: Peer?, id: String) {
        synchronized(this) {
            if (p == null || id != callId || !videoLive() || videoLink != null) return
        }
        try {
            val client = tls.client(p!!, false)
            client.newWebSocket(
                mediaRequest(p, "video", id),
                object : WebSocketListener() {
                    var wrapped: IntercomServer.Link? = null

                    fun clean() {
                        client.dispatcher.executorService.shutdown()
                        client.connectionPool.evictAll()
                    }

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val l = SocketLink(webSocket, false)
                        wrapped = l
                        attachVideo(id, l)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        wrapped?.let { videoMessage(id, it, text, null) }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        wrapped?.let { videoMessage(id, it, null, bytes.toByteArray()) }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, "ended")
                        wrapped?.let { videoDisconnected(id, it) }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wrapped?.let { videoDisconnected(id, it) }
                        clean()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val l = wrapped
                        if (l == null) retryVideo(id) else videoDisconnected(id, l)
                        clean()
                    }
                },
            )
        } catch (e: Exception) {
            diagnostics.error("Opening video WebSocket", e)
        }
    }

    /** Closes a video socket and tells in the diagnostics how its frames fared. */
    private fun closeVideo(l: VideoLink?) {
        if (l == null) return
        if (l.sent() > 0 || l.received() > 0) diagnostics.event("Video: " + l.stats())
        l.close()
    }

    private fun resetVideo() {
        videoRetry?.cancel(false)
        videoRetry = null
        val l = videoLink
        videoLink = null
        closeVideo(l)
        video.stop()
        peerVideo = false
        cameraOn = false
        farCamera = false
        lastFarFrame = 0
    }

    override fun httpEvent(event: String) {
        if (active()) diagnostics.event(event)
    }

    /** After a call through the relay: three pings through the tunnel, for its quality. */
    private fun pingRelay(r: RelayClient) {
        try {
            checks.execute {
                val times = (1..3).map { r.ping() }
                Log.i("IntercomRelay", "relay: ping " + times.joinToString(" / ") { if (it < 0) "-" else "$it ms" })
            }
        } catch (stopped: RejectedExecutionException) {
        }
    }

    @Synchronized
    fun endIf(id: String, reason: String, notify: Boolean) {
        if (id == callId) finish(reason, notify)
    }

    @Synchronized
    fun finish(reason: String, notify: Boolean) {
        if (!active()) return
        diagnostics.event((if (notify) "Ended locally: " else "Ended by remote or connection: ") + reason)
        if (state == CallState.CALLING) diagnostics.event("No accept confirmation received before the call ended")
        endedLocally = notify
        waitingCall = null
        val id = callId
        val old = peer
        val oldState = state
        val missedText = msg.get(R.string.msg_call_missed)
        // Ringing ended without a tap here: the caller gave up or nobody answered in time.
        if (oldState == CallState.RINGING && !outgoing && !broadcast && old != null && (!notify || reason == missedText)) {
            missedPeer = old
            missed++
        }
        val oldLink = link
        val r = relay
        if (r != null && (old?.viaRelay == true || (oldState == CallState.BROADCASTING && relayUp())))
            pingRelay(r)
        if (oldState == CallState.BROADCASTING) {
            val all = Peer("", 2324, false)
            all.id = ""
            all.name = announcementTitle
            history.add(all, true, true, started, since, reason)
        } else history.add(old, outgoing, broadcast, started, since, reason)
        if (oldState == CallState.BROADCASTING) {
            for (p in announcementPeers.values) if (notify) notifyAnnouncementEnd(p, id)
            for (l in announcementLinks.values) {
                if (notify) l.text(Wire.obj("type", "end").toString())
                l.close()
            }
            announcementLinks.clear()
            announcementPeers.clear()
        }
        state = CallState.IDLE
        callId = ""
        link = null
        peer = null
        resumable = false
        reconnecting = false
        resuming = ""
        sending = false
        handsFree = false
        since = 0
        detail = reason
        timeout?.cancel(false)
        audio.stop()
        resetVideo()
        answeredRemotely = false
        telecomMuted = false
        if (oldLink != null) {
            if (notify) oldLink.text(Wire.obj("type", "end").toString())
            oldLink.close()
        }
        if (notify && old != null)
            io.execute {
                try {
                    val action =
                        when (oldState) {
                            CallState.RINGING -> if (reason == missedText) "missed" else "decline"
                            CallState.CALLING -> "cancel"
                            else -> "hangup"
                        }
                    post(old, "/api/intercom/call/$id", Wire.obj("action", action), id)
                } catch (ignored: Exception) {
                }
            }
        afterCall()
        changed()
    }

    fun arm(id: String, ms: Long, reason: String) {
        timeout?.cancel(false)
        timeout = timer.schedule({ endIf(id, reason, true) }, ms, TimeUnit.MILLISECONDS)
    }

    private fun audioFailed(e: Exception) {
        diagnostics.error("Audio start / " + audio.startupStep, e)
        finish(msg.get(R.string.err_audio_unavailable, audio.startupStep, e.javaClass.simpleName), true)
    }

    /** Starts the relay with the current settings, in place of one that runs already. */
    @Synchronized
    private fun startRelay() {
        val old = relay
        relay = null
        old?.stop()
        // Connections from 127.0.0.1 are the relay's only while it runs; the servers' rate limit
        // for them is off just as long.
        val on = config.relayOn()
        plain?.relayed = on
        encrypted?.relayed = on
        if (!on) {
            if (old != null) relayChanged()
            return
        }
        var self: RelayClient? = null
        val r =
            RelayClient(
                config.relayUrl(),
                config.relayToken(),
                config.id(),
                config.name(),
                appVersion,
                config.tls(),
                port(),
                { wire.token("relay", config.id()) },
                config.relaySlug(),
                {
                    tls.relay = self?.socketFactory()
                    relayChanged()
                    // Not under the relay's locks, which may be held here.
                    try {
                        timer.execute {
                            resumeThroughRelay()
                            sendWaitingCall()
                        }
                    } catch (stopped: RejectedExecutionException) {
                    }
                },
                { m -> Log.i("IntercomRelay", m) },
                sender.port(),
            )
        self = r
        relay = r
        // A phone that sends already is announced through the new tunnel too.
        r.monitor(sender.running, sender.secure())
        r.start()
    }

    /**
     * The gateway announced itself on the home network with its app slug. A new one is saved, and
     * a running relay reconnects with it.
     */
    @Synchronized
    fun gatewayFound(slug: String) {
        if (slug.isEmpty() || slug == config.relaySlug()) return
        config.setRelaySlug(slug)
        Log.i("IntercomRelay", "relay: gateway app $slug")
        // Before the intercom has started its relay, start() picks the new slug up.
        if (!running || relay == null) return
        try {
            startRelay()
        } catch (e: Exception) {
            Log.w("IntercomRelay", "relay: restart failed", e)
        }
        changed()
    }

    fun stop() {
        running = false
        val r = relay
        relay = null
        r?.stop()
        tls.relay = null
        monitor.stop()
        sender.stop()
        finish(msg.get(R.string.msg_intercom_off), true)
        discovery?.stop()
        plain?.stop()
        encrypted?.stop()
        timer.shutdownNow()
        io.shutdown()
        checks.shutdownNow()
        changed()
    }

    /** Human-readable reason for a wire status or signal action. */
    fun reason(s: String): String =
        msg.get(
            when (s) {
                "key" -> R.string.peer_key_mismatch
                "tls" -> R.string.peer_tls_mismatch
                "busy" -> R.string.reason_busy
                "dnd" -> R.string.reason_dnd
                "off" -> R.string.reason_off
                "decline" -> R.string.msg_call_declined
                "missed" -> R.string.reason_missed
                "cancel" -> R.string.reason_cancelled
                "hangup" -> R.string.msg_call_ended
                else -> R.string.reason_unavailable
            }
        )

    companion object {
        /**
         * Whether the phone is home: a kiosk answers directly where the gateway says it is at home.
         * Elsewhere on a network, such as a kiosk that came along to a friend's Wi-Fi, it answers at
         * another address, and the relay stays for the kiosks at home. Until the gateway named its
         * kiosks, the relay connects to learn them: a kiosk that answers proves nothing yet.
         */
        fun atHome(peers: Collection<Peer>): Boolean =
            peers.any { !it.viaRelay && it.ready && it.relayed?.host == it.host }

        /** A found device that hasn't answered for this long is dropped; mDNS brings it back. */
        const val STALE_MS = 120000L

        /** How often the kiosks from the relay are asked directly while on a local network. */
        const val DIRECT_EVERY_MS = 60_000L

        /** How long after the end of a call what waited for it is done: the hangup goes first. */
        const val AFTER_CALL_MS = 2_000L

        /** How long after a change of network the kiosks get to answer directly. */
        const val SETTLE_MS = 4_000L

        /** How long a kiosk that answered 429 is given before its check comes again. */
        const val BUSY_RETRY_MS = 1_200L

        /** How long a call waits for its voice link to come back, as the kiosk holds it. */
        const val RESUME_MS = 30_000L

        /** How long after a failed resume the next one is tried. */
        const val RESUME_RETRY_MS = 2_000L

        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Whether a connection came through the relay, which hands every stream to 127.0.0.1. */
        private fun loopback(host: String?): Boolean = "127.0.0.1" == host

        private fun reasonForDiagnostics(status: String): String =
            when (status) {
                "ringing", "auto", "listening", "busy", "dnd", "off", "key", "tls" -> status
                else -> "unexpected response"
            }
    }
}
