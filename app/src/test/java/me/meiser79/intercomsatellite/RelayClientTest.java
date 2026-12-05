package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.ByteString;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The relay client against a fake Home Assistant and a fake gateway on one MockWebServer: the
 * sign-in, the ingress session, the hello, and streams in both directions.
 */
public class RelayClientTest {
    private static final String KEY = "relay-schluessel", HA_TOKEN = "good-token", SESSION = "S1";
    private static final String SLUG = "fbee05c1_ks_intercom_gateway";
    private static final String INGRESS = "/api/hassio_ingress/TOK/";

    private final MockWebServer server = new MockWebServer();
    private final BlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
    private final CompletableFuture<JSONObject> hello = new CompletableFuture<>();
    /** Every hello, in order. */
    private final BlockingQueue<JSONObject> hellos = new LinkedBlockingQueue<>();
    /** The fake gateway's secret to resume with, and what it got per stream when resumed. */
    private static final String SECRET = "geheim";
    private volatile JSONObject resumeGot;
    private volatile WebSocket gateway;
    private volatile String cookie = "";
    private volatile String slug = SLUG;
    private volatile String closeReason;
    /** Whether the fake gateway answers the keepalive, as the gateway does since it knows it. */
    private volatile boolean pongs = true;
    /** How many tunnel requests the fake proxy in front of the gateway fails with 502. */
    private final java.util.concurrent.atomic.AtomicInteger failTunnels = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger haOpen = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.List<String> commands = new java.util.concurrent.CopyOnWriteArrayList<>();
    private RelayClient client;
    private ServerSocket appServer;
    /** The ports the app's server saw connections come from. */
    private final BlockingQueue<Integer> accepted = new LinkedBlockingQueue<>();

    @Before
    public void setUp() throws IOException {
        server.setDispatcher(
                new Dispatcher() {
                    public MockResponse dispatch(RecordedRequest r) {
                        if ("/api/websocket".equals(r.getPath()))
                            return new MockResponse().withWebSocketUpgrade(new FakeHa());
                        if ((INGRESS + "relay/tunnel").replace("//", "/").equals(r.getPath())) {
                            cookie = r.getHeader("Cookie");
                            if (failTunnels.getAndUpdate(n -> Math.max(0, n - 1)) > 0)
                                return new MockResponse().setResponseCode(502);
                            return new MockResponse().withWebSocketUpgrade(new FakeGateway());
                        }
                        return new MockResponse().setResponseCode(404);
                    }
                });
        server.start();
        // The app's own intercom server: here it sends back what it gets.
        appServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread echo =
                new Thread(
                        () -> {
                            while (!appServer.isClosed()) {
                                try {
                                    Socket c = appServer.accept();
                                    accepted.offer(c.getPort());
                                    new Thread(() -> echo(c)).start();
                                } catch (IOException e) {
                                    return;
                                }
                            }
                        });
        echo.setDaemon(true);
        echo.start();
    }

    @After
    public void tearDown() throws IOException {
        if (client != null) client.stop();
        appServer.close();
        server.shutdown();
    }

    private static void echo(Socket c) {
        try (Socket s = c) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] b = new byte[1024];
            for (int n; (n = in.read(b)) >= 0; ) out.write(b, 0, n);
        } catch (IOException ignored) {
        }
    }

    private RelayClient start(String haToken, String key) throws IOException {
        Wire wire = new Wire(key);
        client =
                new RelayClient(
                        server.url("/").toString(),
                        haToken,
                        "phone-1",
                        "Pixel",
                        "test",
                        false,
                        appServer.getLocalPort(),
                        () -> wire.token("relay", "phone-1"),
                        slug,
                        () -> {},
                        m -> {});
        client.start();
        return client;
    }

    private static void await(BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + 10_000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) fail("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    private static byte[] frame(byte type, int id, byte[] payload) {
        return ByteBuffer.allocate(5 + payload.length).put(type).putInt(id).put(payload).array();
    }

    private void send(byte type, int id, String payload) {
        gateway.send(ByteString.of(frame(type, id, payload.getBytes(StandardCharsets.UTF_8))));
    }

    /** The next frame from the phone: type, stream id, payload. */
    private Object[] next() throws InterruptedException {
        byte[] f = frames.poll(10, TimeUnit.SECONDS);
        assertNotNull("no frame from the phone", f);
        ByteBuffer b = ByteBuffer.wrap(f);
        byte type = b.get();
        int id = b.getInt();
        return new Object[] {type, id, new String(f, 5, f.length - 5, StandardCharsets.UTF_8)};
    }

    @Test
    public void connectsThroughIngress() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        assertEquals("ingress_session=" + SESSION, cookie);
        JSONObject h = hello.get(5, TimeUnit.SECONDS);
        assertEquals("phone-1", h.getString("id"));
        assertEquals("Pixel", h.getString("name"));
        assertFalse(h.getBoolean("tls"));
        assertEquals(2331, c.port());
        assertEquals(1, c.kiosks().length());
        assertNotNull(c.socketFactory());
    }

    @Test
    public void reportsARejectedToken() throws Exception {
        RelayClient c = start("bad-token", KEY);
        await(() -> c.state() == RelayClient.State.FAILED, "the failure");
        assertEquals(RelayClient.Problem.TOKEN, c.problem());
        assertNull(c.socketFactory());
    }

    /** The slug is all the app asks Home Assistant about; there is no searching. */
    @Test
    public void asksOnlyForItsOwnApp() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        assertFalse(commands.contains("get_panels"));
        assertFalse(commands.contains("get_states"));
    }

    @Test
    public void reportsAnUnknownSlug() throws Exception {
        slug = "";
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.FAILED, "the failure");
        assertEquals(RelayClient.Problem.NO_SLUG, c.problem());
    }

    @Test
    public void reportsAMissingGateway() throws Exception {
        slug = "a0d7b954_gone";
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.FAILED, "the failure");
        assertEquals(RelayClient.Problem.NO_GATEWAY, c.problem());
    }

    @Test
    public void reportsAnotherIntercomKey() throws Exception {
        RelayClient c = start(HA_TOKEN, "falscher-schluessel");
        await(() -> c.state() == RelayClient.State.FAILED, "the failure");
        assertEquals(RelayClient.Problem.KEY, c.problem());
    }

    /** At home the tunnel pauses and its sockets go away; away it connects again. */
    @Test
    public void pausesAtHome() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        int tunnels = server.getRequestCount();
        c.setPaused(true);
        await(() -> c.state() == RelayClient.State.PAUSED, "the pause");
        await(() -> closeReason != null, "the close frame");
        assertEquals("paused, kiosks reached directly", closeReason);
        assertNull(c.socketFactory());
        assertEquals(0, c.port());
        Thread.sleep(300);
        assertEquals("connected while paused", tunnels, server.getRequestCount());
        c.setPaused(false);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
        assertEquals(2331, c.port());
    }

    /** A kiosk calling the phone: the gateway's stream reaches the app's own server. */
    @Test
    public void carriesIncomingStreams() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        send(RelayClient.OPEN, 2, "");
        Object[] f = next();
        assertEquals(RelayClient.OPENED, f[0]);
        assertEquals(2, f[1]);
        send(RelayClient.DATA, 2, "GET /api/intercom/identity");
        StringBuilder got = new StringBuilder();
        while (got.length() < "GET /api/intercom/identity".length()) {
            f = next();
            assertEquals(RelayClient.DATA, f[0]);
            assertEquals(2, f[1]);
            got.append(f[2]);
        }
        assertEquals("GET /api/intercom/identity", got.toString());
        send(RelayClient.CLOSE, 2, "");
    }

    /**
     * The gateway names the kiosk behind its stream; the phone knows it by the port its own
     * connection comes from, until the stream ends.
     */
    @Test
    public void knowsWhichKioskAStreamComesFrom() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
        Integer port = accepted.poll(5, TimeUnit.SECONDS);
        assertNotNull(port);
        assertEquals("10.0.0.5", c.sourceOf(port));
        send(RelayClient.CLOSE, 2, "");
        await(() -> c.sourceOf(port).isEmpty(), "the stream to be forgotten");
        assertEquals("", c.sourceOf(1));
    }

    /** The phone calling a kiosk: an HTTP request on the tunnel's sockets goes into the tunnel. */
    @Test
    public void carriesOutgoingStreams() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        OkHttpClient http =
                new OkHttpClient.Builder()
                        .socketFactory(c.socketFactory())
                        .dns(RelayClient.NAMES)
                        .proxy(java.net.Proxy.NO_PROXY)
                        .readTimeout(10, TimeUnit.SECONDS)
                        .build();
        CompletableFuture<String> body = new CompletableFuture<>();
        new Thread(
                        () -> {
                            try (Response r =
                                    http.newCall(
                                                    new Request.Builder()
                                                            .url("http://10.0.0.5:2324/api/intercom/identity")
                                                            .build())
                                            .execute()) {
                                body.complete(r.body().string());
                            } catch (Exception e) {
                                body.completeExceptionally(e);
                            }
                        })
                .start();

        Object[] f = next();
        assertEquals(RelayClient.OPEN, f[0]);
        int id = (int) f[1];
        assertEquals(1, id % 2);
        assertEquals("10.0.0.5:2324", f[2]);
        send(RelayClient.OPENED, id, "");
        StringBuilder request = new StringBuilder();
        while (!request.toString().contains("\r\n\r\n")) {
            f = next();
            assertEquals(RelayClient.DATA, f[0]);
            request.append(f[2]);
        }
        assertTrue(request.toString().startsWith("GET /api/intercom/identity HTTP/1.1"));
        send(
                RelayClient.DATA,
                id,
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
        send(RelayClient.CLOSE, id, "");
        assertEquals("ok", body.get(10, TimeUnit.SECONDS));

        // A target the gateway refuses fails the request.
        CompletableFuture<Throwable> refused = new CompletableFuture<>();
        new Thread(
                        () -> {
                            try (Response r =
                                    http.newCall(
                                                    new Request.Builder()
                                                            .url("http://10.0.0.9:22/")
                                                            .build())
                                            .execute()) {
                                refused.complete(null);
                            } catch (Exception e) {
                                refused.complete(e);
                            }
                        })
                .start();
        do f = next(); // the first stream's close may come first: OkHttp closes it too
        while (f[0].equals(RelayClient.CLOSE) && (int) f[1] == id);
        assertEquals(RelayClient.OPEN, f[0]);
        send(RelayClient.CLOSE, (int) f[1], "not a kiosk");
        assertNotNull("the refused request succeeded", refused.get(10, TimeUnit.SECONDS));
    }

    /**
     * Once the tunnel is up, the connection to Home Assistant closes, so its pings every minute
     * do not wake the phone; the keepalive signs in anew to confirm the session.
     */
    @Test
    public void keepaliveConfirmsTheSessionWithAShortSignIn() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        await(() -> haOpen.get() == 0, "Home Assistant's connection to close");
        c.keepalive();
        assertFalse(commands.contains("supervisor/ingress/validate_session"));
        c.validateEvery = 0;
        c.keepalive();
        assertTrue(commands.contains("supervisor/ingress/validate_session"));
        await(() -> haOpen.get() == 0, "the short sign-in to end");
        assertEquals(RelayClient.State.CONNECTED, c.state());
    }

    /** A gateway that does not answer the keepalive: the tunnel is gone. */
    @Test
    public void silentKeepaliveOpensTheTunnelAnew() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        c.keepalive();
        int tunnels = server.getRequestCount();
        pongs = false;
        c.keepalive();
        await(() -> server.getRequestCount() > tunnels, "a new tunnel");
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
    }

    /** On a new network the tunnel is opened anew at once. */
    @Test
    public void reconnectsOnANewNetwork() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        int tunnels = server.getRequestCount();
        c.reconnect();
        await(() -> server.getRequestCount() > tunnels, "a new tunnel");
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
    }

    /** Reads the stream's data frames until want arrived; acks on the way are left out. */
    private String data(int id, String want) throws InterruptedException {
        StringBuilder got = new StringBuilder();
        while (got.length() < want.length()) {
            Object[] f = next();
            if ((byte) f[0] == RelayClient.ACK) continue;
            assertEquals(RelayClient.DATA, f[0]);
            assertEquals(id, f[1]);
            got.append(f[2]);
        }
        return got.toString();
    }

    /**
     * A tunnel that breaks keeps its streams: the next one resumes it, says what arrived and
     * sends again what the gateway did not get; the app's own connection stays.
     */
    @Test
    public void resumesABrokenTunnel() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        assertEquals("", hellos.take().getString("resume"));
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
        Integer port = accepted.poll(5, TimeUnit.SECONDS);
        assertNotNull(port);
        send(RelayClient.DATA, 2, "ping");
        assertEquals("ping", data(2, "ping"));

        // The gateway got none of it: the echo is lost with the tunnel, cut by a new network.
        resumeGot = new JSONObject().put("2", 0);
        c.reconnect();
        JSONObject again = hellos.poll(10, TimeUnit.SECONDS);
        assertNotNull("no second hello", again);
        assertEquals(SECRET, again.getString("resume"));
        assertEquals(4, again.getJSONObject("got").getLong("2"));
        assertEquals("ping", data(2, "ping"));
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
        send(RelayClient.DATA, 2, "more");
        assertEquals("more", data(2, "more"));
        assertNull("a new connection to the app's server", accepted.poll(200, TimeUnit.MILLISECONDS));
    }

    /**
     * A try to resume that fails, e.g. with a 502 from a proxy while the network changes, keeps
     * the streams: the next try resumes them.
     */
    @Test
    public void aFailedTryToResumeKeepsTheStreams() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        hellos.take();
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
        assertNotNull(accepted.poll(5, TimeUnit.SECONDS));
        send(RelayClient.DATA, 2, "ping");
        assertEquals("ping", data(2, "ping"));

        resumeGot = new JSONObject().put("2", 4);
        failTunnels.set(1);
        c.reconnect();
        JSONObject again = hellos.poll(20, TimeUnit.SECONDS);
        assertNotNull("no hello after the failed try", again);
        assertEquals(SECRET, again.getString("resume"));
        assertTrue("stream 2 given up", again.getJSONObject("got").has("2"));
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
        send(RelayClient.DATA, 2, "more");
        assertEquals("more", data(2, "more"));
    }

    /** Only who knows the secret gets through the tunnel's proxy: other apps reach 127.0.0.1 too. */
    @Test
    public void theProxyWantsTheSecret() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        int port = ((RelayClient.Sockets) c.socketFactory()).port();

        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(new byte[] {5, 1, 0}); // no authentication
            InputStream in = s.getInputStream();
            assertEquals(5, in.read());
            assertEquals(0xFF, in.read());
        }
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[] {5, 1, 2});
            assertEquals(5, in.read());
            assertEquals(2, in.read());
            out.write(new byte[] {1, 5, 'r', 'e', 'l', 'a', 'y', 5, 'g', 'u', 'e', 's', 's'});
            assertEquals(1, in.read());
            assertEquals(1, in.read());
        }
        try (Socket s = new Socket("127.0.0.1", port)) { // SOCKS 4
            s.setSoTimeout(5000);
            s.getOutputStream().write(new byte[] {4, 1, 9, 4, 10, 0, 0, 5, 0});
            assertEquals(-1, s.getInputStream().read());
        }
        assertNull("a stream was opened", frames.poll(300, TimeUnit.MILLISECONDS));
    }

    /** A gateway that does not resume: the streams of the broken tunnel are closed. */
    @Test
    public void dropsTheStreamsWhenNotResumed() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        hellos.take();
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
        resumeGot = null;
        c.reconnect();
        JSONObject again = hellos.poll(10, TimeUnit.SECONDS);
        assertNotNull("no second hello", again);
        assertEquals(SECRET, again.getString("resume"));
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel again");
        // The stream is gone: data for it goes nowhere, and a new one with its id is taken.
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
    }

    /** A tunnel the gateway closes on purpose is not resumed. */
    @Test
    public void aClosedTunnelIsNotResumed() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        hellos.take();
        gateway.close(1000, "the intercom connected again");
        JSONObject again = hellos.poll(10, TimeUnit.SECONDS);
        assertNotNull("no second hello", again);
        assertEquals("", again.getString("resume"));
    }

    /** The phone acknowledges what arrived, after 64 KB at the latest. */
    @Test
    public void acknowledges() throws Exception {
        RelayClient c = start(HA_TOKEN, KEY);
        await(() -> c.state() == RelayClient.State.CONNECTED, "the tunnel");
        send(RelayClient.OPEN, 2, "10.0.0.5");
        assertEquals(RelayClient.OPENED, next()[0]);
        String chunk = "x".repeat(30_000);
        for (int i = 0; i < 3; i++) send(RelayClient.DATA, 2, chunk);
        long acked = 0;
        while (acked == 0) {
            Object[] f = next();
            if ((byte) f[0] == RelayClient.ACK)
                acked = ByteBuffer.wrap(((String) f[2]).getBytes(StandardCharsets.ISO_8859_1)).getLong();
        }
        assertTrue("acked " + acked, acked >= RelayClient.ACK_EVERY);
    }

    @Test
    public void checksTheUrl() {
        assertTrue(RelayClient.validUrl("https://ha.example.org"));
        assertFalse(RelayClient.validUrl("ha.example.org"));
        // The token would cross the internet in plain text.
        assertFalse(RelayClient.validUrl("http://ha.example.org"));
    }

    /** Home Assistant's WebSocket API as far as the relay uses it. */
    private final class FakeHa extends WebSocketListener {
        @Override
        public void onOpen(WebSocket ws, Response r) {
            haOpen.incrementAndGet();
            ws.send("{\"type\":\"auth_required\",\"ha_version\":\"2026.12.0\"}");
        }

        @Override
        public void onClosing(WebSocket ws, int code, String reason) {
            ws.close(1000, null);
        }

        @Override
        public void onClosed(WebSocket ws, int code, String reason) {
            haOpen.decrementAndGet();
        }

        @Override
        public void onFailure(WebSocket ws, Throwable t, Response r) {
            haOpen.decrementAndGet();
        }

        @Override
        public void onMessage(WebSocket ws, String text) {
            try {
                JSONObject m = new JSONObject(text);
                String type = m.getString("type");
                if (type.equals("auth")) {
                    ws.send(
                            HA_TOKEN.equals(m.getString("access_token"))
                                    ? "{\"type\":\"auth_ok\"}"
                                    : "{\"type\":\"auth_invalid\",\"message\":\"Invalid access token or password\"}");
                    return;
                }
                commands.add(type);
                Object result;
                switch (type) {
                    case "supervisor/ingress/info":
                        if (!SLUG.equals(m.getString("slug"))) {
                            ws.send(Wire.obj("id", m.getInt("id"), "type", "result", "success", false,
                                    "error", Wire.obj("code", "unknown_error", "message", "Addon is not installed")).toString());
                            return;
                        }
                        result = Wire.obj("slug", m.getString("slug"), "ingress_url", INGRESS);
                        break;
                    case "supervisor/ingress/session":
                        result = Wire.obj("session", SESSION);
                        break;
                    case "supervisor/ingress/validate_session":
                        result = new JSONObject();
                        break;
                    default:
                        ws.send(
                                Wire.obj(
                                                "id", m.getInt("id"),
                                                "type", "result",
                                                "success", false,
                                                "error", Wire.obj("code", "unknown_command"))
                                        .toString());
                        return;
                }
                ws.send(
                        Wire.obj("id", m.getInt("id"), "type", "result", "success", true, "result", result)
                                .toString());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    /** The gateway's tunnel: checks the hello and records the phone's frames. */
    private final class FakeGateway extends WebSocketListener {
        /** Like the real gateway, it answers the phone's close and ends the connection. */
        @Override
        public void onClosing(WebSocket ws, int code, String reason) {
            closeReason = reason;
            ws.close(1000, null);
        }

        @Override
        public void onMessage(WebSocket ws, String text) {
            try {
                JSONObject m = new JSONObject(text);
                if ("ping".equals(m.optString("type"))) {
                    if (pongs) ws.send("{\"type\":\"pong\"}");
                    return;
                }
                hello.complete(m);
                hellos.add(m);
                if (new Wire(KEY).verify(m.getString("token"), "relay") == null) {
                    ws.send("{\"type\":\"error\",\"message\":\"wrong intercom key\"}");
                    ws.close(1000, null);
                    return;
                }
                gateway = ws;
                JSONObject welcome =
                        new JSONObject(
                                "{\"type\":\"welcome\",\"gateway\":\"g1\",\"version\":\"test\",\"port\":2331,"
                                        + "\"kiosks\":[{\"id\":\"a1b2\",\"name\":\"Flur\",\"address\":\"10.0.0.5\",\"port\":2324,\"tls\":false}]}");
                // Like the gateway since it can resume: a session for who asks, and on resume
                // what it got.
                welcome.put("session", SECRET);
                if (SECRET.equals(m.optString("resume")) && resumeGot != null)
                    welcome.put("resumed", true).put("got", resumeGot);
                ws.send(welcome.toString());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void onMessage(WebSocket ws, ByteString bytes) {
            frames.add(bytes.toByteArray());
        }
    }
}
