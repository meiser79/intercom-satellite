package me.meiser79.intercomsatellite

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import kotlin.math.max
import kotlin.math.min
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The tunnel to the Intercom Gateway for Kiosk Satellite through Home Assistant ingress, for calls
 * outside the home network (docs/Relay.md in the gateway's repository).
 *
 * It signs in to Home Assistant with a long-lived access token, asks for the gateway app's ingress
 * path by its slug, takes an ingress session and opens the gateway's tunnel with it. Inside the
 * tunnel every TCP connection is a stream: the gateway's streams (even ids) are kiosks calling this
 * phone and go to the app's own server on 127.0.0.1; the app's (odd ids) come from a local SOCKS
 * proxy that the HTTP clients reach through [socketFactory]. The proxy takes only connections that
 * sign in with a secret made at each start, so no other app on the phone gets into the tunnel.
 *
 * Nothing on it runs by a timer of its own, for the battery: threads stand still while the CPU
 * sleeps. An alarm calls [keepalive] every few minutes instead; that also keeps the ingress session
 * valid, through a short sign-in, since Home Assistant pings an open WebSocket every minute.
 *
 * A tunnel that breaks keeps its streams for a moment: the next one, over whatever network there
 * is, resumes it with the gateway's secret, and both sides send again what the other has not
 * acknowledged ("Carrying a call over a change of network" in docs/Relay.md).
 *
 * @param base Home Assistant's external URL, e.g. https://ha.example.org
 * @param localPort the app's intercom server, where the kiosks' calls go
 * @param monitorPort the app's baby monitor server, where listeners go while the phone sends
 * @param helloToken a fresh intercom token for the call id "relay"
 */
internal class RelayClient(
    base: String,
    haToken: String,
    private val id: String,
    private val name: String,
    private val version: String,
    private val tls: Boolean,
    private val localPort: Int,
    private val helloToken: () -> String,
    slug: String?,
    private val listener: Listener,
    private val log: (String) -> Unit,
    private val monitorPort: Int = MonitorServer.PORT,
) {
    /**
     * While the phone sends a room as a baby monitor, what the gateway is told: it opens a port
     * for it on the home network and announces it, so kiosks and phones there listen as to a
     * kiosk's plugin. Null while the phone sends nothing.
     */
    @Volatile private var monitoring: JSONObject? = null

    /** The phone sends a room as a baby monitor, with TLS or without, or stopped. */
    fun monitor(on: Boolean, tls: Boolean) {
        val m =
            if (on) Wire.obj("type", "monitor", "on", true, "tls", tls, "version", MonitorServer.VERSION)
            else null
        monitoring = m
        val t = current ?: return
        if (t.up) t.ws?.send((m ?: Wire.obj("type", "monitor", "on", false)).toString())
    }

    enum class State {
        OFF,
        /** At home: the kiosks are reached directly, the tunnel waits. */
        PAUSED,
        CONNECTING,
        CONNECTED,
        FAILED,
    }

    enum class Problem {
        NONE,
        /** Home Assistant refused the token. */
        TOKEN,
        /** The gateway app's slug is not known yet. */
        NO_SLUG,
        /** Home Assistant knows no gateway app by that slug. */
        NO_GATEWAY,
        /** The gateway refused the phone's intercom key. */
        KEY,
        /** The gateway refused the phone for another reason; the detail, in the log, says why. */
        REFUSED,
        /** Home Assistant's address does not resolve or does not take connections. */
        HA_UNREACHABLE,
        /** The secure connection to Home Assistant failed, e.g. an untrusted certificate. */
        HA_TLS,
        /** Home Assistant answered the WebSocket with an HTTP status; the detail is the code. */
        HA_HTTP,
        /** Home Assistant did not answer in time. */
        HA_SILENT,
        /** Home Assistant closed the connection. */
        HA_CLOSED,
        /** Home Assistant answered a request with an error. */
        HA_ERROR,
        /** The gateway did not answer the tunnel's hello in time. */
        GATEWAY_SILENT,
        /** The tunnel to the gateway failed before it was up. */
        GATEWAY_FAILED,
        /** Anything else; the detail says what. */
        OTHER,
    }

    fun interface Listener {
        fun changed()
    }

    private val base = base.trim().replace(Regex("/+$"), "")
    private val haToken = haToken.trim()
    private val slug = slug ?: ""
    private val http =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    private val pool = Executors.newCachedThreadPool()

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var retryNow = false

    /** [VALIDATE_EVERY], shorter in tests. */
    @Volatile var validateEvery = VALIDATE_EVERY

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val wake = Object()
    @Volatile private var state = State.OFF
    @Volatile private var problem = Problem.NONE
    @Volatile private var detail = ""
    @Volatile private var current: Tunnel? = null

    /**
     * Where the gateway's streams come from, by the local port of their connection to the app's
     * server: the kiosk's IP address, as the gateway's open names it.
     */
    private val sources: MutableMap<Int, String> = ConcurrentHashMap()
    private var loop: Thread? = null
    private var socks: ServerSocket? = null

    /** What a connection to the SOCKS proxy signs in with; new at each start. */
    private val secret = Wire.hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
    private var ha: HaSocket? = null

    /** The tunnel's streams; they outlast a connection that breaks, for the next to take over. */
    private val streams: MutableMap<Int, Stream> = ConcurrentHashMap()
    private var lastId = -1

    /** The gateway's secret to resume the tunnel with, null when it cannot. */
    @Volatile private var resumeSecret: String? = null

    /** When the tunnel broke and kept its streams, 0 when it did not. */
    @Volatile private var lostAt = 0L

    /** Keeps a stream's data in order with its resending; guards the kept bytes. */
    private val out = Any()
    private var retained = 0L

    /** Under [out]: since when kept bytes wait for an ack that frees any. */
    private var ackWaitSince = 0L

    /** When the tunnel there is now came up. */
    @Volatile private var upSince = 0L

    @Synchronized
    fun start() {
        if (running) return
        running = true
        socks = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        pool.execute { serveSocks() }
        loop = Thread({ run() }, "relay").also { it.start() }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        loop?.interrupt()
        closeSession("stopped", false)
        try {
            socks?.close()
        } catch (ignored: IOException) {
        }
        pool.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        set(State.OFF, Problem.NONE, "")
    }

    /**
     * Holds the tunnel while the kiosks are reached directly, so the gateway's announcement of this
     * phone does not compete with the phone's own on the home network.
     */
    fun setPaused(p: Boolean) {
        if (paused == p) return
        paused = p
        log(if (p) "relay: paused, kiosks reached directly" else "relay: resumed")
        if (p) closeSession("paused, kiosks reached directly", false)
        synchronized(wake) { wake.notifyAll() }
    }

    /**
     * The keepalive, called by an alarm every few minutes with the CPU held awake; returns when
     * done. The gateway answers a ping with a pong: without one the tunnel is gone and is opened
     * anew. When due, the ingress session is confirmed. Without a tunnel, a pending retry comes
     * now.
     */
    fun keepalive() {
        val t = current
        if (t == null || state != State.CONNECTED) {
            synchronized(wake) { wake.notifyAll() }
            return
        }
        val pong = CountDownLatch(1)
        t.pong = pong
        val sent = t.ws!!.send(Wire.obj("type", "ping").toString())
        val answered = sent && pong.await(WAIT, TimeUnit.MILLISECONDS)
        if (t.pong === pong) t.pong = null
        if (answered) {
            for (s in streams.values) if (s.got.get() > s.ackSent) ack(s)
        } else {
            log("relay: no answer to the keepalive, reconnecting")
            t.ws!!.cancel()
            return
        }
        if (System.currentTimeMillis() - t.validated >= validateEvery) validate(t)
    }

    /**
     * The time a ping takes through the tunnel to the gateway and back, for the diagnostics; -1
     * without a tunnel or an answer within [PING_WAIT]. Not while the keepalive waits for its pong.
     */
    fun ping(): Long {
        val t = current
        if (t == null || state != State.CONNECTED || t.pong != null) return -1
        val pong = CountDownLatch(1)
        t.pong = pong
        try {
            val start = System.nanoTime()
            if (!t.ws!!.send(Wire.obj("type", "ping").toString())) return -1
            if (!pong.await(PING_WAIT, TimeUnit.MILLISECONDS)) return -1
            return (System.nanoTime() - start) / 1_000_000
        } finally {
            if (t.pong === pong) t.pong = null
        }
    }

    /** The network changed: a tunnel on the old one is given up, a retry comes at once. */
    fun reconnect() {
        if (!running || paused) return
        val ws = current?.ws
        if (ws != null) {
            log("relay: network changed, reconnecting")
            ws.cancel()
        }
        retryNow = true
        synchronized(wake) { wake.notifyAll() }
    }

    /** A call waits for the tunnel: a try that waits out its pause comes at once instead. */
    fun retrySoon() {
        if (!running || paused || state != State.FAILED) return
        retryNow = true
        synchronized(wake) { wake.notifyAll() }
    }

    /** Confirms the ingress session through a short sign-in; one Home Assistant forgot ends the tunnel. */
    private fun validate(t: Tunnel) {
        var h: HaSocket? = null
        try {
            h = signIn()
            h.call(Wire.obj("type", "supervisor/ingress/validate_session", "session", t.session))
            t.validated = System.currentTimeMillis()
        } catch (f: Failure) {
            log("relay: session check: " + f.problem + " " + f.message)
            if (f.problem == Problem.HA_ERROR) t.ws!!.cancel()
        } catch (e: Exception) {
            log("relay: session check: $e")
        } finally {
            h?.close()
        }
    }

    fun state(): State = state

    fun problem(): Problem = problem

    fun detail(): String = detail

    /** Whether the tunnel is up and came up after [time], e.g. on the network there is now. */
    fun upSince(time: Long): Boolean = state == State.CONNECTED && upSince >= time

    /** The port the gateway announces this phone at, 0 for none. */
    fun port(): Int {
        val t = current
        return if (t == null || state != State.CONNECTED) 0 else t.port
    }

    /** The kiosks the gateway knows, as its welcome lists them. */
    fun kiosks(): JSONArray {
        val t = current
        return if (t == null || state != State.CONNECTED) JSONArray() else t.kiosks
    }

    /**
     * The kiosk a connection to the app's server comes from through the tunnel, by that
     * connection's port on 127.0.0.1; empty for a connection that is not the gateway's.
     */
    fun sourceOf(port: Int): String = sources[port] ?: ""

    /**
     * Sockets into the tunnel while it is up, else null: each connects to the local SOCKS proxy and
     * signs in with the secret. An OkHttp client takes it with [NAMES], so a kiosk's name goes to
     * the gateway rather than being resolved on the phone.
     */
    fun socketFactory(): SocketFactory? {
        val s = socks
        if (state != State.CONNECTED || s == null) return null
        return Sockets(s.localPort, secret)
    }

    /** Sockets that reach their target through the tunnel's SOCKS proxy. */
    class Sockets(private val proxyPort: Int, private val secret: String) : SocketFactory() {
        /** The proxy's port, for tests. */
        fun port(): Int = proxyPort

        override fun createSocket(): Socket = TunnelSocket(proxyPort, secret)

        override fun createSocket(host: String, p: Int): Socket {
            val s = createSocket()
            s.connect(InetSocketAddress.createUnresolved(host, p))
            return s
        }

        override fun createSocket(host: String, p: Int, local: InetAddress?, localPort: Int): Socket =
            createSocket(host, p)

        override fun createSocket(host: InetAddress, p: Int): Socket {
            val s = createSocket()
            s.connect(InetSocketAddress(host, p))
            return s
        }

        override fun createSocket(
            host: InetAddress,
            p: Int,
            local: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(host, p)
    }

    /**
     * A socket whose connect goes to the SOCKS proxy on 127.0.0.1, signs in (RFC 1929) and asks for
     * the target by its name or address; afterwards it carries the target's bytes.
     */
    private class TunnelSocket(private val proxyPort: Int, private val secret: String) : Socket() {
        override fun connect(endpoint: SocketAddress) {
            connect(endpoint, 0)
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw IOException("unsupported address")
            val host = target.hostString.toByteArray(Charsets.US_ASCII)
            if (host.isEmpty() || host.size > 255) throw IOException("bad host")
            super.connect(InetSocketAddress("127.0.0.1", proxyPort), timeout)
            val before = soTimeout
            // The gateway opens the stream before the proxy answers: up to 10 seconds.
            soTimeout = if (timeout > 0) max(timeout, 12_000) else 12_000
            val input = DataInputStream(getInputStream())
            val output = getOutputStream()
            output.write(byteArrayOf(5, 1, 2))
            output.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 2)
                throw IOException("relay proxy refused the sign-in")
            val user = SOCKS_USER.toByteArray(Charsets.US_ASCII)
            val pass = secret.toByteArray(Charsets.US_ASCII)
            val auth = ByteBuffer.allocate(3 + user.size + pass.size)
            auth.put(1).put(user.size.toByte()).put(user).put(pass.size.toByte()).put(pass)
            output.write(auth.array())
            output.flush()
            if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0)
                throw IOException("relay proxy refused the sign-in")
            val req = ByteBuffer.allocate(7 + host.size)
            req.put(byteArrayOf(5, 1, 0, 3)).put(host.size.toByte()).put(host)
            req.putShort(target.port.toShort())
            output.write(req.array())
            output.flush()
            val reply = ByteArray(10)
            input.readFully(reply)
            if (reply[0].toInt() != 5 || reply[1].toInt() != 0)
                throw ConnectException("the relay did not reach $target")
            soTimeout = before
        }
    }

    private fun set(s: State, p: Problem, d: String) {
        val change = s != state || p != problem || d != detail
        if (s != state) log("relay: " + state + " -> " + s + if (p != Problem.NONE) " ($p)" else "")
        state = s
        problem = p
        detail = d
        if (change) listener.changed()
    }

    // ---------------------------------------------------------------- session

    private fun run() {
        var backoff = 5_000L
        // Since when the tunnel closes before its welcome, as while the gateway restarts.
        var restartSince = 0L
        while (running) {
            try {
                synchronized(wake) {
                    while (paused && running) {
                        set(State.PAUSED, Problem.NONE, "")
                        backoff = 5_000
                        wake.wait()
                    }
                }
            } catch (e: InterruptedException) {
                break
            }
            if (!running) break
            set(State.CONNECTING, problem, detail)
            var wasUp = false
            var restarting = false
            try {
                wasUp = session()
            } catch (f: Failure) {
                restarting = f.problem == Problem.GATEWAY_FAILED
                log("relay: " + f.problem + " " + f.message)
                if (!paused) set(State.FAILED, f.problem, f.message ?: "")
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                val m = e.message ?: e.javaClass.simpleName
                log("relay: $m")
                if (!paused) set(State.FAILED, network(e, Problem.OTHER), m)
            }
            closeSession("reconnecting", true)
            if (!running) break
            if (paused) continue
            if (wasUp) {
                backoff = 5_000
                set(State.CONNECTING, Problem.NONE, "")
            }
            val wait = if (wasUp) 1_000 else backoff
            log("relay: next try in " + wait / 1000 + " s")
            try {
                synchronized(wake) { if (!paused) wake.wait(wait) }
            } catch (e: InterruptedException) {
                break
            }
            // A gateway that restarts is back within a minute or so: tries every 5 s meanwhile.
            val now = System.currentTimeMillis()
            restartSince = if (!restarting) 0L else if (restartSince == 0L) now else restartSince
            val soon = restarting && now - restartSince < RESTART_MS
            if (!wasUp) backoff = if (retryNow || soon) 5_000 else min(backoff * 2, 300_000)
            retryNow = false
        }
    }

    /** One session; returns once it ends, true when the tunnel was up. */
    private fun session(): Boolean {
        val started = System.currentTimeMillis()
        fun took() = "after " + (System.currentTimeMillis() - started) + " ms"
        val h = HaSocket(ws(base) + "/api/websocket")
        synchronized(this) {
            if (!running) {
                h.close()
                return false
            }
            ha = h
        }
        h.signIn()
        log("relay: signed in to Home Assistant " + took())

        // The gateway announces its slug on the home network; without it there is nothing to ask.
        if (slug.isEmpty()) throw Failure(Problem.NO_SLUG, "")
        val info =
            try {
                h.call(Wire.obj("type", "supervisor/ingress/info", "slug", slug))
            } catch (f: Failure) {
                if (f.problem != Problem.HA_ERROR) throw f
                throw Failure(Problem.NO_GATEWAY, f.message)
            }
        val path = info.optString("ingress_url").replace(Regex("/+$"), "")
        if (path.isEmpty()) throw Failure(Problem.HA_ERROR, "no ingress path for $slug")
        val session =
            h.call(Wire.obj("type", "supervisor/ingress/session", "slug", slug)).optString("session")
        if (session.isEmpty()) throw Failure(Problem.HA_ERROR, "no ingress session")
        log("relay: ingress session " + took())

        if (paused) return false
        val t = Tunnel()
        if (lostAt != 0L && System.currentTimeMillis() - lostAt <= RESUME_MS)
            t.resume = resumeSecret ?: ""
        else if (lostAt != 0L) dropAll("too late to resume")
        t.session = session
        t.validated = System.currentTimeMillis()
        current = t
        t.ws =
            http.newWebSocket(
                Request.Builder()
                    .url(ws(base) + path + "/relay/tunnel")
                    .header("Cookie", "ingress_session=$session")
                    .build(),
                t,
            )
        if (!t.welcome.await(WAIT, TimeUnit.MILLISECONDS)) {
            t.refused?.let { throw Failure(t.problem, it) }
            throw Failure(Problem.GATEWAY_SILENT, "no answer from the gateway")
        }
        t.refused?.let { throw Failure(t.problem, it) }
        log(
            "relay: " + (if (t.resumed) "resumed" else "connected") + " through " + slug +
                ", port " + t.port + ", " + t.kiosks.length() + " kiosks, " + took()
        )
        // Home Assistant pings its WebSocket every minute, which would wake the phone as often;
        // the keepalive signs in anew when the session needs confirming.
        synchronized(this) { if (ha === h) ha = null }
        h.close()
        upSince = System.currentTimeMillis()
        set(State.CONNECTED, Problem.NONE, "")
        while (running && !paused && !t.closed.await(60_000, TimeUnit.MILLISECONDS)) {}
        log("relay: tunnel closed")
        return true
    }

    /**
     * Closes the tunnel with a reason the gateway logs; a gateway that does not answer is cut.
     *
     * @param keep whether streams kept from a tunnel that broke stay for the next one
     */
    @Synchronized
    private fun closeSession(why: String, keep: Boolean) {
        val t = current
        current = null
        if (t != null) {
            if (!keep) t.leaving = true
            val ws = t.ws
            if (ws != null && keep && lostAt != 0L) {
                // A try to resume that failed: cut, not closed. A normal close would tell the
                // gateway the tunnel ends on purpose, and should it have taken this connection
                // over already, it would give up the streams that are still to be resumed.
                ws.cancel()
            } else if (ws != null) {
                ws.close(1000, why)
                LATER.schedule(Runnable { ws.cancel() }, 2, TimeUnit.SECONDS)
            }
        }
        if (!keep || lostAt == 0L) dropAll(null)
        ha?.close()
        ha = null
    }

    private class Failure(val problem: Problem, message: String?) : Exception(message)

    /** A new connection to Home Assistant's WebSocket API, signed in with the token. */
    private fun signIn(): HaSocket {
        val h = HaSocket(ws(base) + "/api/websocket")
        try {
            h.signIn()
            return h
        } catch (e: Exception) {
            h.close()
            throw e
        }
    }

    /** Home Assistant's WebSocket API, each connection used from one thread only. */
    private inner class HaSocket(url: String) : WebSocketListener() {
        private val incoming: BlockingQueue<String> = LinkedBlockingQueue()
        @Volatile private var closeReason = "Home Assistant closed the connection"
        @Volatile private var closeProblem = Problem.HA_CLOSED
        private var lastId = 0
        private val ws: WebSocket = http.newWebSocket(Request.Builder().url(url).build(), this)

        fun signIn() {
            var m = next()
            if (m.optString("type") != "auth_required")
                throw Failure(Problem.HA_ERROR, "Home Assistant did not ask for a token")
            send(Wire.obj("type", "auth", "access_token", haToken))
            m = next()
            if (m.optString("type") == "auth_invalid")
                throw Failure(Problem.TOKEN, m.optString("message"))
            if (m.optString("type") != "auth_ok")
                throw Failure(Problem.HA_ERROR, "Home Assistant: " + m.optString("type"))
        }

        fun next(): JSONObject {
            val m =
                incoming.poll(WAIT, TimeUnit.MILLISECONDS)
                    ?: throw Failure(Problem.HA_SILENT, "no answer from Home Assistant")
            if (m == CLOSED) {
                incoming.offer(CLOSED)
                throw Failure(closeProblem, closeReason)
            }
            return JSONObject(m)
        }

        fun send(m: JSONObject) {
            if (!ws.send(m.toString()))
                throw Failure(Problem.HA_CLOSED, "Home Assistant closed the connection")
        }

        /** Sends a command and returns its result; an error result is thrown. */
        fun call(m: JSONObject): JSONObject = result(m) as? JSONObject ?: JSONObject()

        private fun result(m: JSONObject): Any? {
            val n = ++lastId
            m.put("id", n)
            send(m)
            val until = System.currentTimeMillis() + WAIT
            while (System.currentTimeMillis() < until) {
                val r = next()
                if (r.optInt("id") != n) continue
                if (r.optBoolean("success")) return r.opt("result")
                val e = r.optJSONObject("error")
                val code = e?.optString("code") ?: ""
                val why = e?.optString("message") ?: ""
                throw Failure(Problem.HA_ERROR, m.optString("type") + ": " + code + " " + why)
            }
            throw Failure(Problem.HA_SILENT, "no answer from Home Assistant")
        }

        fun close() {
            ws.cancel()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            incoming.offer(text)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            incoming.offer(CLOSED)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null) {
                closeProblem = Problem.HA_HTTP
                closeReason = response.code.toString()
            } else {
                closeProblem = network(t, Problem.HA_CLOSED)
                closeReason = t.message ?: t.javaClass.simpleName
            }
            incoming.offer(CLOSED)
        }
    }

    // ---------------------------------------------------------------- tunnel

    private inner class Tunnel : WebSocketListener() {
        @Volatile var ws: WebSocket? = null
        val welcome = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var refused: String? = null
        @Volatile var problem = Problem.REFUSED
        @Volatile var port = 0
        @Volatile var kiosks = JSONArray()
        var session = ""
        @Volatile var validated = 0L

        /** The keepalive waiting for its pong. */
        @Volatile var pong: CountDownLatch? = null

        /** The secret to resume a tunnel that broke with, empty for a new one. */
        var resume = ""

        /** Up after the welcome; resumed when it took over the streams of one that broke. */
        @Volatile var up = false
        @Volatile var resumed = false

        /** This side closes it on purpose: its streams go with it. */
        @Volatile var leaving = false
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            val hello =
                Wire.obj(
                    "type", "hello",
                    "id", id,
                    "name", name,
                    "version", version,
                    "tls", tls,
                    "token", helloToken(),
                    "resume", resume,
                )
            if (resume.isNotEmpty()) {
                val got = JSONObject()
                try {
                    for (s in streams.values) got.put(s.sid.toString(), s.got.get())
                    hello.put("got", got)
                } catch (ignored: JSONException) {
                }
            }
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                val m = JSONObject(text)
                when (m.optString("type")) {
                    "welcome" -> {
                        port = m.optInt("port")
                        kiosks = m.optJSONArray("kiosks") ?: JSONArray()
                        welcomed(this, m)
                        welcome.countDown()
                    }
                    "pong" -> pong?.countDown()
                    "kiosks" -> {
                        kiosks = m.optJSONArray("kiosks") ?: JSONArray()
                        log("relay: the gateway lists " + kiosks.length() + " kiosks")
                        listener.changed()
                    }
                    "error" -> {
                        val why = m.optString("message")
                        refused = why
                        problem = if (why == "wrong intercom key") Problem.KEY else Problem.REFUSED
                        welcome.countDown()
                    }
                }
            } catch (ignored: Exception) {
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size < 5) {
                webSocket.close(1002, "short frame")
                return
            }
            val type = bytes[0]
            val sid =
                (bytes[1].toInt() and 255 shl 24) or
                    (bytes[2].toInt() and 255 shl 16) or
                    (bytes[3].toInt() and 255 shl 8) or
                    (bytes[4].toInt() and 255)
            val payload = bytes.substring(5).toByteArray()
            val s = streams[sid]
            when (type) {
                OPEN -> incoming(sid, String(payload, Charsets.UTF_8))
                OPENED -> s?.opened?.complete(true)
                DATA ->
                    if (s != null) {
                        s.look(s.seenIn, payload)
                        val n = s.got.addAndGet(payload.size.toLong())
                        if (n - s.ackSent >= ACK_EVERY) ack(s)
                        s.deliver(payload)
                    }
                ACK -> if (s != null && payload.size == 8) s.acked(ByteBuffer.wrap(payload).long)
                CLOSE -> s?.remoteClose()
            }
        }

        /** The gateway closes on purpose: the close is answered, and nothing is resumed. */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            log("relay: the gateway closes the tunnel: $code" + (if (reason.isEmpty()) "" else " $reason"))
            webSocket.close(1000, null)
            end(null, false)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            end(null, false)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val why = if (response != null) "gateway: HTTP " + response.code else t.message
            end(why ?: "tunnel failed", response == null)
        }

        /** @param broke whether the connection broke rather than was closed */
        private fun end(why: String?, broke: Boolean) {
            // Closed before the welcome, the tunnel never was: so Home Assistant's ends at once
            // while the gateway restarts.
            if (refused == null && welcome.count > 0) {
                refused = why ?: "closed before the welcome"
                problem = Problem.GATEWAY_FAILED
            }
            // Decided before the latches open: the relay's thread then closes the session and must
            // find the streams kept. A tunnel another took over has no say about them.
            val now = current
            val mine = now == null || now === this
            val keep = mine && broke && up && !leaving && running
            if (keep) {
                lostAt = System.currentTimeMillis()
                log("relay: tunnel lost, keeping " + streams.size + " streams to resume")
                LATER.schedule(Runnable { forgetLost() }, RESUME_MS + 1_000, TimeUnit.MILLISECONDS)
            }
            welcome.countDown()
            closed.countDown()
            // While a broken tunnel's streams wait to be resumed, a try that fails takes nothing
            // with it: the next try may still make it, and forgetLost ends the wait.
            if (mine && !keep && lostAt == 0L) dropAll(null)
        }

        /**
         * A kiosk connects to this phone: the stream goes to the app's own server.
         *
         * @param from the kiosk's address, as the gateway names it
         */
        private fun incoming(sid: Int, opened: String) {
            // "<address> babymonitor" for a listener of the phone's baby monitor, at port M.
            val monitor = opened.endsWith(" babymonitor")
            val from = opened.removeSuffix(" babymonitor")
            if (sid % 2 != 0 || streams.containsKey(sid) || streams.size >= MAX_STREAMS) {
                sendQuiet(CLOSE, sid, ByteArray(0))
                return
            }
            val s = Stream(sid)
            streams[sid] = s
            try {
                pool.execute {
                    val c = Socket()
                    try {
                        c.connect(InetSocketAddress("127.0.0.1", if (monitor) monitorPort else localPort), 3000)
                        // Known before the kiosk's request can arrive, which waits for the opened.
                        s.source = c.localPort
                        sources[s.source] = from
                        send(OPENED, sid, ByteArray(0), 0, 0)
                    } catch (e: Exception) {
                        try {
                            c.close()
                        } catch (ignored: IOException) {
                        }
                        s.drop(true)
                        return@execute
                    }
                    s.pump(c)
                }
            } catch (e: Exception) {
                s.drop(true)
            }
        }

        /** Opens a stream to a kiosk for the SOCKS proxy; null when the gateway refuses it. */
        fun outgoing(target: String): Stream? {
            val sid: Int
            synchronized(streams) {
                if (streams.size >= MAX_STREAMS) return null
                do {
                    lastId = if (lastId >= Int.MAX_VALUE - 2) 1 else lastId + 2
                } while (streams.containsKey(lastId))
                sid = lastId
            }
            val s = Stream(sid)
            streams[sid] = s
            val t = target.toByteArray(Charsets.UTF_8)
            try {
                send(OPEN, sid, t, 0, t.size)
            } catch (e: IOException) {
                s.drop(false)
                throw e
            }
            val ok =
                try {
                    s.opened.get(10, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    false
                }
            if (ok != true) {
                s.drop(true)
                return null
            }
            return s
        }

        fun send(type: Byte, sid: Int, b: ByteArray, off: Int, len: Int) {
            val w = ws!!
            try {
                // Only data waits: an ack waiting behind this side's own data would hold up the
                // reading of the gateway's, and with it the other direction.
                while (type == DATA && w.queueSize() > SEND_QUEUE_LIMIT) {
                    if (closed.count == 0L) throw IOException("tunnel closed")
                    Thread.sleep(5)
                }
            } catch (e: InterruptedException) {
                throw IOException("interrupted")
            }
            val frame = ByteBuffer.allocate(5 + len).put(type).putInt(sid).put(b, off, len)
            if (!w.send(frame.array().toByteString())) throw IOException("tunnel closed")
        }

        fun sendQuiet(type: Byte, sid: Int, b: ByteArray) {
            try {
                send(type, sid, b, 0, b.size)
            } catch (ignored: IOException) {
            }
        }
    }

    /** One TCP connection carried in the tunnel. */
    private inner class Stream(val sid: Int) {
        private val incoming: BlockingQueue<ByteArray> = LinkedBlockingQueue()

        /** Bytes in [incoming], at most [STREAM_QUEUE]. */
        private val pending = AtomicLong()
        val done = AtomicBoolean()
        val opened = CompletableFuture<Boolean>()
        @Volatile private var socket: Socket? = null
        @Volatile private var peerClosed = false
        private val end = ByteArray(0)

        /** A video socket, as its request says: its data waits for the voice ([waitForVoice]). */
        @Volatile var video = false

        /** The first bytes each way were looked at. */
        val seenIn = AtomicBoolean()
        val seenOut = AtomicBoolean()

        /** Notes a video socket from the first bytes one way, the request that opens it. */
        fun look(seen: AtomicBoolean, b: ByteArray, n: Int = b.size) {
            if (!seen.compareAndSet(false, true)) return
            val p = VIDEO_REQUEST
            if (n >= p.size && p.indices.all { b[it] == p[it] }) video = true
        }

        /** The local port in [sources], 0 for none. */
        @Volatile var source = 0

        /** Bytes of the gateway's data that arrived, and what the last ack said. */
        val got = AtomicLong()
        @Volatile var ackSent = 0L

        /** Under [out]: data sent and not yet acknowledged, from byte keepFrom on. */
        val keep = ArrayDeque<ByteArray>()
        var keepFrom = 0L

        /** Forgets the kept bytes before byte n; returns how many. Under [out]. */
        fun trim(n: Long): Long {
            var freed = 0L
            while (keep.isNotEmpty()) {
                val k = keep.peekFirst()!!
                val until = keepFrom + k.size
                if (until <= n) {
                    keep.pollFirst()
                    keepFrom = until
                    freed += k.size
                    continue
                }
                if (n > keepFrom) {
                    val cut = (n - keepFrom).toInt()
                    keep.pollFirst()
                    keep.addFirst(k.copyOfRange(cut, k.size))
                    keepFrom = n
                    freed += cut
                }
                break
            }
            return freed
        }

        /** The gateway's ack: what it got is no longer kept. */
        fun acked(n: Long) {
            synchronized(out) {
                val freed = trim(n)
                if (freed > 0) {
                    retained -= freed
                    ackWaitSince = System.currentTimeMillis()
                }
            }
        }

        /**
         * Bytes from the tunnel. It never waits: the tunnel reads on for the other streams and the
         * pong. A stream whose socket lets too much pile up is closed.
         */
        fun deliver(b: ByteArray) {
            if (done.get()) return
            if (pending.addAndGet(b.size.toLong()) > STREAM_QUEUE) {
                log("relay: stream $sid does not keep up, closing it")
                drop(true)
                return
            }
            incoming.offer(b)
        }

        /** The other side closed: what it sent before still goes out, then the socket closes. */
        fun remoteClose() {
            peerClosed = true
            opened.complete(false)
            if (socket == null) {
                drop(false)
                return
            }
            deliver(end)
        }

        /** Carries the stream both ways until either side ends it. */
        fun pump(c: Socket) {
            socket = c
            if (done.get()) {
                closeSocket()
                return
            }
            try {
                pool.execute {
                    try {
                        val output = c.getOutputStream()
                        while (!done.get()) {
                            val b = incoming.take()
                            if (b === end) break
                            pending.addAndGet(-b.size.toLong())
                            output.write(b)
                            output.flush()
                        }
                    } catch (ignored: Exception) {
                    }
                    drop(true)
                }
            } catch (e: Exception) {
                drop(true)
                return
            }
            val buf = ByteArray(CHUNK)
            try {
                val input = c.getInputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    look(seenOut, buf, n)
                    if (video && !waitForVoice(this)) break
                    sendData(this, buf, n)
                }
            } catch (ignored: Exception) {
            }
            drop(true)
        }

        /** Ends the stream once; tell sends the close to the other side. */
        fun drop(tell: Boolean) {
            if (!done.compareAndSet(false, true)) return
            streams.remove(sid, this)
            if (source != 0) sources.remove(source)
            opened.complete(false)
            closeSocket()
            incoming.clear()
            incoming.offer(end)
            synchronized(out) { retained -= trim(Long.MAX_VALUE) }
            val t = current
            if (tell && !peerClosed && t != null) t.sendQuiet(CLOSE, sid, ByteArray(0))
        }

        private fun closeSocket() {
            try {
                socket?.close()
            } catch (ignored: IOException) {
            }
        }
    }

    // ---------------------------------------------------------------- resuming

    /**
     * Holds a video socket's data while more than [BACKLOG] sent is not yet acknowledged, so the
     * voice goes first: the tunnel is one TCP connection, and behind video in the network's buffers
     * the voice comes late and choppy. False when the stream ended meanwhile.
     */
    private fun waitForVoice(s: Stream): Boolean {
        while (!s.done.get()) {
            val t = current
            if (t == null || !t.up) return true
            if (synchronized(out) { retained } <= BACKLOG) return true
            try {
                Thread.sleep(5)
            } catch (e: InterruptedException) {
                return false
            }
        }
        return false
    }

    /**
     * Sends a stream's bytes. They are kept until the gateway acknowledges them, also while there
     * is no tunnel; an IOException means only that the stream may keep no more.
     */
    private fun sendData(s: Stream, b: ByteArray, n: Int) {
        synchronized(out) {
            // A stream drop ended keeps nothing: drop gave back what it kept (it marks the stream
            // done before it takes the lock), and its close went out first.
            if (s.done.get()) return
            if (retained + n > RETAIN) throw IOException("too much unacknowledged data")
            s.keep.addLast(b.copyOf(n))
            if (retained == 0L) ackWaitSince = System.currentTimeMillis()
            retained += n
            val t = current
            if (t == null || !t.up || t.closed.count == 0L) return
            try {
                t.send(DATA, s.sid, b, 0, n)
            } catch (ignored: IOException) {
                // The tunnel is lost: the bytes go again in the next one.
            }
        }
    }

    /**
     * The gateway's welcome: a resumed tunnel takes over the streams the gateway still has and
     * sends again what it did not get, before any new data; any other drops the streams of one
     * that broke.
     */
    private fun welcomed(t: Tunnel, m: JSONObject) {
        synchronized(out) {
            val got = if (m.optBoolean("resumed")) m.optJSONObject("got") else null
            t.resumed = got != null
            var carried = 0
            for (s in streams.values) {
                val k = s.sid.toString()
                if (got == null || !got.has(k)) {
                    s.drop(false)
                    continue
                }
                retained -= s.trim(got.optLong(k))
                s.ackSent = s.got.get()
                for (b in s.keep) t.sendQuiet(DATA, s.sid, b)
                carried++
            }
            if (t.resumed) log("relay: tunnel resumed, $carried streams carried over")
            resumeSecret = m.optString("session").ifEmpty { null }
            lostAt = 0
            // What waited or went again now waits for this tunnel's acks.
            ackWaitSince = System.currentTimeMillis()
            t.up = true
        }
        // A new tunnel knows nothing of the baby monitor yet; a resumed one is told again, as
        // it may have changed meanwhile, also that it stopped while the tunnel was away.
        val m = monitoring
        if (m != null) t.ws?.send(m.toString())
        else if (t.resumed) t.ws?.send(Wire.obj("type", "monitor", "on", false).toString())
        // What came since the last ack is acknowledged once a second, as the gateway does: with
        // acks after every few KB, a stream's rest would otherwise wait for its next data.
        Thread(
                {
                    try {
                        while (!t.closed.await(1, TimeUnit.SECONDS)) {
                            if (current !== t) continue
                            for (s in streams.values) if (s.got.get() > s.ackSent) ack(s)
                            if (stalled()) {
                                log("relay: no acknowledgement from the gateway for ${STALL_MS / 1000} s, reconnecting")
                                t.ws?.cancel()
                            }
                        }
                    } catch (ignored: InterruptedException) {
                    }
                },
                "relay-acks",
            )
            .apply { isDaemon = true }
            .start()
    }

    /**
     * Whether data sent waits for an ack longer than [STALL_MS]: the tunnel stands still, as a
     * mobile network does at times while its connection seems to stand. The gateway acknowledges
     * once a second, so a new tunnel takes over the streams at once rather than after a ping went
     * unanswered.
     */
    private fun stalled(): Boolean =
        synchronized(out) { retained > 0 && System.currentTimeMillis() - ackWaitSince > STALL_MS }

    /** Tells the gateway how much of a stream arrived. */
    private fun ack(s: Stream) {
        val t = current
        if (t == null || !t.up) return
        val n = s.got.get()
        t.sendQuiet(ACK, s.sid, ByteBuffer.allocate(8).putLong(n).array())
        s.ackSent = n
    }

    /** The streams of a tunnel that broke and was not resumed in time go. */
    private fun forgetLost() {
        val at = lostAt
        if (at != 0L && System.currentTimeMillis() - at >= RESUME_MS) dropAll("not resumed in time")
    }

    private fun dropAll(why: String?) {
        lostAt = 0
        if (why != null && streams.isNotEmpty())
            log("relay: " + streams.size + " streams closed, " + why)
        for (s in streams.values) s.drop(false)
    }

    // ---------------------------------------------------------------- SOCKS

    private fun serveSocks() {
        val s = socks ?: return
        while (running) {
            try {
                val c = s.accept()
                pool.execute { socks(c) }
            } catch (e: Exception) {
                if (!running) return
            }
        }
    }

    /**
     * One SOCKS connection: version 5, signed in with user name and secret (RFC 1929), CONNECT to
     * IPv4 or a name. Without the secret nothing gets in: other apps on the phone reach 127.0.0.1
     * too.
     */
    private fun socks(c: Socket) {
        try {
            c.soTimeout = 10_000
            val input = DataInputStream(c.getInputStream())
            val output = c.getOutputStream()
            if (input.readUnsignedByte() != 5) {
                c.close()
                return
            }
            val methods = ByteArray(input.readUnsignedByte())
            input.readFully(methods)
            if (methods.none { it.toInt() == 2 }) {
                output.write(byteArrayOf(5, 0xFF.toByte()))
                c.close()
                return
            }
            output.write(byteArrayOf(5, 2))
            if (input.readUnsignedByte() != 1) {
                c.close()
                return
            }
            val user = ByteArray(input.readUnsignedByte())
            input.readFully(user)
            val pass = ByteArray(input.readUnsignedByte())
            input.readFully(pass)
            val ok =
                MessageDigest.isEqual(user, SOCKS_USER.toByteArray(Charsets.US_ASCII)) and
                    MessageDigest.isEqual(pass, secret.toByteArray(Charsets.US_ASCII))
            output.write(byteArrayOf(1, if (ok) 0 else 1))
            if (!ok) {
                log("relay: a local connection to the tunnel's proxy did not sign in")
                c.close()
                return
            }
            val v = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte()
            val host: String
            when (input.readUnsignedByte()) {
                1 -> {
                    val a = ByteArray(4)
                    input.readFully(a)
                    host = InetAddress.getByAddress(a).hostAddress!!
                }
                3 -> {
                    val a = ByteArray(input.readUnsignedByte())
                    input.readFully(a)
                    host = String(a, Charsets.US_ASCII)
                }
                else -> {
                    // IPv6 (4) and anything else: the kiosks speak IPv4 only.
                    output.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0))
                    c.close()
                    return
                }
            }
            val port = input.readUnsignedShort()
            if (v != 5 || cmd != 1) {
                output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                c.close()
                return
            }
            val t = current
            val s = if (t == null || state != State.CONNECTED) null else t.outgoing("$host:$port")
            if (s == null) {
                output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                c.close()
                return
            }
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            c.soTimeout = 0
            s.pump(c)
        } catch (e: Exception) {
            try {
                c.close()
            } catch (ignored: IOException) {
            }
        }
    }

    companion object {
        const val OPEN: Byte = 1
        const val DATA: Byte = 2
        const val CLOSE: Byte = 3
        const val OPENED: Byte = 4
        const val ACK: Byte = 5
        private const val CHUNK = 32 * 1024
        private const val SEND_QUEUE_LIMIT = 1 shl 20
        private const val MAX_STREAMS = 64

        /**
         * How many of the gateway's bytes may wait for one local socket; a stream whose socket
         * takes less is closed rather than hold up the tunnel's other streams. The gateway allows
         * as much.
         */
        private const val STREAM_QUEUE = 4L shl 20

        /** The SOCKS user name; the password is the secret. */
        private const val SOCKS_USER = "relay"

        /**
         * An ack goes out after this many bytes of a stream at the latest; bytes not yet
         * acknowledged are kept up to RETAIN for resending.
         */
        const val ACK_EVERY = 4 * 1024

        /** Bytes sent and not yet acknowledged before a video socket's data waits. */
        private const val BACKLOG = 24L * 1024

        /** How long data sent may wait for an ack before the tunnel counts as standing still. */
        const val STALL_MS = 5_000L

        private val VIDEO_REQUEST = "GET /api/intercom/video/".toByteArray(Charsets.US_ASCII)
        const val RETAIN = 8 shl 20

        /** How long a broken tunnel's streams wait for the next one; the gateway waits 30 seconds. */
        const val RESUME_MS = 25_000L

        /** How long a gateway that closes the tunnel before its welcome gets tries every 5 s. */
        private const val RESTART_MS = 120_000L

        private val LATER: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "relay-close").apply { isDaemon = true }
            }

        /**
         * The ingress session lasts 15 minutes from the last check, and the keepalive alarm comes
         * every 4 to 7 minutes; the check is due when the next alarm could come too late.
         */
        private const val VALIDATE_EVERY = 6 * 60_000L
        private const val WAIT = 15_000L
        private const val PING_WAIT = 3_000L

        /** A message in an HaSocket's queue that says the connection is gone. */
        private const val CLOSED = ""

        /** The problem behind a network error. */
        fun network(t: Throwable, otherwise: Problem): Problem =
            when (t) {
                is UnknownHostException,
                is ConnectException,
                is NoRouteToHostException,
                is SocketTimeoutException -> Problem.HA_UNREACHABLE
                is SSLException -> Problem.HA_TLS
                else -> otherwise
            }

        /**
         * Whether a URL can be Home Assistant's address: https only, as the Home Assistant token
         * goes along and would otherwise cross the internet in plain text.
         */
        fun validUrl(url: String): Boolean {
            val u = url.trim().lowercase(Locale.ROOT)
            return u.startsWith("https://") && u.length > 8
        }

        /**
         * Name resolution for clients whose sockets go into the tunnel: an address stays as it
         * is, a name is passed on unresolved for the gateway to resolve at home.
         */
        val NAMES: Dns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.matches(Regex("[0-9.]+")) || hostname.contains(":"))
                        listOf(InetAddress.getByName(hostname))
                    else listOf(InetAddress.getByAddress(hostname, ByteArray(4)))
            }

        private fun ws(url: String): String = url.replaceFirst(Regex("^(?i)http"), "ws")
    }
}
