package me.meiser79.intercomsatellite

import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

internal class IntercomServer(
    port: Int,
    private val listener: Listener,
    private val secure: Boolean,
    private val requireTls: Boolean,
) : NanoWSD(port) {
    interface Listener {
        /**
         * The identity as the asker should see it, by its address and port, the port telling
         * connections through the relay apart.
         */
        fun identity(host: String?, port: Int): JSONObject

        fun incoming(body: JSONObject, token: String, host: String?): JSONObject

        fun signal(id: String, body: JSONObject, token: String, host: String?): JSONObject

        fun allowAudio(id: String, token: String?, host: String?): Boolean

        fun attach(id: String, link: Link)

        fun message(id: String, link: Link, text: String?, bytes: ByteArray?)

        fun disconnected(id: String, link: Link)

        fun httpEvent(event: String) {}

        /** Whether a token opens the video socket of the call named. */
        fun allowVideo(id: String, token: String?, host: String?): Boolean = false

        fun attachVideo(id: String, link: Link) {
            link.close()
        }

        fun videoMessage(id: String, link: Link, text: String?, bytes: ByteArray?) {}

        fun videoDisconnected(id: String, link: Link) {}
    }

    interface Link {
        fun text(text: String)

        fun bytes(bytes: ByteArray)

        fun close()

        fun ping()
    }

    private val identityTimes = HashMap<String?, Long>()

    /**
     * With the relay on, every kiosk's probe comes through the tunnel from 127.0.0.1, all at once
     * when the gateway announces the phone; one per second would leave all but one checking.
     */
    @Volatile var relayed = false

    override fun createClientHandler(socket: Socket, input: InputStream): ClientHandler =
        PortHandler(input, socket)

    /** Keeps the port a request comes from for its thread. */
    private inner class PortHandler(input: InputStream, private val socket: Socket) :
        ClientHandler(input, socket) {
        override fun run() {
            remotePort.set(socket.port)
            try {
                super.run()
            } finally {
                remotePort.remove()
            }
        }
    }

    override fun serve(s: IHTTPSession): Response {
        val path = s.uri
        if (path == "/api/intercom/identity" && s.method == Method.GET) {
            // The relay hands every stream to 127.0.0.1.
            val host = s.remoteIpAddress
            if (relayed && "127.0.0.1" == host)
                return json(200, listener.identity(host, remotePort.get()))
            synchronized(identityTimes) {
                val now = System.currentTimeMillis()
                identityTimes.entries.removeIf { it.value < now - 1000 }
                if (identityTimes.containsKey(host))
                    return json(429, Wire.obj("error", "too many probes"))
                if (identityTimes.size > 512) return json(503, Wire.obj("error", "busy"))
                identityTimes[host] = now
            }
            return json(200, listener.identity(host, remotePort.get()))
        }
        if (requireTls && !secure) return json(426, Wire.obj("status", "tls"))
        if (path.startsWith(AUDIO_PREFIX) || path.startsWith(VIDEO_PREFIX)) {
            val video = path.startsWith(VIDEO_PREFIX)
            val id = path.substring((if (video) VIDEO_PREFIX else AUDIO_PREFIX).length)
            @Suppress("DEPRECATION") val token = s.parms["token"]
            // The token is checked last: checking it uses it up.
            if (!Wire.validCallId(id) ||
                !"websocket".equals(s.headers["upgrade"], ignoreCase = true) ||
                !(if (video) listener.allowVideo(id, token, s.remoteIpAddress)
                else listener.allowAudio(id, token, s.remoteIpAddress))
            ) return json(403, Wire.obj("error", "refused"))
            return super.serve(s)
        }
        if (s.method != Method.POST) return json(404, Wire.obj("error", "not found"))
        if (path != "/api/intercom/call" && !path.startsWith("/api/intercom/call/"))
            return json(404, Wire.obj("error", "not found"))
        return try {
            listener.httpEvent("Call signal received over HTTP")
            val body = JSONObject(HttpBody.read(s.inputStream, s.headers))
            val auth = s.headers["authorization"] ?: ""
            val token = if (auth.startsWith("Bearer ")) auth.substring(7) else ""
            val answer =
                if (path == "/api/intercom/call") listener.incoming(body, token, s.remoteIpAddress)
                else
                    listener.signal(
                        path.substring("/api/intercom/call/".length),
                        body,
                        token,
                        s.remoteIpAddress,
                    )
            val code = answer.optInt("code", 200)
            listener.httpEvent("Call signal answered (HTTP $code)")
            postResponse(code, answer)
        } catch (e: HttpBody.Invalid) {
            listener.httpEvent("Call signal rejected: HTTP body format (HTTP ${e.code})")
            postResponse(e.code, Wire.obj("error", "invalid body"))
        } catch (e: Exception) {
            listener.httpEvent("Call signal rejected: unreadable request (HTTP 400)")
            postResponse(400, Wire.obj("error", "invalid request"))
        }
    }

    override fun openWebSocket(s: IHTTPSession): WebSocket {
        val uri = s.uri
        return if (uri.startsWith(VIDEO_PREFIX))
            IncomingSocket(s, uri.substring(VIDEO_PREFIX.length), true)
        else IncomingSocket(s, uri.substring(AUDIO_PREFIX.length), false)
    }

    private inner class IncomingSocket(s: IHTTPSession, val id: String, val video: Boolean) :
        WebSocket(s), Link {
        // Through the relay the gateway offers to carry the voice as G.722; NanoWSD takes the
        // subprotocol offered in its answer, and the audio goes out coded and comes in coded
        // (G722.kt).
        private val g722 =
            !video &&
                s.headers[G722.HEADER.lowercase()]?.split(",")?.any { it.trim() == G722.NAME } == true
        private val encoder = if (g722) G722.Encoder() else null
        private val decoder = if (g722) G722.Decoder() else null

        // NanoWSD writes to the socket synchronously. Engine calls (UI thread, telecom callbacks)
        // must not do network I/O, so all writes run in order on this thread.
        private val sender =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "intercom-ws-send").apply { isDaemon = true }
            }
        private val queuedFrames = AtomicInteger()

        override fun onOpen() {
            if (g722) listener.httpEvent("Audio as G.722 through the relay")
            if (video) listener.attachVideo(id, this) else listener.attach(id, this)
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, remote: Boolean) {
            sender.shutdown()
            failed()
        }

        override fun onMessage(frame: WebSocketFrame) {
            var text: String? = null
            var bytes: ByteArray? = null
            when (frame.opCode) {
                WebSocketFrame.OpCode.Binary ->
                    bytes = frame.binaryPayload.let { decoder?.decode(it) ?: it }
                WebSocketFrame.OpCode.Text -> text = frame.textPayload
                else -> return
            }
            if (video) listener.videoMessage(id, this, text, bytes)
            else listener.message(id, this, text, bytes)
        }

        override fun onPong(frame: WebSocketFrame?) {}

        override fun onException(e: IOException?) {
            sender.shutdown()
            failed()
        }

        /** Queues a frame write; never blocks or touches the network on the calling thread. */
        private fun enqueue(write: Runnable) {
            try {
                sender.execute(write)
            } catch (closed: RejectedExecutionException) {
                // Socket already shut down; nothing left to send.
            }
        }

        private fun failed() {
            if (video) listener.videoDisconnected(id, this) else listener.disconnected(id, this)
        }

        override fun text(text: String) {
            enqueue {
                try {
                    send(text)
                } catch (e: IOException) {
                    failed()
                }
            }
        }

        override fun bytes(bytes: ByteArray) {
            // Drop frames instead of building a backlog when the peer reads slowly.
            if (queuedFrames.incrementAndGet() >
                (if (video) MAX_QUEUED_VIDEO_FRAMES else MAX_QUEUED_AUDIO_FRAMES)
            ) {
                queuedFrames.decrementAndGet()
                return
            }
            enqueue {
                try {
                    send(encoder?.encode(bytes) ?: bytes)
                } catch (e: IOException) {
                    failed()
                } finally {
                    queuedFrames.decrementAndGet()
                }
            }
        }

        override fun ping() {
            enqueue {
                try {
                    ping(ByteArray(0))
                } catch (e: IOException) {
                    failed()
                }
            }
        }

        override fun close() {
            enqueue {
                try {
                    close(WebSocketFrame.CloseCode.NormalClosure, "ended", false)
                } catch (ignored: IOException) {
                } finally {
                    sender.shutdown()
                }
            }
        }
    }

    companion object {
        private const val AUDIO_PREFIX = "/api/intercom/audio/"
        private const val VIDEO_PREFIX = "/api/intercom/video/"

        // Video paces itself with acknowledgements (VideoLink); this only stops a runaway backlog.
        private const val MAX_QUEUED_AUDIO_FRAMES = 6
        private const val MAX_QUEUED_VIDEO_FRAMES = 24

        /** The port the request on this thread comes from; NanoHTTPD serves a connection on one. */
        private val remotePort = ThreadLocal.withInitial { 0 }

        fun json(code: Int, j: JSONObject): Response {
            val status =
                Response.Status.lookup(code)
                    ?: object : Response.IStatus {
                        override fun getRequestStatus(): Int = code

                        override fun getDescription(): String = "$code Intercom"
                    }
            val r = newFixedLengthResponse(status, "application/json", j.toString())
            r.addHeader("Cache-Control", "no-store")
            return r
        }

        private fun postResponse(code: Int, body: JSONObject): Response =
            json(code, body).apply { closeConnection(true) }
    }
}
