package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import okhttp3.*;

import org.json.JSONObject;
import org.junit.*;

import java.util.concurrent.*;

/**
 * A call to a kiosk that takes resume: a voice link lost without an end keeps the call, the phone
 * sends resume and opens the audio socket again; a kiosk that ended the call ends it here too.
 */
public class EngineResumeTest {
    Engine engine;
    AudioPipe audio;
    IntercomServer phone, kiosk;
    OkHttpClient client = new OkHttpClient();
    Wire kioskWire = new Wire("shared");
    final BlockingQueue<IntercomServer.Link> kioskLinks = new LinkedBlockingQueue<>();
    final BlockingQueue<JSONObject> resumes = new LinkedBlockingQueue<>();
    volatile JSONObject invitation;
    /** What the kiosk answers to resume: its status and HTTP code. */
    volatile String resumeStatus = "resumed";
    volatile int resumeCode = 200;
    Peer target;

    @Before
    public void setup() throws Exception {
        Config config = mock(Config.class);
        when(config.key()).thenReturn("shared");
        when(config.id()).thenReturn("phone");
        when(config.name()).thenReturn("Phone");
        audio = mock(AudioPipe.class);
        audio.microphoneAvailable = true;
        engine = new Engine(null, new TestMessages(), config, () -> {}, audio);
        engine.running = true;
        engine.localNetwork = () -> true;
        phone = new IntercomServer(0, engine, false, false);
        phone.start(15000, true);
        kiosk =
                new IntercomServer(
                        0,
                        new IntercomServer.Listener() {
                            public JSONObject identity(String host, int port) {
                                return Wire.obj("id", "kiosk", "resume", true);
                            }

                            public JSONObject incoming(JSONObject b, String t, String h) {
                                invitation = b;
                                return Wire.obj("status", "ringing");
                            }

                            public JSONObject signal(String id, JSONObject b, String t, String h) {
                                if (b.optString("action").equals("resume")) {
                                    resumes.add(b);
                                    return Wire.obj(
                                            "code", resumeCode, "status", resumeStatus, "state",
                                            "in_call");
                                }
                                return Wire.obj("ok", kioskWire.verify(t, id) != null);
                            }

                            public boolean allowAudio(String id, String t, String h) {
                                return kioskWire.verify(t, id) != null;
                            }

                            public void attach(String id, IntercomServer.Link l) {
                                kioskLinks.add(l);
                            }

                            public void message(
                                    String id, IntercomServer.Link l, String t, byte[] b) {}

                            public void disconnected(String id, IntercomServer.Link l) {}
                        },
                        false,
                        false);
        kiosk.start(15000, true);
        target = new Peer("127.0.0.1", kiosk.getListeningPort(), false);
        target.id = "kiosk";
        target.name = "Kiosk";
        target.ready = true;
        target.resume = true;
        engine.peers.put(target.addressKey(), target);
    }

    @After
    public void cleanup() {
        engine.stop();
        phone.stop();
        kiosk.stop();
        client.dispatcher().executorService().shutdownNow();
        client.connectionPool().evictAll();
    }

    /** The phone calls the kiosk, the kiosk answers and takes the audio socket. */
    IntercomServer.Link connected() throws Exception {
        engine.call(target);
        awaitState("calling");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (invitation == null && System.nanoTime() < until) Thread.sleep(20);
        assertNotNull(invitation);
        String id = engine.callId;
        try (Response r =
                client.newCall(
                                new Request.Builder()
                                        .url(
                                                "http://127.0.0.1:"
                                                        + phone.getListeningPort()
                                                        + "/api/intercom/call/"
                                                        + id)
                                        .header(
                                                "Authorization",
                                                "Bearer " + kioskWire.token(id, "kiosk"))
                                        .post(
                                                RequestBody.create(
                                                        "{\"action\":\"answer\"}",
                                                        MediaType.get("application/json")))
                                        .build())
                        .execute()) {
            assertEquals(200, r.code());
        }
        IntercomServer.Link l = kioskLinks.poll(10, TimeUnit.SECONDS);
        assertNotNull(l);
        awaitState("in_call");
        return l;
    }

    void awaitState(String state) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!state.equals(engine.state) && System.nanoTime() < until) Thread.sleep(20);
        assertEquals(engine.diagnostics.report(), state, engine.state);
    }

    @Test
    public void callSaysItReconnectsToAKioskThatTakesResume() throws Exception {
        connected();
        assertTrue(invitation.getJSONObject("from").getBoolean("reconnects"));
        assertTrue(engine.resumable);
    }

    @Test
    public void lostVoiceLinkIsResumedAndOpenedAgain() throws Exception {
        IntercomServer.Link first = connected();
        String id = engine.callId;
        first.close(); // no end: the link died
        JSONObject resume = resumes.poll(10, TimeUnit.SECONDS);
        assertNotNull(engine.diagnostics.report(), resume);
        assertEquals(engine.port(), resume.getJSONObject("from").getInt("port"));
        assertFalse(resume.getJSONObject("from").getBoolean("tls"));
        IntercomServer.Link second = kioskLinks.poll(10, TimeUnit.SECONDS);
        assertNotNull(engine.diagnostics.report(), second);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (engine.reconnecting && System.nanoTime() < until) Thread.sleep(20);
        assertFalse(engine.reconnecting);
        assertEquals("in_call", engine.state);
        assertEquals(id, engine.callId);
        assertNotNull(engine.link);
    }

    @Test
    public void callTheKioskEndedEndsHere() throws Exception {
        resumeStatus = "gone";
        resumeCode = 404;
        IntercomServer.Link first = connected();
        first.close();
        assertNotNull(resumes.poll(10, TimeUnit.SECONDS));
        awaitState("idle");
    }

    @Test
    public void endFromTheKioskEndsTheCallWithoutResume() throws Exception {
        IntercomServer.Link first = connected();
        first.text(Wire.obj("type", "end").toString());
        first.close();
        awaitState("idle");
        assertNull(resumes.poll(500, TimeUnit.MILLISECONDS));
    }

    @Test
    public void callFromTheGatewaySayingResumeIsAnsweredWithReconnects() throws Exception {
        Wire gateway = new Wire("shared");
        JSONObject from = Wire.obj("id", "gateway", "name", "Door", "port", 2325, "resume", true);
        JSONObject out =
                engine.incoming(
                        Wire.obj("call", "bridge-1", "kind", "call", "from", from),
                        gateway.token("bridge-1", "gateway"),
                        "127.0.0.1");
        assertTrue(out.toString(), out.getBoolean("reconnects"));
        assertTrue(engine.resumable);
    }

    /**
     * The gateway calls for a bridge from no listed peer: a lost voice link is resumed at the
     * call's own address, and the phone opens the audio socket there.
     */
    @Test
    public void callFromTheGatewayIsResumedAtItsAddress() throws Exception {
        engine.peers.clear();
        Wire gateway = new Wire("shared");
        JSONObject from =
                Wire.obj("id", "gateway", "name", "Door", "port", kiosk.getListeningPort(), "resume",
                        true);
        engine.incoming(
                Wire.obj("call", "bridge-3", "kind", "call", "from", from),
                gateway.token("bridge-3", "gateway"),
                "127.0.0.1");
        awaitState("ringing");
        engine.answer();
        CountDownLatch open = new CountDownLatch(1);
        WebSocket first =
                client.newWebSocket(
                        new Request.Builder()
                                .url(
                                        "ws://127.0.0.1:"
                                                + phone.getListeningPort()
                                                + "/api/intercom/audio/bridge-3?token="
                                                + java.net.URLEncoder.encode(
                                                        gateway.token("bridge-3", "gateway"),
                                                        "UTF-8"))
                                .build(),
                        new WebSocketListener() {
                            public void onOpen(WebSocket s, Response r) {
                                open.countDown();
                            }
                        });
        assertTrue(open.await(10, TimeUnit.SECONDS));
        awaitState("in_call");
        first.cancel(); // the link dies, no end
        JSONObject resume = resumes.poll(10, TimeUnit.SECONDS);
        assertNotNull(engine.diagnostics.report(), resume);
        assertNotNull(engine.diagnostics.report(), kioskLinks.poll(10, TimeUnit.SECONDS));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (engine.reconnecting && System.nanoTime() < until) Thread.sleep(20);
        assertFalse(engine.reconnecting);
        assertEquals("in_call", engine.state);
    }

    @Test
    public void callFromAnUnknownCallerIsAnsweredWithoutReconnects() throws Exception {
        Wire gateway = new Wire("shared");
        JSONObject from = Wire.obj("id", "gateway", "name", "Door", "port", 2325);
        JSONObject out =
                engine.incoming(
                        Wire.obj("call", "bridge-2", "kind", "call", "from", from),
                        gateway.token("bridge-2", "gateway"),
                        "127.0.0.1");
        assertFalse(out.toString(), out.optBoolean("reconnects"));
    }

    @Test
    public void kioskWithoutResumeEndsTheCallAtOnce() throws Exception {
        target.resume = false;
        IntercomServer.Link first = connected();
        assertFalse(invitation.getJSONObject("from").getBoolean("reconnects"));
        first.close();
        awaitState("idle");
        assertNull(resumes.poll(500, TimeUnit.MILLISECONDS));
    }
}
