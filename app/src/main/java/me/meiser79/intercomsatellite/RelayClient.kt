package me.meiser79.intercomsatellite;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.net.SocketFactory;

/**
 * The tunnel to the Intercom Gateway for Kiosk Satellite through Home Assistant ingress, for calls
 * outside the home network (docs/Relay.md in the gateway's repository).
 *
 * <p>It signs in to Home Assistant with a long-lived access token, asks for the gateway app's
 * ingress path by its slug, takes an ingress session and opens the gateway's tunnel with it. Inside the tunnel
 * every TCP connection is a stream: the gateway's streams (even ids) are kiosks calling this
 * phone and go to the app's own server on 127.0.0.1; the app's (odd ids) come from a local SOCKS
 * proxy that the HTTP clients reach through {@link #socketFactory()}. The proxy takes only
 * connections that sign in with a secret made at each start, so no other app on the phone gets
 * into the tunnel.
 *
 * <p>Nothing on it runs by a timer of its own, for the battery: threads stand still while the CPU
 * sleeps. An alarm calls {@link #keepalive()} every few minutes instead; that also keeps the
 * ingress session valid, through a short sign-in, since Home Assistant pings an open WebSocket
 * every minute.
 *
 * <p>A tunnel that breaks keeps its streams for a moment: the next one, over whatever network
 * there is, resumes it with the gateway's secret, and both sides send again what the other has
 * not acknowledged ("Carrying a call over a change of network" in docs/Relay.md).
 */
final class RelayClient {
    static final byte OPEN = 1, DATA = 2, CLOSE = 3, OPENED = 4, ACK = 5;
    private static final int CHUNK = 32 * 1024, SEND_QUEUE_LIMIT = 1 << 20, MAX_STREAMS = 64;
    /**
     * How many of the gateway's bytes may wait for one local socket; a stream whose socket takes
     * less is closed rather than hold up the tunnel's other streams. The gateway allows as much.
     */
    private static final long STREAM_QUEUE = 4 << 20;
    /** The SOCKS user name; the password is {@link #secret}. */
    private static final String SOCKS_USER = "relay";
    /**
     * An ack goes out after this many bytes of a stream at the latest; bytes not yet acknowledged
     * are kept up to RETAIN for resending.
     */
    static final int ACK_EVERY = 64 * 1024, RETAIN = 8 << 20;
    /** How long a broken tunnel's streams wait for the next one; the gateway waits 30 seconds. */
    static final long RESUME_MS = 25_000;
    private static final java.util.concurrent.ScheduledExecutorService LATER =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread t = new Thread(r, "relay-close");
                        t.setDaemon(true);
                        return t;
                    });
    /**
     * The ingress session lasts 15 minutes from the last check, and the keepalive alarm comes
     * every 4 to 7 minutes; the check is due when the next alarm could come too late.
     */
    private static final long VALIDATE_EVERY = 6 * 60_000, WAIT = 15_000;

    enum State {
        OFF,
        /** At home: the kiosks are reached directly, the tunnel waits. */
        PAUSED,
        CONNECTING,
        CONNECTED,
        FAILED
    }

    enum Problem {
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
        OTHER
    }

    /** The problem behind a network error. */
    static Problem network(Throwable t, Problem otherwise) {
        if (t instanceof java.net.UnknownHostException
                || t instanceof java.net.ConnectException
                || t instanceof java.net.NoRouteToHostException
                || t instanceof java.net.SocketTimeoutException) return Problem.HA_UNREACHABLE;
        if (t instanceof javax.net.ssl.SSLException) return Problem.HA_TLS;
        return otherwise;
    }

    interface Listener {
        void changed();
    }

    private final String base, haToken, id, name, version;
    private final boolean tls;
    private final int localPort;
    private final Supplier<String> helloToken;
    private final Listener listener;
    private final String slug;
    private final Consumer<String> log;
    private final OkHttpClient http;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile boolean running, paused, retryNow;
    /** {@link #VALIDATE_EVERY}, shorter in tests. */
    volatile long validateEvery = VALIDATE_EVERY;
    private final Object wake = new Object();
    private volatile State state = State.OFF;
    private volatile Problem problem = Problem.NONE;
    private volatile String detail = "";
    private volatile Tunnel current;
    /**
     * Where the gateway's streams come from, by the local port of their connection to the app's
     * server: the kiosk's IP address, as the gateway's open names it.
     */
    private final Map<Integer, String> sources = new ConcurrentHashMap<>();
    private Thread loop;
    private ServerSocket socks;
    /** What a connection to the SOCKS proxy signs in with; new at each start. */
    private final String secret;
    private HaSocket ha;
    /** The tunnel's streams; they outlast a connection that breaks, for the next to take over. */
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private int lastId = -1;
    /** The gateway's secret to resume the tunnel with, null when it cannot. */
    private volatile String resumeSecret;
    /** When the tunnel broke and kept its streams, 0 when it did not. */
    private volatile long lostAt;
    /** Keeps a stream's data in order with its resending; guards the kept bytes. */
    private final Object out = new Object();
    private long retained;

    /**
     * @param base Home Assistant's external URL, e.g. https://ha.example.org
     * @param localPort the app's intercom server, where the kiosks' calls go
     * @param helloToken a fresh intercom token for the call id "relay"
     */
    RelayClient(
            String base,
            String haToken,
            String id,
            String name,
            String version,
            boolean tls,
            int localPort,
            Supplier<String> helloToken,
            String slug,
            Listener listener,
            Consumer<String> log) {
        this.base = base.trim().replaceAll("/+$", "");
        this.haToken = haToken.trim();
        this.id = id;
        this.name = name;
        this.version = version;
        this.tls = tls;
        this.localPort = localPort;
        this.helloToken = helloToken;
        this.slug = slug == null ? "" : slug;
        this.listener = listener;
        this.log = log;
        byte[] r = new byte[16];
        new SecureRandom().nextBytes(r);
        secret = Wire.hex(r);
        http =
                new OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(0, TimeUnit.SECONDS)
                        .writeTimeout(10, TimeUnit.SECONDS)
                        .followRedirects(false)
                        .build();
    }

    /**
     * Whether a URL can be Home Assistant's address: https only, as the Home Assistant token
     * goes along and would otherwise cross the internet in plain text.
     */
    static boolean validUrl(String url) {
        String u = url.trim().toLowerCase(java.util.Locale.ROOT);
        return u.startsWith("https://") && u.length() > 8;
    }

    synchronized void start() throws IOException {
        if (running) return;
        running = true;
        socks = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        pool.execute(this::serveSocks);
        loop = new Thread(this::run, "relay");
        loop.start();
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        if (loop != null) loop.interrupt();
        closeSession("stopped", false);
        try {
            socks.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
        set(State.OFF, Problem.NONE, "");
    }

    /**
     * Holds the tunnel while the kiosks are reached directly, so the gateway's announcement of
     * this phone does not compete with the phone's own on the home network.
     */
    void setPaused(boolean p) {
        if (paused == p) return;
        paused = p;
        log.accept(p ? "relay: paused, kiosks reached directly" : "relay: resumed");
        if (p) closeSession("paused, kiosks reached directly", false);
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    /**
     * The keepalive, called by an alarm every few minutes with the CPU held awake; returns when
     * done. The gateway answers a ping with a pong: without one the tunnel is gone and is opened
     * anew. When due, the ingress session is confirmed. Without a tunnel, a pending retry comes now.
     */
    void keepalive() throws InterruptedException {
        Tunnel t = current;
        if (t == null || state != State.CONNECTED) {
            synchronized (wake) {
                wake.notifyAll();
            }
            return;
        }
        CountDownLatch pong = new CountDownLatch(1);
        t.pong = pong;
        boolean sent = t.ws.send(Wire.obj("type", "ping").toString());
        boolean answered = sent && pong.await(WAIT, TimeUnit.MILLISECONDS);
        if (answered) {
            for (Stream s : streams.values()) if (s.got.get() > s.ackSent) ack(s);
        } else {
            log.accept("relay: no answer to the keepalive, reconnecting");
            t.ws.cancel();
            return;
        }
        if (System.currentTimeMillis() - t.validated >= validateEvery) validate(t);
    }

    /** The network changed: a tunnel on the old one is given up, a retry comes at once. */
    void reconnect() {
        if (!running || paused) return;
        Tunnel t = current;
        if (t != null && t.ws != null) {
            log.accept("relay: network changed, reconnecting");
            t.ws.cancel();
        }
        retryNow = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    /** Confirms the ingress session through a short sign-in; one Home Assistant forgot ends the tunnel. */
    private void validate(Tunnel t) {
        HaSocket h = null;
        try {
            h = signIn();
            h.call(Wire.obj("type", "supervisor/ingress/validate_session", "session", t.session));
            t.validated = System.currentTimeMillis();
        } catch (Failure f) {
            log.accept("relay: session check: " + f.problem + " " + f.getMessage());
            if (f.problem == Problem.HA_ERROR) t.ws.cancel();
        } catch (Exception e) {
            log.accept("relay: session check: " + e);
        } finally {
            if (h != null) h.close();
        }
    }

    State state() {
        return state;
    }

    Problem problem() {
        return problem;
    }

    String detail() {
        return detail;
    }

    /** When the tunnel there is now came up. */
    private volatile long upSince;

    /** Whether the tunnel is up and came up after {@code time}, e.g. on the network there is now. */
    boolean upSince(long time) {
        return state == State.CONNECTED && upSince >= time;
    }

    /** The port the gateway announces this phone at, 0 for none. */
    int port() {
        Tunnel t = current;
        return t == null || state != State.CONNECTED ? 0 : t.port;
    }

    /** The kiosks the gateway knows, as its welcome lists them. */
    JSONArray kiosks() {
        Tunnel t = current;
        return t == null || state != State.CONNECTED ? new JSONArray() : t.kiosks;
    }

    /**
     * The kiosk a connection to the app's server comes from through the tunnel, by that
     * connection's port on 127.0.0.1; empty for a connection that is not the gateway's.
     */
    String sourceOf(int port) {
        String s = sources.get(port);
        return s == null ? "" : s;
    }

    /**
     * Sockets into the tunnel while it is up, else null: each connects to the local SOCKS proxy
     * and signs in with the secret. An OkHttp client takes it with {@link #NAMES}, so a kiosk's
     * name goes to the gateway rather than being resolved on the phone.
     */
    SocketFactory socketFactory() {
        ServerSocket s = socks;
        if (state != State.CONNECTED || s == null) return null;
        return new Sockets(s.getLocalPort(), secret);
    }

    /**
     * Name resolution for clients whose sockets go into the tunnel: an address stays as it is, a
     * name is passed on unresolved for the gateway to resolve at home.
     */
    static final okhttp3.Dns NAMES =
            host -> {
                if (host.matches("[0-9.]+") || host.contains(":"))
                    return java.util.Collections.singletonList(InetAddress.getByName(host));
                return java.util.Collections.singletonList(
                        InetAddress.getByAddress(host, new byte[4]));
            };

    /** Sockets that reach their target through the tunnel's SOCKS proxy. */
    static final class Sockets extends SocketFactory {
        private final int port;
        private final String secret;

        Sockets(int port, String secret) {
            this.port = port;
            this.secret = secret;
        }

        /** The proxy's port, for tests. */
        int port() {
            return port;
        }

        @Override
        public Socket createSocket() {
            return new TunnelSocket(port, secret);
        }

        @Override
        public Socket createSocket(String host, int p) throws IOException {
            Socket s = createSocket();
            s.connect(InetSocketAddress.createUnresolved(host, p));
            return s;
        }

        @Override
        public Socket createSocket(String host, int p, InetAddress local, int localPort)
                throws IOException {
            return createSocket(host, p);
        }

        @Override
        public Socket createSocket(InetAddress host, int p) throws IOException {
            Socket s = createSocket();
            s.connect(new InetSocketAddress(host, p));
            return s;
        }

        @Override
        public Socket createSocket(InetAddress host, int p, InetAddress local, int localPort)
                throws IOException {
            return createSocket(host, p);
        }
    }

    /**
     * A socket whose connect goes to the SOCKS proxy on 127.0.0.1, signs in (RFC 1929) and asks
     * for the target by its name or address; afterwards it carries the target's bytes.
     */
    private static final class TunnelSocket extends Socket {
        private final int proxyPort;
        private final String secret;

        TunnelSocket(int proxyPort, String secret) {
            this.proxyPort = proxyPort;
            this.secret = secret;
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress))
                throw new IOException("unsupported address");
            InetSocketAddress target = (InetSocketAddress) endpoint;
            byte[] host = target.getHostString().getBytes(StandardCharsets.US_ASCII);
            if (host.length == 0 || host.length > 255) throw new IOException("bad host");
            super.connect(new InetSocketAddress("127.0.0.1", proxyPort), timeout);
            int before = getSoTimeout();
            // The gateway opens the stream before the proxy answers: up to 10 seconds.
            setSoTimeout(timeout > 0 ? Math.max(timeout, 12_000) : 12_000);
            DataInputStream in = new DataInputStream(getInputStream());
            OutputStream out = getOutputStream();
            out.write(new byte[] {5, 1, 2});
            out.flush();
            if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != 2)
                throw new IOException("relay proxy refused the sign-in");
            byte[] user = SOCKS_USER.getBytes(StandardCharsets.US_ASCII);
            byte[] pass = secret.getBytes(StandardCharsets.US_ASCII);
            ByteBuffer auth = ByteBuffer.allocate(3 + user.length + pass.length);
            auth.put((byte) 1).put((byte) user.length).put(user).put((byte) pass.length).put(pass);
            out.write(auth.array());
            out.flush();
            if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0)
                throw new IOException("relay proxy refused the sign-in");
            ByteBuffer req = ByteBuffer.allocate(7 + host.length);
            req.put(new byte[] {5, 1, 0, 3}).put((byte) host.length).put(host);
            req.putShort((short) target.getPort());
            out.write(req.array());
            out.flush();
            byte[] reply = new byte[10];
            in.readFully(reply);
            if (reply[0] != 5 || reply[1] != 0)
                throw new java.net.ConnectException("the relay did not reach " + target);
            setSoTimeout(before);
        }
    }

    private void set(State s, Problem p, String d) {
        boolean change = s != state || p != problem || !d.equals(detail);
        state = s;
        problem = p;
        detail = d;
        if (change) listener.changed();
    }

    // ---------------------------------------------------------------- session

    private void run() {
        long backoff = 5_000;
        while (running) {
            try {
                synchronized (wake) {
                    while (paused && running) {
                        set(State.PAUSED, Problem.NONE, "");
                        backoff = 5_000;
                        wake.wait();
                    }
                }
            } catch (InterruptedException e) {
                break;
            }
            if (!running) break;
            set(State.CONNECTING, problem, detail);
            boolean wasUp = false;
            try {
                wasUp = session();
            } catch (Failure f) {
                log.accept("relay: " + f.problem + " " + f.getMessage());
                if (!paused) set(State.FAILED, f.problem, f.getMessage());
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.accept("relay: " + m);
                if (!paused) set(State.FAILED, network(e, Problem.OTHER), m);
            }
            closeSession("reconnecting", true);
            if (!running) break;
            if (paused) continue;
            if (wasUp) {
                backoff = 5_000;
                set(State.CONNECTING, Problem.NONE, "");
            }
            try {
                synchronized (wake) {
                    if (!paused) wake.wait(wasUp ? 1_000 : backoff);
                }
            } catch (InterruptedException e) {
                break;
            }
            if (!wasUp) backoff = retryNow ? 5_000 : Math.min(backoff * 2, 300_000);
            retryNow = false;
        }
    }

    /** One session; returns once it ends, true when the tunnel was up. */
    private boolean session() throws Exception {
        HaSocket h = new HaSocket(ws(base) + "/api/websocket");
        synchronized (this) {
            if (!running) {
                h.close();
                return false;
            }
            ha = h;
        }
        h.signIn();

        // The gateway announces its slug on the home network; without it there is nothing to ask.
        if (slug.isEmpty()) throw new Failure(Problem.NO_SLUG, "");
        JSONObject info;
        try {
            info = h.call(Wire.obj("type", "supervisor/ingress/info", "slug", slug));
        } catch (Failure f) {
            if (f.problem != Problem.HA_ERROR) throw f;
            throw new Failure(Problem.NO_GATEWAY, f.getMessage());
        }
        String path = info.optString("ingress_url").replaceAll("/+$", "");
        if (path.isEmpty()) throw new Failure(Problem.HA_ERROR, "no ingress path for " + slug);
        String session =
                h.call(Wire.obj("type", "supervisor/ingress/session", "slug", slug))
                        .optString("session");
        if (session.isEmpty()) throw new Failure(Problem.HA_ERROR, "no ingress session");

        if (paused) return false;
        Tunnel t = new Tunnel();
        if (lostAt != 0 && System.currentTimeMillis() - lostAt <= RESUME_MS)
            t.resume = resumeSecret;
        else if (lostAt != 0) dropAll("too late to resume");
        t.session = session;
        t.validated = System.currentTimeMillis();
        current = t;
        t.ws =
                http.newWebSocket(
                        new Request.Builder()
                                .url(ws(base) + path + "/relay/tunnel")
                                .header("Cookie", "ingress_session=" + session)
                                .build(),
                        t);
        if (!t.welcome.await(WAIT, TimeUnit.MILLISECONDS)) {
            if (t.refused != null) throw new Failure(t.problem, t.refused);
            throw new Failure(Problem.GATEWAY_SILENT, "no answer from the gateway");
        }
        if (t.refused != null) throw new Failure(t.problem, t.refused);
        log.accept(
                "relay: "
                        + (t.resumed ? "resumed" : "connected")
                        + " through "
                        + slug
                        + ", port "
                        + t.port);
        // Home Assistant pings its WebSocket every minute, which would wake the phone as often;
        // the keepalive signs in anew when the session needs confirming.
        synchronized (this) {
            if (ha == h) ha = null;
        }
        h.close();
        upSince = System.currentTimeMillis();
        set(State.CONNECTED, Problem.NONE, "");
        while (running && !paused && !t.closed.await(60_000, TimeUnit.MILLISECONDS)) {}
        log.accept("relay: tunnel closed");
        return true;
    }


    /**
     * Closes the tunnel with a reason the gateway logs; a gateway that does not answer is cut.
     *
     * @param keep whether streams kept from a tunnel that broke stay for the next one
     */
    private synchronized void closeSession(String why, boolean keep) {
        Tunnel t = current;
        current = null;
        if (t != null) {
            if (!keep) t.leaving = true;
            WebSocket ws = t.ws;
            if (ws != null && keep && lostAt != 0) {
                // A try to resume that failed: cut, not closed. A normal close would tell the
                // gateway the tunnel ends on purpose, and should it have taken this connection
                // over already, it would give up the streams that are still to be resumed.
                ws.cancel();
            } else if (ws != null) {
                ws.close(1000, why);
                LATER.schedule(ws::cancel, 2, TimeUnit.SECONDS);
            }
        }
        if (!keep || lostAt == 0) dropAll(null);
        if (ha != null) ha.close();
        ha = null;
    }

    private static String ws(String url) {
        return url.replaceFirst("^(?i)http", "ws");
    }

    private static final class Failure extends Exception {
        final Problem problem;

        Failure(Problem problem, String message) {
            super(message);
            this.problem = problem;
        }
    }

    /** A new connection to Home Assistant's WebSocket API, signed in with the token. */
    private HaSocket signIn() throws Exception {
        HaSocket h = new HaSocket(ws(base) + "/api/websocket");
        try {
            h.signIn();
            return h;
        } catch (Exception e) {
            h.close();
            throw e;
        }
    }

    /** Home Assistant's WebSocket API, each connection used from one thread only. */
    private final class HaSocket extends WebSocketListener {
        private final BlockingQueue<String> in = new LinkedBlockingQueue<>();
        private final WebSocket ws;
        private int next;
        private static final String CLOSED = "";

        HaSocket(String url) {
            ws = http.newWebSocket(new Request.Builder().url(url).build(), this);
        }

        void signIn() throws Exception {
            JSONObject m = next();
            if (!"auth_required".equals(m.optString("type")))
                throw new Failure(Problem.HA_ERROR, "Home Assistant did not ask for a token");
            send(Wire.obj("type", "auth", "access_token", haToken));
            m = next();
            if ("auth_invalid".equals(m.optString("type")))
                throw new Failure(Problem.TOKEN, m.optString("message"));
            if (!"auth_ok".equals(m.optString("type")))
                throw new Failure(Problem.HA_ERROR, "Home Assistant: " + m.optString("type"));
        }

        JSONObject next() throws Exception {
            String m = in.poll(WAIT, TimeUnit.MILLISECONDS);
            if (m == null) throw new Failure(Problem.HA_SILENT, "no answer from Home Assistant");
            if (m.equals(CLOSED)) {
                in.offer(CLOSED);
                throw new Failure(closeProblem, closeReason);
            }
            return new JSONObject(m);
        }

        void send(JSONObject m) throws Failure {
            if (!ws.send(m.toString()))
                throw new Failure(Problem.HA_CLOSED, "Home Assistant closed the connection");
        }

        /** Sends a command and returns its result; an error result is thrown. */
        JSONObject call(JSONObject m) throws Exception {
            Object r = result(m);
            return r instanceof JSONObject ? (JSONObject) r : new JSONObject();
        }


        private Object result(JSONObject m) throws Exception {
            int n = ++next;
            m.put("id", n);
            send(m);
            long until = System.currentTimeMillis() + WAIT;
            while (System.currentTimeMillis() < until) {
                JSONObject r = next();
                if (r.optInt("id") != n) continue;
                if (r.optBoolean("success")) return r.opt("result");
                JSONObject e = r.optJSONObject("error");
                String code = e == null ? "" : e.optString("code");
                String why = e == null ? "" : e.optString("message");
                throw new Failure(Problem.HA_ERROR, m.optString("type") + ": " + code + " " + why);
            }
            throw new Failure(Problem.HA_SILENT, "no answer from Home Assistant");
        }

        void close() {
            ws.cancel();
        }

        private volatile String closeReason = "Home Assistant closed the connection";
        private volatile Problem closeProblem = Problem.HA_CLOSED;

        @Override
        public void onMessage(WebSocket w, String text) {
            in.offer(text);
        }

        @Override
        public void onClosed(WebSocket w, int code, String reason) {
            in.offer(CLOSED);
        }

        @Override
        public void onFailure(WebSocket w, Throwable t, Response r) {
            if (r != null) {
                closeProblem = Problem.HA_HTTP;
                closeReason = String.valueOf(r.code());
            } else {
                closeProblem = network(t, Problem.HA_CLOSED);
                closeReason = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            }
            in.offer(CLOSED);
        }
    }

    // ---------------------------------------------------------------- tunnel

    private final class Tunnel extends WebSocketListener {
        WebSocket ws;
        final CountDownLatch welcome = new CountDownLatch(1), closed = new CountDownLatch(1);
        volatile String refused;
        volatile Problem problem = Problem.REFUSED;
        volatile int port;
        volatile JSONArray kiosks = new JSONArray();
        String session;
        volatile long validated;
        /** The keepalive waiting for its pong. */
        volatile CountDownLatch pong;
        /** The secret to resume a tunnel that broke with, empty for a new one. */
        String resume = "";
        /** Up after the welcome; resumed when it took over the streams of one that broke. */
        volatile boolean up, resumed;
        /** This side closes it on purpose: its streams go with it. */
        volatile boolean leaving;

        @Override
        public void onOpen(WebSocket w, Response r) {
            ws = w;
            JSONObject hello =
                    Wire.obj(
                            "type", "hello",
                            "id", id,
                            "name", name,
                            "version", version,
                            "tls", tls,
                            "token", helloToken.get(),
                            "resume", resume);
            if (!resume.isEmpty()) {
                JSONObject got = new JSONObject();
                try {
                    for (Stream s : streams.values()) got.put(String.valueOf(s.sid), s.got.get());
                    hello.put("got", got);
                } catch (org.json.JSONException ignored) {
                }
            }
            w.send(hello.toString());
        }

        @Override
        public void onMessage(WebSocket w, String text) {
            try {
                JSONObject m = new JSONObject(text);
                switch (m.optString("type")) {
                    case "welcome":
                        port = m.optInt("port");
                        kiosks = m.optJSONArray("kiosks") == null ? new JSONArray() : m.getJSONArray("kiosks");
                        welcomed(this, m);
                        welcome.countDown();
                        break;
                    case "pong":
                        CountDownLatch p = pong;
                        if (p != null) p.countDown();
                        break;
                    case "kiosks":
                        kiosks = m.optJSONArray("kiosks") == null ? new JSONArray() : m.getJSONArray("kiosks");
                        listener.changed();
                        break;
                    case "error":
                        refused = m.optString("message");
                        problem = "wrong intercom key".equals(refused) ? Problem.KEY : Problem.REFUSED;
                        welcome.countDown();
                        break;
                    default:
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public void onMessage(WebSocket w, ByteString bytes) {
            if (bytes.size() < 5) {
                w.close(1002, "short frame");
                return;
            }
            byte type = bytes.getByte(0);
            int sid =
                    ((bytes.getByte(1) & 255) << 24)
                            | ((bytes.getByte(2) & 255) << 16)
                            | ((bytes.getByte(3) & 255) << 8)
                            | (bytes.getByte(4) & 255);
            byte[] payload = bytes.substring(5).toByteArray();
            Stream s = streams.get(sid);
            switch (type) {
                case OPEN:
                    incoming(sid, new String(payload, StandardCharsets.UTF_8));
                    break;
                case OPENED:
                    if (s != null) s.opened.complete(true);
                    break;
                case DATA:
                    if (s != null) {
                        long n = s.got.addAndGet(payload.length);
                        if (n - s.ackSent >= ACK_EVERY) ack(s);
                        s.deliver(payload);
                    }
                    break;
                case ACK:
                    if (s != null && payload.length == 8) s.acked(ByteBuffer.wrap(payload).getLong());
                    break;
                case CLOSE:
                    if (s != null) s.remoteClose();
                    break;
                default:
            }
        }

        /** The gateway closes on purpose: the close is answered, and nothing is resumed. */
        @Override
        public void onClosing(WebSocket w, int code, String reason) {
            w.close(1000, null);
            end(null, false);
        }

        @Override
        public void onClosed(WebSocket w, int code, String reason) {
            end(null, false);
        }

        @Override
        public void onFailure(WebSocket w, Throwable t, Response r) {
            String why = r != null ? "gateway: HTTP " + r.code() : t.getMessage();
            end(why == null ? "tunnel failed" : why, r == null);
        }

        /** @param broke whether the connection broke rather than was closed */
        private void end(String why, boolean broke) {
            if (refused == null && welcome.getCount() > 0 && why != null) {
                refused = why;
                problem = Problem.GATEWAY_FAILED;
            }
            // Decided before the latches open: the relay's thread then closes the session and
            // must find the streams kept. A tunnel another took over has no say about them.
            Tunnel now = current;
            boolean mine = now == null || now == this;
            boolean keep = mine && broke && up && !leaving && running;
            if (keep) {
                lostAt = System.currentTimeMillis();
                log.accept("relay: tunnel lost, keeping " + streams.size() + " streams to resume");
                LATER.schedule(RelayClient.this::forgetLost, RESUME_MS + 1_000, TimeUnit.MILLISECONDS);
            }
            welcome.countDown();
            closed.countDown();
            // While a broken tunnel's streams wait to be resumed, a try that fails takes nothing
            // with it: the next try may still make it, and forgetLost ends the wait.
            if (mine && !keep && lostAt == 0) dropAll(null);
        }

        /** A kiosk connects to this phone: the stream goes to the app's own server. */
        /** @param from the kiosk's address, as the gateway names it */
        private void incoming(int sid, String from) {
            if (sid % 2 != 0 || streams.containsKey(sid) || streams.size() >= MAX_STREAMS) {
                sendQuiet(CLOSE, sid, new byte[0]);
                return;
            }
            Stream s = new Stream(sid);
            streams.put(sid, s);
            try {
                pool.execute(
                        () -> {
                            Socket c = new Socket();
                            try {
                                c.connect(new InetSocketAddress("127.0.0.1", localPort), 3000);
                                // Known before the kiosk's request can arrive, which waits for
                                // the opened.
                                s.source = c.getLocalPort();
                                sources.put(s.source, from);
                                send(OPENED, sid, new byte[0], 0, 0);
                            } catch (Exception e) {
                                try {
                                    c.close();
                                } catch (IOException ignored) {
                                }
                                s.drop(true);
                                return;
                            }
                            s.pump(c);
                        });
            } catch (Exception e) {
                s.drop(true);
            }
        }

        /** Opens a stream to a kiosk for the SOCKS proxy; null when the gateway refuses it. */
        Stream outgoing(String target) throws Exception {
            int sid;
            synchronized (streams) {
                if (streams.size() >= MAX_STREAMS) return null;
                do {
                    lastId = lastId >= Integer.MAX_VALUE - 2 ? 1 : lastId + 2;
                } while (streams.containsKey(lastId));
                sid = lastId;
            }
            Stream s = new Stream(sid);
            streams.put(sid, s);
            byte[] t = target.getBytes(StandardCharsets.UTF_8);
            try {
                send(OPEN, sid, t, 0, t.length);
            } catch (IOException e) {
                s.drop(false);
                throw e;
            }
            Boolean ok;
            try {
                ok = s.opened.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                ok = false;
            }
            if (!ok) {
                s.drop(true);
                return null;
            }
            return s;
        }

        void send(byte type, int sid, byte[] b, int off, int len) throws IOException {
            try {
                while (ws.queueSize() > SEND_QUEUE_LIMIT) {
                    if (closed.getCount() == 0) throw new IOException("tunnel closed");
                    Thread.sleep(5);
                }
            } catch (InterruptedException e) {
                throw new IOException("interrupted");
            }
            ByteBuffer frame = ByteBuffer.allocate(5 + len).put(type).putInt(sid).put(b, off, len);
            if (!ws.send(ByteString.of(frame.array()))) throw new IOException("tunnel closed");
        }

        void sendQuiet(byte type, int sid, byte[] b) {
            try {
                send(type, sid, b, 0, b.length);
            } catch (IOException ignored) {
            }
        }
    }

    /** One TCP connection carried in the tunnel. */
    private final class Stream {
        private final int sid;
        private final BlockingQueue<byte[]> in = new LinkedBlockingQueue<>();
        /** Bytes in {@link #in}, at most {@link #STREAM_QUEUE}. */
        private final AtomicLong pending = new AtomicLong();
        private final AtomicBoolean done = new AtomicBoolean();
        final CompletableFuture<Boolean> opened = new CompletableFuture<>();
        private volatile Socket socket;
        private volatile boolean peerClosed;
        private final byte[] end = new byte[0];
        /** The local port in {@link #sources}, 0 for none. */
        volatile int source;
        /** Bytes of the gateway's data that arrived, and what the last ack said. */
        final AtomicLong got = new AtomicLong();
        volatile long ackSent;
        /** Under {@link #out}: data sent and not yet acknowledged, from byte keepFrom on. */
        final ArrayDeque<byte[]> keep = new ArrayDeque<>();
        long keepFrom;

        Stream(int sid) {
            this.sid = sid;
        }

        /** Forgets the kept bytes before byte n; returns how many. Under {@link #out}. */
        long trim(long n) {
            long freed = 0;
            while (!keep.isEmpty()) {
                byte[] k = keep.peekFirst();
                long end = keepFrom + k.length;
                if (end <= n) {
                    keep.pollFirst();
                    keepFrom = end;
                    freed += k.length;
                    continue;
                }
                if (n > keepFrom) {
                    int cut = (int) (n - keepFrom);
                    keep.pollFirst();
                    keep.addFirst(Arrays.copyOfRange(k, cut, k.length));
                    keepFrom = n;
                    freed += cut;
                }
                break;
            }
            return freed;
        }

        /** The gateway's ack: what it got is no longer kept. */
        void acked(long n) {
            synchronized (out) {
                retained -= trim(n);
            }
        }

        /**
         * Bytes from the tunnel. It never waits: the tunnel reads on for the other streams and
         * the pong. A stream whose socket lets too much pile up is closed.
         */
        void deliver(byte[] b) {
            if (done.get()) return;
            if (pending.addAndGet(b.length) > STREAM_QUEUE) {
                log.accept("relay: stream " + sid + " does not keep up, closing it");
                drop(true);
                return;
            }
            in.offer(b);
        }

        /** The other side closed: what it sent before still goes out, then the socket closes. */
        void remoteClose() {
            peerClosed = true;
            opened.complete(false);
            if (socket == null) {
                drop(false);
                return;
            }
            deliver(end);
        }

        /** Carries the stream both ways until either side ends it. */
        void pump(Socket c) {
            socket = c;
            if (done.get()) {
                closeSocket();
                return;
            }
            try {
                pool.execute(
                        () -> {
                            try {
                                OutputStream out = c.getOutputStream();
                                while (!done.get()) {
                                    byte[] b = in.take();
                                    if (b == end) break;
                                    pending.addAndGet(-b.length);
                                    out.write(b);
                                    out.flush();
                                }
                            } catch (Exception ignored) {
                            }
                            drop(true);
                        });
            } catch (Exception e) {
                drop(true);
                return;
            }
            byte[] buf = new byte[CHUNK];
            try {
                InputStream input = c.getInputStream();
                for (int n; (n = input.read(buf)) >= 0; ) if (n > 0) sendData(this, buf, n);
            } catch (Exception ignored) {
            }
            drop(true);
        }

        /** Ends the stream once; tell sends the close to the other side. */
        void drop(boolean tell) {
            if (!done.compareAndSet(false, true)) return;
            streams.remove(sid, this);
            if (source != 0) sources.remove(source);
            opened.complete(false);
            closeSocket();
            in.clear();
            in.offer(end);
            synchronized (out) {
                retained -= trim(Long.MAX_VALUE);
            }
            Tunnel t = current;
            if (tell && !peerClosed && t != null) t.sendQuiet(CLOSE, sid, new byte[0]);
        }

        private void closeSocket() {
            Socket c = socket;
            if (c != null)
                try {
                    c.close();
                } catch (IOException ignored) {
                }
        }
    }

    // ---------------------------------------------------------------- resuming

    /**
     * Sends a stream's bytes. They are kept until the gateway acknowledges them, also while there
     * is no tunnel; an IOException means only that the stream may keep no more.
     */
    private void sendData(Stream s, byte[] b, int n) throws IOException {
        synchronized (out) {
            // A stream drop ended keeps nothing: drop gave back what it kept (it marks the
            // stream done before it takes the lock), and its close went out first.
            if (s.done.get()) return;
            if (retained + n > RETAIN) throw new IOException("too much unacknowledged data");
            s.keep.addLast(Arrays.copyOf(b, n));
            retained += n;
            Tunnel t = current;
            if (t == null || !t.up || t.closed.getCount() == 0) return;
            try {
                t.send(DATA, s.sid, b, 0, n);
            } catch (IOException ignored) {
                // The tunnel is lost: the bytes go again in the next one.
            }
        }
    }

    /**
     * The gateway's welcome: a resumed tunnel takes over the streams the gateway still has and
     * sends again what it did not get, before any new data; any other drops the streams of one
     * that broke.
     */
    private void welcomed(Tunnel t, JSONObject m) {
        synchronized (out) {
            JSONObject got = m.optBoolean("resumed") ? m.optJSONObject("got") : null;
            t.resumed = got != null;
            int carried = 0;
            for (Stream s : streams.values()) {
                String k = String.valueOf(s.sid);
                if (got == null || !got.has(k)) {
                    s.drop(false);
                    continue;
                }
                retained -= s.trim(got.optLong(k));
                s.ackSent = s.got.get();
                for (byte[] b : s.keep) t.sendQuiet(DATA, s.sid, b);
                carried++;
            }
            if (t.resumed) log.accept("relay: tunnel resumed, " + carried + " streams carried over");
            String secret = m.optString("session");
            resumeSecret = secret.isEmpty() ? null : secret;
            lostAt = 0;
            t.up = true;
        }
    }

    /** Tells the gateway how much of a stream arrived. */
    private void ack(Stream s) {
        Tunnel t = current;
        if (t == null || !t.up) return;
        long n = s.got.get();
        t.sendQuiet(ACK, s.sid, ByteBuffer.allocate(8).putLong(n).array());
        s.ackSent = n;
    }

    /** The streams of a tunnel that broke and was not resumed in time go. */
    private void forgetLost() {
        long at = lostAt;
        if (at != 0 && System.currentTimeMillis() - at >= RESUME_MS) dropAll("not resumed in time");
    }

    private void dropAll(String why) {
        lostAt = 0;
        if (why != null && !streams.isEmpty())
            log.accept("relay: " + streams.size() + " streams closed, " + why);
        for (Stream s : streams.values()) s.drop(false);
    }

    // ---------------------------------------------------------------- SOCKS

    private void serveSocks() {
        ServerSocket s = socks;
        while (running) {
            try {
                Socket c = s.accept();
                pool.execute(() -> socks(c));
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    /**
     * One SOCKS connection: version 5, signed in with user name and secret (RFC 1929), CONNECT to
     * IPv4 or a name. Without the secret nothing gets in: other apps on the phone reach 127.0.0.1
     * too.
     */
    private void socks(Socket c) {
        try {
            c.setSoTimeout(10_000);
            DataInputStream in = new DataInputStream(c.getInputStream());
            OutputStream out = c.getOutputStream();
            if (in.readUnsignedByte() != 5) {
                c.close();
                return;
            }
            byte[] methods = new byte[in.readUnsignedByte()];
            in.readFully(methods);
            boolean signIn = false;
            for (byte m : methods) signIn |= m == 2;
            if (!signIn) {
                out.write(new byte[] {5, (byte) 0xFF});
                c.close();
                return;
            }
            out.write(new byte[] {5, 2});
            if (in.readUnsignedByte() != 1) {
                c.close();
                return;
            }
            byte[] user = new byte[in.readUnsignedByte()];
            in.readFully(user);
            byte[] pass = new byte[in.readUnsignedByte()];
            in.readFully(pass);
            boolean ok =
                    MessageDigest.isEqual(user, SOCKS_USER.getBytes(StandardCharsets.US_ASCII))
                            & MessageDigest.isEqual(pass, secret.getBytes(StandardCharsets.US_ASCII));
            out.write(new byte[] {1, (byte) (ok ? 0 : 1)});
            if (!ok) {
                log.accept("relay: a local connection to the tunnel's proxy did not sign in");
                c.close();
                return;
            }
            int v = in.readUnsignedByte(), cmd = in.readUnsignedByte();
            in.readUnsignedByte();
            int atyp = in.readUnsignedByte();
            String host;
            if (atyp == 1) {
                byte[] a = new byte[4];
                in.readFully(a);
                host = InetAddress.getByAddress(a).getHostAddress();
            } else if (atyp == 3) {
                byte[] a = new byte[in.readUnsignedByte()];
                in.readFully(a);
                host = new String(a, StandardCharsets.US_ASCII);
            } else {
                // IPv6 (4) and anything else: the kiosks speak IPv4 only.
                out.write(new byte[] {5, 8, 0, 1, 0, 0, 0, 0, 0, 0});
                c.close();
                return;
            }
            int port = in.readUnsignedShort();
            if (v != 5 || cmd != 1) {
                out.write(new byte[] {5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                c.close();
                return;
            }
            Tunnel t = current;
            Stream s = t == null || state != State.CONNECTED ? null : t.outgoing(host + ":" + port);
            if (s == null) {
                out.write(new byte[] {5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
                c.close();
                return;
            }
            out.write(new byte[] {5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
            c.setSoTimeout(0);
            s.pump(c);
        } catch (Exception e) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }
}
