package me.meiser79.intercomsatellite;

import android.content.Context;
import android.os.PowerManager;

import okhttp3.*;

import okio.ByteString;

import org.json.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.*;

final class Engine implements IntercomServer.Listener {
    interface Observer {
        void changed();
    }

    /** A found device that hasn't answered for this long is dropped; mDNS brings it back. */
    static final long STALE_MS = 120000;

    final Config config;
    final Tls tls;
    final Wire wire;
    final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();
    final ExecutorService io = Executors.newFixedThreadPool(4);
    final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    final AudioPipe audio;
    final VideoPipe video;
    final CallDiagnostics diagnostics = new CallDiagnostics();
    final Observer observer;
    volatile String state = "idle", detail = "", callId = "";
    volatile Peer peer;
    /** The last call that rang here and was not taken, counted so each one is reported once. */
    volatile Peer missedPeer;
    volatile int missed;
    volatile boolean outgoing, broadcast, sending, handsFree, speaker = false, running;
    /**
     * Whether a headset, car or watch took the call, through Telecom: it runs hands-free, as
     * Telecom's mute says, and keeps the route Telecom chose.
     */
    volatile boolean answeredRemotely, telecomMuted;
    volatile boolean endedLocally;
    /** Whether the other side takes video, this side's camera sends and the other side's does. */
    volatile boolean peerVideo, cameraOn, farCamera;
    /** When the last video frame arrived, to tell a stalled picture from a slow one. */
    volatile long lastFarFrame;
    /**
     * Whether the kiosk of the call takes it back after the phone's network changed: the phone
     * then sends resume from its new path and opens the call's sockets again.
     */
    volatile boolean resumable;
    /** Whether the voice link of the call is gone and the phone is bringing it back. */
    volatile boolean reconnecting;
    /** The call whose resume is under way, so only one runs at a time. */
    private String resuming = "";
    private volatile VideoLink videoLink;
    private ScheduledFuture<?> videoRetry;
    volatile long since;
    volatile IntercomServer.Link link;
    final ConcurrentHashMap<String, IntercomServer.Link> announcementLinks =
            new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Peer> announcementPeers = new ConcurrentHashMap<>();
    private final Map<String, String> announcementNames = new LinkedHashMap<>(),
            announcementStates = new LinkedHashMap<>();
    volatile String announcementTitle;
    final CallHistory history;
    volatile long started;
    private IntercomServer plain, encrypted;
    private ScheduledFuture<?> timeout;
    private Discovery discovery;
    /** The tunnel through Home Assistant to the gateway, while it is switched on. */
    volatile RelayClient relay;
    /** How many kiosks the relay brings, as the list counts them. */
    volatile int relayKiosks;
    /** Whether the app's window is on screen; kiosks behind the relay are checked only then. */
    private volatile boolean visible;
    /** The gateway's kiosk list as last checked; a new one checks its kiosks again. */
    private String relayListChecked = "";
    private final Context context;
    private PowerManager.WakeLock incomingWake;
    final Messages msg;
    final String appVersion;

    Engine(Context c, Config config, Observer observer) {
        this(c, new Messages(c), config, observer, null);
    }

    Engine(
            Context c,
            Messages messages,
            Config config,
            Observer observer,
            AudioPipe suppliedAudio) {
        this(c, messages, config, observer, suppliedAudio, null);
    }

    Engine(
            Context c,
            Messages messages,
            Config config,
            Observer observer,
            AudioPipe suppliedAudio,
            VideoPipe suppliedVideo) {
        this.context = c;
        this.msg = messages;
        this.appVersion = AppInfo.versionName(c);
        this.announcementTitle = msg.get(R.string.announce_title_all);
        diagnostics.setVersion(appVersion);
        this.config = config;
        this.observer = observer;
        wire = new Wire(config.key());
        tls = new Tls(config);
        history = new CallHistory(config.prefs);
        audio =
                suppliedAudio != null
                        ? suppliedAudio
                        : new AudioPipe(
                                c,
                                new AudioPipe.Sink() {
                                    public void frame(byte[] b) {
                                        if (!sending) return;
                                        if (state.equals("broadcasting")) {
                                            for (IntercomServer.Link l : announcementLinks.values())
                                                l.bytes(b);
                                        } else {
                                            IntercomServer.Link l = link;
                                            if (l != null) l.bytes(b);
                                        }
                                    }

                                    public void failed(String m) {
                                        diagnostics.event(m);
                                        io.execute(() -> finish(m, true));
                                    }

                                    public void routed() {
                                        changed();
                                    }
                                });
        audio.diagnostics(diagnostics);
        video =
                suppliedVideo != null
                        ? suppliedVideo
                        : new VideoPipe(
                                c,
                                new VideoPipe.Sink() {
                                    public void frame(byte[] frame) {
                                        VideoLink l = videoLink;
                                        if (l != null && cameraOn) l.sendFrame(frame);
                                    }

                                    public void requestKey() {
                                        VideoLink l = videoLink;
                                        if (l != null) l.send(Wire.obj("type", "key"));
                                    }

                                    public void failed(String m) {
                                        diagnostics.event("Camera stopped: " + m);
                                        io.execute(() -> camera(false));
                                    }

                                    public void changed() {
                                        Engine.this.changed();
                                    }
                                });
    }

    void start() throws Exception {
        try {
            plain = new IntercomServer(2324, this, false, config.tls());
            plain.start(45000, true);
            if (config.tls()) {
                encrypted = new IntercomServer(2325, this, true, true);
                encrypted.makeSecure(tls.server(), null);
                encrypted.start(45000, true);
            }
            running = true;
            JSONArray saved = new JSONArray(config.prefs.getString("peers", "[]"));
            for (int i = 0; i < saved.length(); i++) {
                JSONObject j = saved.getJSONObject(i);
                Peer p = new Peer(j.getString("host"), j.getInt("port"), j.optBoolean("tls"));
                p.manual = true;
                peers.put(p.addressKey(), p);
            }
            discovery = new Discovery(context, this);
            discovery.start();
            startRelay();
            timer.scheduleWithFixedDelay(
                    () -> tick(!Discovery.localIp().isEmpty()), 1, 20, TimeUnit.SECONDS);
            timer.scheduleWithFixedDelay(
                    () -> {
                        // mDNS finds nothing on mobile data alone.
                        Discovery d = discovery;
                        if (d != null && !Discovery.localIp().isEmpty()) d.again();
                    },
                    60,
                    60,
                    TimeUnit.SECONDS);
            timer.scheduleWithFixedDelay(
                    () -> {
                        IntercomServer.Link l = link;
                        if (l != null) l.ping();
                        for (IntercomServer.Link other : announcementLinks.values()) other.ping();
                    },
                    15,
                    15,
                    TimeUnit.SECONDS);
            changed();
        } catch (Exception e) {
            stop();
            throw e;
        }
    }

    void changed() {
        observer.changed();
    }

    boolean active() {
        return !state.equals("idle");
    }

    int port() {
        return config.tls() ? 2325 : 2324;
    }

    /**
     * This phone as the asking kiosk should see it: in quiet hours that let some kiosks through,
     * those see it ready and the others in do not disturb, as their calls would be answered. A
     * kiosk is known by its address on the network, or through the relay by what the gateway
     * says of the connection; an unknown asker sees do not disturb unless the quiet hours let
     * every kiosk through.
     */
    @Override
    public JSONObject identity(String host, int port) {
        String kiosk = kioskAt(host, port);
        return Wire.obj(
                "id",
                config.id(),
                "name",
                config.name(),
                "version",
                appVersion,
                "enabled",
                running && !config.key().isEmpty(),
                "key",
                Wire.fingerprint(config.key()),
                "dnd",
                kiosk.isEmpty() ? config.advertisedDnd() : config.blocks(kiosk),
                "video",
                videoEnabled(),
                "endpoint",
                Wire.obj("port", relayPort() > 0 ? relayPort() : port(), "tls", config.tls()));
    }

    /** The id of the kiosk at this address, through the relay by its port; empty when unknown. */
    String kioskAt(String host, int port) {
        if (host == null || host.isEmpty()) return "";
        if (loopback(host)) {
            RelayClient r = relay;
            host = r == null ? "" : r.sourceOf(port);
            if (host.isEmpty()) return "";
        }
        for (Peer p : peers.values()) if (host.equals(p.host) && !p.id.isEmpty()) return p.id;
        return "";
    }

    /** The port the gateway announces this phone at while the tunnel is up, else 0. */
    int relayPort() {
        RelayClient r = relay;
        return r == null ? 0 : r.port();
    }

    /** This phone as a kiosk should reach it: through the relay, the gateway's port P. */
    private JSONObject self(Peer target) {
        int relayPort = target != null && target.viaRelay ? relayPort() : 0;
        return Wire.obj(
                "id",
                config.id(),
                "name",
                config.name(),
                "address",
                Discovery.localIp(),
                "port",
                relayPort > 0 ? relayPort : port(),
                "version",
                appVersion,
                "tls",
                config.tls(),
                "reconnects",
                target != null && target.resume);
    }

    void found(Peer p) {
        if (config.id().equals(p.id)) return;
        p.seen = System.currentTimeMillis();
        // Found on the network: reached directly from now on, not through the relay. It keeps
        // what the list showed until its check settles, rather than flashing "checking"; mDNS
        // answers only on the same network, so it counts as home at once, and if the check fails
        // after all, the relay comes back.
        peers.compute(
                p.addressKey(),
                (k, old) -> {
                    if (old != null && !old.viaRelay) return old;
                    if (old != null) {
                        p.status = old.status;
                        p.ready = old.ready;
                        p.video = old.video;
                        p.version = old.version;
                    }
                    return p;
                });
        io.execute(() -> probe(peers.get(p.addressKey())));
    }

    void add(String address) throws Exception {
        HttpUrl url = HttpUrl.parse(address.contains("://") ? address : "http://" + address);
        if (url == null
                || !url.username().isEmpty()
                || !url.password().isEmpty()
                || !url.encodedPath().equals("/")
                || url.query() != null)
            throw new Exception(msg.get(R.string.error_address_invalid));
        int port = url.port();
        if (port == 80 || port == 443) port = 2324;
        Peer p = new Peer(url.host(), port, url.isHttps());
        p.manual = true;
        peers.put(p.addressKey(), p);
        savePeers();
        io.execute(() -> probe(p));
    }

    void remove(Peer p) {
        peers.remove(p.addressKey());
        savePeers();
        changed();
    }

    void savePeers() {
        JSONArray a = new JSONArray();
        for (Peer p : peers.values())
            if (p.manual) a.put(Wire.obj("host", p.host, "port", p.adminPort, "tls", p.adminTls));
        config.prefs.edit().putString("peers", a.toString()).apply();
    }

    void refresh() {
        if (!running) return;
        for (Peer p : peers.values()) io.execute(() -> probe(p));
    }

    /**
     * The regular check, every 20 seconds, kept cheap for the battery away from home. Kiosks
     * behind the relay are checked only while the app is on screen: each check goes through the
     * tunnel over mobile data, and the gateway tells of new and gone kiosks by itself. Without a
     * local network (mobile data alone) the kiosks reached directly are not tried at all, only
     * shown as unreachable, which also lets the relay take over at once.
     *
     * @param local whether the phone is on a local network: Wi-Fi, Ethernet or a VPN
     */
    void tick(boolean local) {
        tick(local, visible);
    }

    /** @param relayed whether the kiosks reached through the relay are checked too */
    private void tick(boolean local, boolean relayed) {
        if (!running) return;
        boolean gone = false;
        // On a local network the kiosks from the relay are asked directly now and then too: the
        // phone may be home without a change of network telling it, e.g. when the tunnel came
        // up on mobile data just before the Wi-Fi took over.
        long now = System.currentTimeMillis();
        boolean direct = local && now - askedDirect >= DIRECT_EVERY_MS;
        if (direct) askedDirect = now;
        for (Peer p : peers.values()) {
            if (p.viaRelay) {
                if (relayed) io.execute(() -> probe(p));
                if (direct) io.execute(() -> checkDirect(p));
            } else if (local) {
                io.execute(() -> probe(p));
            } else if (p.ready || p.status != Peer.Status.UNREACHABLE) {
                // Not under the peer's lock: a check still running holds it, and this runs on
                // the timer that also ends calls.
                p.ready = false;
                p.status = Peer.Status.UNREACHABLE;
                gone = true;
            }
        }
        if (gone) {
            updateRelayMode();
            changed();
        }
    }

    /**
     * The phone's default network changed, e.g. it left the Wi-Fi: the kiosks at home are tried
     * at once or shown as unreachable, and the relay comes back on the new network. On a Wi-Fi
     * the kiosks from the relay are first asked directly; back home one answers, the relay
     * pauses, and the tunnel does not come up again only to go down at once. Otherwise it
     * reconnects after {@link #SETTLE_MS}.
     */
    void networkChanged() {
        networkChanged(System.currentTimeMillis());
    }

    /** @param at when the network changed; a change caught up after a call keeps its time */
    private void networkChanged(long at) {
        if (!running) return;
        try {
            // After the check below, which shows the kiosks at home unreachable on mobile data.
            timer.execute(() -> timer.execute(this::moveCall));
            ScheduledFuture<?> before = reconnectLater;
            if (before != null) before.cancel(false);
            reconnectLater =
                    timer.schedule(
                            () -> {
                                RelayClient r = relay;
                                if (r == null) return;
                                // A call keeps its path, e.g. the tunnel over mobile data, which
                                // Android keeps up next to the Wi-Fi; after it, all is caught up.
                                if (active()) {
                                    heldNetwork = true;
                                    heldNetworkAt = at;
                                }
                                // A tunnel opened since, e.g. for a call that moved into it,
                                // runs on the new network already.
                                else if (!r.upSince(at)) r.reconnect();
                            },
                            SETTLE_MS,
                            TimeUnit.MILLISECONDS);
            timer.execute(
                    () -> {
                        boolean local = !Discovery.localIp().isEmpty();
                        Discovery d = discovery;
                        if (d != null && local) d.again();
                        // Not through the old tunnel, which is most likely gone with the network.
                        tick(local, false);
                        if (local)
                            for (Peer p : peers.values())
                                if (p.viaRelay) io.execute(() -> checkDirect(p));
                    });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
        }
    }

    /**
     * Asks the kiosks from the relay directly, one after the other, on a local network; from
     * the keepalive alarm, so a sleeping phone notices it is home too. The regular check does
     * the same for a phone that is awake.
     */
    void checkRelayedDirect() {
        checkRelayedDirect(!Discovery.localIp().isEmpty());
    }

    /** @param local whether the phone is on a local network: Wi-Fi, Ethernet or a VPN */
    void checkRelayedDirect(boolean local) {
        if (!running || !local) return;
        askedDirect = System.currentTimeMillis();
        for (Peer p : peers.values()) if (p.viaRelay) checkDirect(p);
    }

    /** How often the kiosks from the relay are asked directly while on a local network. */
    static final long DIRECT_EVERY_MS = 60_000;

    private volatile long askedDirect;

    /**
     * A change of network, or the relay's pause at home, waits for the end of the call: either
     * would cut the tunnel the call may run through.
     */
    private volatile boolean heldNetwork, heldPause;

    /** When the change of network the call held happened. */
    private volatile long heldNetworkAt;

    /** How long after the end of a call what waited for it is done: the hangup goes first. */
    static final long AFTER_CALL_MS = 2_000;

    /** Does what waited for the end of the call. */
    private void afterCall() {
        boolean network = heldNetwork, pause = heldPause;
        if (!network && !pause) return;
        try {
            timer.schedule(
                    () -> {
                        if (active()) return; // the next call holds it again
                        heldNetwork = heldPause = false;
                        if (network) networkChanged(heldNetworkAt);
                        else updateRelayMode();
                    },
                    AFTER_CALL_MS,
                    TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopped) {
        }
    }

    /** How long after a change of network the kiosks get to answer directly. */
    static final long SETTLE_MS = 4_000;

    private volatile ScheduledFuture<?> reconnectLater;

    /**
     * Asks a kiosk reached through the relay directly at its address; when it answers, it stays
     * in the list as it was, now reached directly, and the relay pauses. That answer counts as
     * its check: kiosks answer one identity request a second from an address, and a check right
     * after would be refused.
     */
    void checkDirect(Peer p) {
        Peer direct = new Peer(p.host, p.adminPort, p.adminTls);
        try {
            String id = get(direct, true, "/api/intercom/identity").optString("id");
            if (!p.viaRelay || p.id.isEmpty() || !p.id.equals(id)) return;
        } catch (Exception e) {
            return;
        }
        android.util.Log.i("IntercomRelay", "relay: " + p.name + " answers directly, pausing");
        p.viaRelay = false;
        p.checked = p.seen = System.currentTimeMillis();
        updateRelayMode();
        changed();
    }

    /** The app's window came on screen or went away; on screen, every kiosk is checked now. */
    void setVisible(boolean on) {
        visible = on;
        if (on) refresh();
    }

    /** A kiosk asked too often answers 429: it is there, the check comes again shortly. */
    static final class Busy extends Exception {
        Busy() {
            super("HTTP 429");
        }
    }

    /** How long a kiosk that answered 429 is given before its check comes again. */
    static final long BUSY_RETRY_MS = 1_200;

    void probe(Peer p) {
        probe(p, false);
    }

    private void probe(Peer p, boolean again) {
        if (p == null || !running) return;
        boolean busy = false, keep = false;
        synchronized (p) {
            if (!again && System.currentTimeMillis() - p.checked < 1500) return;
            p.checked = System.currentTimeMillis();
            // Ready stays as it was while the check runs, so the list doesn't flicker offline.
            boolean ready = false;
            try {
                if (p.adminTls && !checkPin(p, true)) {
                    changed();
                    return;
                }
                JSONObject j = get(p, true, "/api/intercom/identity");
                p.id = j.getString("id");
                p.name = j.optString("name", "");
                p.version = j.optString("version");
                p.video = j.optBoolean("video");
                p.resume = j.optBoolean("resume");
                if (config.id().equals(p.id)) {
                    peers.remove(p.addressKey());
                    return;
                }
                p.seen = System.currentTimeMillis();
                // The same device found at another address before, such as after a new IP address.
                peers.values()
                        .removeIf(o -> o != p && !o.manual && !p.id.isEmpty() && p.id.equals(o.id));
                JSONObject endpoint = j.optJSONObject("endpoint");
                p.port = endpoint == null ? p.adminPort : endpoint.getInt("port");
                p.tls = endpoint == null ? p.adminTls : endpoint.getBoolean("tls");
                if (p.port < 1 || p.port > 65535) throw new Exception("Invalid port");
                if (!j.optBoolean("enabled")) p.status = Peer.Status.OFF;
                else if (!Wire.fingerprint(config.key()).equals(j.optString("key")))
                    p.status = Peer.Status.KEY_MISMATCH;
                else if (p.tls != config.tls()) p.status = Peer.Status.TLS_MISMATCH;
                else if (j.optBoolean("dnd")) p.status = Peer.Status.DND;
                else if (p.tls && !checkPin(p, false)) {
                } else {
                    p.status = Peer.Status.READY;
                    p.ready = ready = true;
                    // Widgets show the kiosk's name and, if it does video, a video button.
                    if (config.remember(p) && context != null) KioskWidget.refreshAll(context);
                }
            } catch (Busy b) {
                // Kiosks answer one identity request a second from an address: another check
                // was just before this one. The kiosk keeps what it showed and is asked once
                // more after a moment; after a second 429 the next regular check tells.
                keep = true;
                busy = !again;
            } catch (Exception e) {
                p.status = Peer.Status.UNREACHABLE;
                // mDNS brings it back once it announces itself again.
                if (!p.manual && !p.viaRelay && System.currentTimeMillis() - p.seen > STALE_MS)
                    peers.remove(p.addressKey(), p);
            } finally {
                if (!keep) p.ready = ready;
            }
        }
        if (busy) {
            try {
                timer.schedule(
                        () -> io.execute(() -> probe(p, true)),
                        BUSY_RETRY_MS,
                        TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Stopping.
            }
            return;
        }
        updateRelayMode();
        changed();
    }

    /**
     * At home, with a kiosk answering directly, the tunnel pauses: the gateway then says goodbye
     * for this phone and the phone's own announcement stands alone. Away, it comes back. During
     * a call the pause waits for its end.
     */
    void updateRelayMode() {
        RelayClient r = relay;
        if (r == null) return;
        boolean home = false;
        for (Peer p : peers.values())
            if (!p.viaRelay && p.ready) {
                home = true;
                break;
            }
        if (home && active() && r.state() != RelayClient.State.PAUSED) {
            heldPause = true;
            return;
        }
        r.setPaused(home);
    }

    /** Puts the gateway's kiosks into the list while the tunnel is up, and takes them out after. */
    private void syncRelayPeers() {
        RelayClient r = relay;
        java.util.Set<String> keep = new java.util.HashSet<>();
        String list = "";
        if (r != null && r.state() == RelayClient.State.CONNECTED) {
            JSONArray kiosks = r.kiosks();
            list = kiosks.toString();
            for (int i = 0; i < kiosks.length(); i++) {
                JSONObject k = kiosks.optJSONObject(i);
                if (k == null || k.optString("address").isEmpty()) continue;
                Peer p = new Peer(k.optString("address"), k.optInt("port", 2324), k.optBoolean("tls"));
                p.id = k.optString("id");
                p.name = k.optString("name");
                p.viaRelay = true;
                p.seen = System.currentTimeMillis();
                String key = p.addressKey();
                keep.add(key);
                Peer old = peers.get(key);
                // A kiosk that answers directly stays direct.
                if (old != null && (old.viaRelay || old.ready)) continue;
                if (old != null) p.manual = old.manual;
                peers.put(key, p);
                io.execute(() -> probe(p));
            }
        }
        peers.values().removeIf(p -> p.viaRelay && !keep.contains(p.addressKey()));
        relayKiosks = keep.size();
        // A new tunnel or a changed list: its kiosks are checked once, in place of the regular
        // check that skips them while the app is not on screen.
        if (!list.equals(relayListChecked)) {
            relayListChecked = list;
            for (Peer p : peers.values()) if (p.viaRelay) io.execute(() -> probe(p));
        }
    }

    /** Where to reach a kiosk whose call came through the tunnel, from 127.0.0.1. */
    private String relayAddress(JSONObject from) {
        RelayClient r = relay;
        JSONArray kiosks = r == null ? new JSONArray() : r.kiosks();
        for (int i = 0; i < kiosks.length(); i++) {
            JSONObject k = kiosks.optJSONObject(i);
            if (k != null && !from.optString("id").isEmpty() && from.optString("id").equals(k.optString("id")))
                return k.optString("address");
        }
        return from.optString("address");
    }

    /** Whether a connection came through the relay, which hands every stream to 127.0.0.1. */
    private static boolean loopback(String host) {
        return "127.0.0.1".equals(host);
    }

    private boolean checkPin(Peer p, boolean admin) throws Exception {
        String current = tls.inspect(p, admin);
        if (!current.equals(tls.saved(p, admin))) {
            p.candidatePin = current;
            p.candidatePort = admin ? p.adminPort : p.port;
            p.status = Peer.Status.CONFIRM_CERT;
            return false;
        }
        p.candidatePin = "";
        return true;
    }

    void trust(Peer p) {
        config.prefs
                .edit()
                .putString("pin:" + p.host + ":" + p.candidatePort, p.candidatePin)
                .apply();
        p.candidatePin = "";
        p.checked = 0;
        io.execute(() -> probe(p));
    }

    private JSONObject get(Peer p, boolean admin, String path) throws Exception {
        OkHttpClient client = tls.client(p, admin);
        try (Response r =
                client.newCall(new Request.Builder().url(p.base(admin) + path).build()).execute()) {
            if (r.code() == 429) throw new Busy();
            if (r.code() != 200) throw new Exception("HTTP " + r.code());
            return new JSONObject(r.body().string());
        } finally {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
    }

    private JSONObject post(Peer p, String path, JSONObject body, String id) throws Exception {
        String[] answer = request(p, path, body, id);
        int code = Integer.parseInt(answer[0]);
        if (code == 403) return Wire.obj("status", "key");
        if (code < 200 || code > 299) throw new IOException("HTTP " + code);
        return new JSONObject(answer[1]);
    }

    /** Posts to a kiosk with a token for the call; returns the HTTP code and the body. */
    private String[] request(Peer p, String path, JSONObject body, String id) throws Exception {
        if (p.tls != config.tls()) throw new Exception("TLS setting mismatch");
        OkHttpClient client = tls.client(p, false);
        try (Response r =
                client.newCall(
                                new Request.Builder()
                                        .url(p.base(false) + path)
                                        .header(
                                                "Authorization",
                                                "Bearer " + wire.token(id, config.id()))
                                        .post(
                                                RequestBody.create(
                                                        body.toString(),
                                                        MediaType.get(
                                                                "application/json; charset=utf-8")))
                                        .build())
                        .execute()) {
            diagnostics.event("Call request answered (HTTP " + r.code() + ")");
            return new String[] {String.valueOf(r.code()), r.body().string()};
        } finally {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
    }

    /** Whether calls here carry video at all. */
    boolean videoEnabled() {
        return config.video();
    }

    /** Whether this device can send video, not only show it. */
    boolean cameraReady() {
        return videoEnabled() && video.hasCamera();
    }

    synchronized void call(Peer target) {
        call(target, false);
    }

    /** Calls a kiosk; with {@code withCamera} the camera goes on once the kiosk rings. */
    synchronized void call(Peer target, boolean withCamera) {
        if (!running || active() || !target.ready) return;
        resetVideo();
        boolean camera = withCamera && target.video && cameraReady();
        diagnostics.clear();
        diagnostics.event("Outgoing call");
        callId = UUID.randomUUID().toString();
        peer = target;
        resumable = target.resume;
        outgoing = true;
        broadcast = false;
        since = 0;
        started = System.currentTimeMillis();
        handsFree = false;
        sending = false;
        speaker = false;
        state = "calling";
        detail = "";
        String id = callId;
        arm(id, 65000, msg.get(R.string.err_no_accept));
        changed();
        io.execute(
                () -> {
                    try {
                        JSONObject body = Wire.obj("call", id, "kind", "call", "from", self(target));
                        if (videoEnabled()) body.put("video", Wire.obj("camera", camera));
                        JSONObject r = post(target, "/api/intercom/call", body, id);
                        String status = r.optString("status");
                        diagnostics.event("Invitation answered: " + reasonForDiagnostics(status));
                        if (!status.equals("ringing") && !status.equals("auto"))
                            endIf(id, reason(status), false);
                        else ringingWithVideo(target, id, r.optBoolean("video"), camera);
                    } catch (Exception e) {
                        diagnostics.error("Sending call", e);
                        endIf(id, msg.get(R.string.err_peer_unreachable), false);
                    }
                });
    }

    /** The kiosk rings; when both take video the caller opens the video socket. */
    private synchronized void ringingWithVideo(Peer target, String id, boolean offered, boolean camera) {
        if (!id.equals(callId) || !videoLive()) return;
        peerVideo = videoEnabled() && offered;
        if (!peerVideo) return;
        diagnostics.event("Kiosk takes video");
        if (camera) camera(true);
        io.execute(() -> connectVideo(target, id));
    }

    synchronized void announce() {
        announce(null, msg.get(R.string.announce_title_all));
    }

    synchronized void announce(Set<String> selected, String title) {
        if (!running || active()) return;
        if (selected != null && (selected.isEmpty() || selected.size() > RoomGroups.MAX_MEMBERS)) {
            detail = msg.get(R.string.toast_select_1_32);
            changed();
            return;
        }
        Map<String, Peer> available = new TreeMap<>();
        for (Peer p : peers.values())
            if (!p.id.isEmpty() && (selected == null || selected.contains(p.id))) {
                Peer previous = available.get(p.id);
                if (previous == null || !previous.ready && p.ready) available.put(p.id, p);
            }
        announcementNames.clear();
        announcementStates.clear();
        Collection<String> ids = selected == null ? available.keySet() : new TreeSet<>(selected);
        ArrayList<Peer> targets = new ArrayList<>();
        for (String id : ids) {
            Peer p = available.get(id);
            if (selected == null
                    && (p == null || !p.ready || targets.size() >= RoomGroups.MAX_MEMBERS))
                continue;
            String name = p == null ? config.peerName(id) : config.display(p);
            if (name == null || name.isEmpty()) name = p == null ? config.unknownKiosk() : p.name;
            announcementNames.put(id, name);
            if (p != null && p.ready) {
                targets.add(p);
                announcementStates.put(id, msg.get(R.string.ann_connecting));
            } else announcementStates.put(
                        id, p == null ? msg.get(R.string.ann_not_found) : msg.get(p.status.label));
        }
        if (targets.isEmpty()) {
            detail = msg.get(R.string.err_no_selected_reachable);
            changed();
            return;
        }
        diagnostics.clear();
        diagnostics.event("Announcement to " + targets.size() + " kiosks");
        callId = UUID.randomUUID().toString();
        peer = null;
        resumable = false;
        outgoing = true;
        broadcast = true;
        since = 0;
        started = System.currentTimeMillis();
        handsFree = false;
        sending = false;
        state = "broadcasting";
        announcementTitle = title;
        updateAnnouncementDetail();
        String id = callId;
        arm(id, 12000, msg.get(R.string.err_no_kiosk_connected));
        changed();
        for (Peer target : targets)
            io.execute(
                    () -> {
                        try {
                            JSONObject reply =
                                    post(
                                            target,
                                            "/api/intercom/call",
                                            Wire.obj(
                                                    "call",
                                                    id,
                                                    "kind",
                                                    "broadcast",
                                                    "from",
                                                    self(target)),
                                            id);
                            if (reply.optString("status").equals("listening")) {
                                synchronized (Engine.this) {
                                    if (id.equals(callId) && state.equals("broadcasting")) {
                                        announcementPeers.put(target.id, target);
                                        connectAnnouncement(target, id);
                                    } else notifyAnnouncementEnd(target, id);
                                }
                            } else
                                announcementFailed(id, target, reason(reply.optString("status")));
                        } catch (Exception e) {
                            announcementFailed(id, target, msg.get(R.string.peer_unreachable));
                        }
                    });
    }

    private void updateAnnouncementDetail() {
        StringBuilder text =
                new StringBuilder(
                        msg.plural(
                                R.plurals.ann_progress,
                                announcementNames.size(),
                                announcementLinks.size(),
                                announcementNames.size()));
        for (String id : announcementNames.keySet())
            text.append("\n")
                    .append(announcementNames.get(id))
                    .append(" · ")
                    .append(announcementStates.get(id));
        detail = text.toString();
    }

    private synchronized void announcementFailed(String id, Peer target, String status) {
        if (!id.equals(callId) || !state.equals("broadcasting")) return;
        announcementPeers.remove(target.id);
        announcementStates.put(target.id, status);
        updateAnnouncementDetail();
        changed();
        boolean pending = announcementStates.containsValue(msg.get(R.string.ann_connecting));
        if (announcementLinks.isEmpty() && !pending) {
            String recipients = detail;
            finish(msg.get(R.string.err_no_more_kiosks), false);
            detail = msg.get(R.string.ann_ended, recipients);
            changed();
        }
    }

    private void notifyAnnouncementEnd(Peer target, String id) {
        io.execute(
                () -> {
                    try {
                        post(target, "/api/intercom/call/" + id, Wire.obj("action", "hangup"), id);
                    } catch (Exception ignored) {
                    }
                });
    }

    private void connectAnnouncement(Peer target, String id) {
        try {
            OkHttpClient client = tls.client(target, false);
            Request request =
                    new Request.Builder()
                            .url(
                                    target.base(false)
                                            + "/api/intercom/audio/"
                                            + id
                                            + "?token="
                                            + URLEncoder.encode(
                                                    wire.token(id, config.id()), "UTF-8"))
                            .build();
            client.newWebSocket(
                    request,
                    new WebSocketListener() {
                        IntercomServer.Link wrapped;

                        void clean() {
                            client.dispatcher().executorService().shutdown();
                            client.connectionPool().evictAll();
                        }

                        public void onOpen(WebSocket s, Response r) {
                            wrapped =
                                    new IntercomServer.Link() {
                                        public void text(String t) {
                                            s.send(t);
                                        }

                                        public void bytes(byte[] b) {
                                            if (s.queueSize() > Wire.FRAME_BYTES * 6L) {
                                                s.cancel();
                                                return;
                                            }
                                            s.send(ByteString.of(b));
                                        }

                                        public void close() {
                                            s.close(1000, "ended");
                                        }

                                        public void ping() {}
                                    };
                            synchronized (Engine.this) {
                                if (!id.equals(callId)
                                        || !state.equals("broadcasting")
                                        || !announcementPeers.containsKey(target.id)) {
                                    wrapped.close();
                                    clean();
                                    return;
                                }
                                announcementLinks.put(target.id, wrapped);
                                if (since == 0) {
                                    try {
                                        audio.start(true);
                                        if (timeout != null) timeout.cancel(false);
                                        since = System.currentTimeMillis();
                                    } catch (Exception e) {
                                        audioFailed(e);
                                        return;
                                    }
                                }
                                announcementStates.put(target.id, msg.get(R.string.status_connected));
                                updateAnnouncementDetail();
                                changed();
                            }
                            wrapped.text(Wire.obj("type", "talk", "on", sending).toString());
                        }

                        public void onMessage(WebSocket s, String message) {
                            try {
                                if (new JSONObject(message).optString("type").equals("end")) {
                                    drop();
                                    s.close(1000, "ended");
                                }
                            } catch (Exception ignored) {
                            }
                        }

                        public void onClosing(WebSocket s, int code, String reason) {
                            drop();
                            s.close(1000, "ended");
                        }

                        public void onClosed(WebSocket s, int code, String reason) {
                            drop();
                            clean();
                        }

                        public void onFailure(WebSocket s, Throwable t, Response r) {
                            drop();
                            clean();
                        }

                        void drop() {
                            synchronized (Engine.this) {
                                if (!id.equals(callId) || !state.equals("broadcasting")) return;
                                if (wrapped != null
                                        && !announcementLinks.remove(target.id, wrapped)) return;
                                announcementFailed(id, target, msg.get(R.string.err_connection_ended));
                            }
                        }
                    });
        } catch (Exception e) {
            announcementFailed(id, target, msg.get(R.string.err_audio_not_connected));
        }
    }

    /**
     * Keeps the CPU awake for a moment after a kiosk calls, so the call rings even when the phone
     * was asleep. Once it rings, the service keeps the CPU awake for the whole call.
     */
    private void wakeForIncoming() {
        if (incomingWake == null) {
            PowerManager pm = context == null ? null : context.getSystemService(PowerManager.class);
            if (pm == null) return;
            incomingWake =
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:incoming");
            incomingWake.setReferenceCounted(false);
        }
        incomingWake.acquire(10_000);
    }

    public synchronized JSONObject incoming(JSONObject body, String token, String host) {
        wakeForIncoming();
        String id = body.optString("call");
        JSONObject from = body.optJSONObject("from");
        if (!Wire.validCallId(id) || from == null)
            return Wire.obj("code", 400, "status", "invalid");
        JSONObject claims = wire.verify(token, id);
        if (claims == null || !claims.optString("from").equals(from.optString("id")))
            return Wire.obj("code", 403, "status", "key");
        if (!running) return Wire.obj("status", "off");
        if (from.optBoolean("tls") != config.tls()) return Wire.obj("code", 409, "status", "tls");
        if (config.blocks(from.optString("id"))) return Wire.obj("status", "dnd");
        if (active()) return Wire.obj("status", "busy");
        boolean relayed = loopback(host) && relay != null;
        Peer incoming = Peer.from(from, relayed ? relayAddress(from) : host);
        incoming.viaRelay = relayed;
        if (relayed && (incoming.host.isEmpty() || loopback(incoming.host)))
            return Wire.obj("code", 400, "status", "invalid");
        if (incoming.port < 1 || incoming.port > 65535)
            return Wire.obj("code", 400, "status", "invalid");
        String kind = body.optString("kind", "call");
        if (!kind.equals("call") && !kind.equals("broadcast"))
            return Wire.obj("code", 400, "status", "invalid");
        if (kind.equals("broadcast") && !config.acceptAnnouncements())
            return Wire.obj("status", "dnd");
        diagnostics.clear();
        diagnostics.event("Incoming call");
        resetVideo();
        JSONObject offer = body.optJSONObject("video");
        peerVideo = kind.equals("call") && videoEnabled() && offer != null;
        if (peerVideo && offer.optBoolean("camera")) {
            farCamera = true;
            video.openFar();
        }
        peer = incoming;
        callId = id;
        outgoing = false;
        broadcast = kind.equals("broadcast");
        // A kiosk that takes resume reports it in its identity; the gateway, whose bridges call
        // from no listed peer, says it in the call.
        resumable = !broadcast && (takesResume(incoming.id) || from.optBoolean("resume"));
        handsFree = false;
        sending = false;
        speaker = broadcast && !audio.headsetConnected();
        since = 0;
        started = System.currentTimeMillis();
        detail = "";
        if (broadcast) {
            state = "listening";
            arm(id, 12000, msg.get(R.string.err_announcement_not_connected));
            try {
                audio.start(false);
            } catch (Exception e) {
                finish(msg.get(R.string.err_playback_unavailable), false);
                return Wire.obj("status", "off");
            }
        } else {
            state = "ringing";
            arm(id, 45000, msg.get(R.string.msg_call_missed));
            if (incoming.tls)
                io.execute(
                        () -> {
                            try {
                                checkPin(incoming, false);
                            } catch (Exception ignored) {
                            }
                            changed();
                        });
        }
        changed();
        return Wire.obj(
                "status",
                broadcast ? "listening" : "ringing",
                "video",
                videoEnabled(),
                "reconnects",
                resumable);
    }

    /** Whether the kiosk with this id said it takes resume, as its last check showed. */
    private boolean takesResume(String id) {
        if (id.isEmpty()) return false;
        for (Peer p : peers.values()) if (id.equals(p.id) && p.resume) return true;
        return false;
    }

    synchronized void answer() {
        answer(false);
    }

    /** Answers the ringing call; only a tap on Video answers with the camera on. */
    synchronized void answer(boolean withCamera) {
        if (!state.equals("ringing")) return;
        if (peer.tls && tls.saved(peer, false).isEmpty()) {
            detail = msg.get(R.string.err_confirm_cert_first);
            changed();
            return;
        }
        String id = callId;
        Peer p = peer;
        try {
            audio.start(true);
        } catch (Exception e) {
            audioFailed(e);
            return;
        }
        state = "connecting";
        arm(id, 12000, msg.get(R.string.err_audio_connection_failed));
        if (withCamera) camera(true);
        changed();
        diagnostics.event("Sending accept to caller");
        io.execute(
                () -> {
                    try {
                        JSONObject r =
                                post(
                                        p,
                                        "/api/intercom/call/" + id,
                                        Wire.obj("action", "answer"),
                                        id);
                        if (!r.optBoolean("ok", false))
                            endIf(id, msg.get(R.string.err_accept_failed), true);
                    } catch (Exception e) {
                        diagnostics.error("Accept acknowledgement", e);
                        endIf(id, msg.get(R.string.err_caller_unreachable), true);
                    }
                });
    }

    public synchronized JSONObject signal(String id, JSONObject body, String token, String host) {
        JSONObject claims = wire.verify(token, id);
        if (id.equals(callId) && state.equals("broadcasting") && claims != null) {
            Peer member = announcementPeers.get(claims.optString("from"));
            if (member != null) {
                String action = body.optString("action");
                if (action.equals("hangup")
                        || action.equals("decline")
                        || action.equals("cancel")) {
                    IntercomServer.Link l = announcementLinks.remove(member.id);
                    if (l != null) l.close();
                    announcementFailed(id, member, msg.get(R.string.ann_closed));
                    return Wire.obj("ok", true);
                }
            }
        }
        if (claims == null
                || !id.equals(callId)
                || peer == null
                || !peer.id.equals(claims.optString("from"))) {
            diagnostics.event("Call signal rejected: invalid credentials or call mismatch");
            return Wire.obj("code", 403, "ok", false);
        }
        String action = body.optString("action");
        if (action.equals("answer")) {
            diagnostics.event("Accept received from kiosk");
            if (!outgoing || !state.equals("calling")) return Wire.obj("code", 409, "ok", false);
            state = "connecting";
            arm(id, 12000, msg.get(R.string.err_audio_connection_failed));
            changed();
            Peer p = peer;
            io.execute(() -> connect(p, id));
            return Wire.obj("ok", true);
        }
        if (action.equals("decline")
                || action.equals("missed")
                || action.equals("cancel")
                || action.equals("hangup")) {
            diagnostics.event("Remote party ended: " + action);
            finish(reason(action), false);
            return Wire.obj("ok", true);
        }
        return Wire.obj("code", 400, "ok", false);
    }

    public synchronized boolean allowAudio(String id, String token, String host) {
        JSONObject claims = wire.verify(token, id);
        return claims != null
                && id.equals(callId)
                && !outgoing
                && peer != null
                && peer.id.equals(claims.optString("from"))
                && (state.equals("connecting") || state.equals("listening"))
                && link == null;
    }

    private void connect(Peer p, String id) {
        try {
            diagnostics.event("Opening audio WebSocket");
            OkHttpClient client = tls.client(p, false);
            // The kiosk pings such a call every 5 seconds; the phone notices a dead link as soon.
            if (resumable) client = client.newBuilder().pingInterval(5, TimeUnit.SECONDS).build();
            OkHttpClient used = client;
            Request request =
                    new Request.Builder()
                            .url(
                                    p.base(false)
                                            + "/api/intercom/audio/"
                                            + id
                                            + "?token="
                                            + URLEncoder.encode(
                                                    wire.token(id, config.id()), "UTF-8"))
                            .build();
            used.newWebSocket(
                    request,
                    new WebSocketListener() {
                        IntercomServer.Link wrapped;

                        public void onOpen(WebSocket s, Response r) {
                            diagnostics.event("Audio WebSocket connected (HTTP " + r.code() + ")");
                            wrapped =
                                    new IntercomServer.Link() {
                                        public void text(String t) {
                                            s.send(t);
                                        }

                                        public void bytes(byte[] b) {
                                            if (s.queueSize() > Wire.FRAME_BYTES * 6L) {
                                                s.cancel();
                                                return;
                                            }
                                            s.send(ByteString.of(b));
                                        }

                                        public void close() {
                                            s.close(1000, "ended");
                                            used.dispatcher().executorService().shutdown();
                                            used.connectionPool().evictAll();
                                        }

                                        public void ping() {}
                                    };
                            attach(id, wrapped);
                        }

                        public void onMessage(WebSocket s, String text) {
                            message(id, wrapped, text, null);
                        }

                        public void onMessage(WebSocket s, ByteString b) {
                            message(id, wrapped, null, b.toByteArray());
                        }

                        public void onClosing(WebSocket s, int code, String reason) {
                            diagnostics.event(
                                    "Remote closes audio WebSocket (code " + code + ")");
                            s.close(1000, "ended");
                            disconnected(id, wrapped);
                        }

                        public void onClosed(WebSocket s, int code, String reason) {
                            disconnected(id, wrapped);
                            used.dispatcher().executorService().shutdown();
                            used.connectionPool().evictAll();
                        }

                        public void onFailure(WebSocket s, Throwable t, Response r) {
                            diagnostics.error(
                                    "Audio WebSocket" + (r == null ? "" : " HTTP " + r.code()), t);
                            if (wrapped != null) disconnected(id, wrapped);
                            else if (!retryResume(id))
                                endIf(
                                        id,
                                        msg.get(R.string.err_audio_interrupted)
                                                + (r == null ? "" : " (HTTP " + r.code() + ")"),
                                        false);
                            used.dispatcher().executorService().shutdown();
                            used.connectionPool().evictAll();
                        }
                    });
        } catch (Exception e) {
            diagnostics.error("Opening audio WebSocket", e);
            endIf(id, msg.get(R.string.err_audio_connection_failed), true);
        }
    }

    public synchronized void attach(String id, IntercomServer.Link l) {
        if (reconnecting && id.equals(callId) && state.equals("in_call") && link == null) {
            link = l;
            reconnecting = false;
            if (timeout != null) timeout.cancel(false);
            detail = "";
            diagnostics.event("Voice link back");
            l.text(Wire.obj("type", "talk", "on", sending).toString());
            changed();
            return;
        }
        if (!id.equals(callId)
                || !(state.equals("connecting") || state.equals("listening"))
                || link != null) {
            l.close();
            return;
        }
        try {
            audio.start(!broadcast);
        } catch (Exception e) {
            l.close();
            audioFailed(e);
            return;
        }
        link = l;
        // Starting audio routes a call to the earpiece, unless the loudspeaker is the default
        // or a camera that went on while it rang already asked for it.
        if (!broadcast
                && !answeredRemotely
                && config.speakerDefault()
                && !audio.headsetConnected())
            speaker = true;
        if (speaker && !broadcast) audio.speaker(true);
        if (timeout != null) timeout.cancel(false);
        since = System.currentTimeMillis();
        state = broadcast ? "listening" : "in_call";
        if (!broadcast && !audio.microphoneAvailable)
            detail = msg.get(R.string.listen_only, audio.microphoneProblem);
        diagnostics.event("Call connected");
        if (answeredRemotely && !broadcast) {
            handsFree = true;
            talk(!telecomMuted);
        } else if (!broadcast && config.handsFreeDefault() && audio.microphoneAvailable) {
            // Push to talk is off in Settings: the microphone opens with the call.
            handsFree = true;
            talk(true);
        } else l.text(Wire.obj("type", "talk", "on", false).toString());
        changed();
    }

    public void message(String id, IntercomServer.Link l, String text, byte[] bytes) {
        if (!id.equals(callId) || l != link) return;
        if (bytes != null) {
            audio.receive(bytes);
            return;
        }
        try {
            JSONObject j = new JSONObject(text);
            if (j.optString("type").equals("end")) endIf(id, msg.get(R.string.msg_call_ended), false);
            else if (j.optString("type").equals("talk")) {
                detail =
                        msg.get(
                                j.optBoolean("on")
                                        ? R.string.other_speaking
                                        : R.string.status_connected);
                changed();
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void disconnected(String id, IntercomServer.Link l) {
        if (l == null || l != link) return;
        if (resumable && id.equals(callId) && state.equals("in_call")) linkLost(id);
        else endIf(id, msg.get(R.string.err_connection_ended), false);
    }

    // ---------------------------------------------------------------- resume

    /** How long a call waits for its voice link to come back, as the kiosk holds it. */
    static final long RESUME_MS = 30_000;

    /** Whether the phone is on a local network: Wi-Fi, Ethernet or a VPN. Tests set it. */
    java.util.function.BooleanSupplier localNetwork = () -> !Discovery.localIp().isEmpty();

    /** How long after a failed resume the next one is tried. */
    static final long RESUME_RETRY_MS = 2_000;

    /** The next try of resume, cancelled when one goes out sooner. */
    private ScheduledFuture<?> resumeRetry;

    /**
     * The voice link of a call the kiosk takes back dropped without an end, or the phone's
     * network changed under it: the call stays up while the phone sends resume from its path now
     * and opens the sockets again. The kiosk holds it as long; after that the call is lost.
     */
    private synchronized void linkLost(String id) {
        if (!id.equals(callId) || !state.equals("in_call")) return;
        IntercomServer.Link old = link;
        link = null;
        if (old != null) old.close();
        VideoLink v = videoLink;
        videoLink = null;
        if (v != null) v.close();
        if (videoRetry != null) videoRetry.cancel(false);
        if (!reconnecting) {
            reconnecting = true;
            detail = msg.get(R.string.status_reconnecting);
            diagnostics.event("Voice link lost, resuming the call");
            arm(id, RESUME_MS, msg.get(R.string.err_connection_lost));
            changed();
        }
        startResume(id);
    }

    /** The phone's network changed: a call it reached directly moves to the path there is now. */
    private synchronized void moveCall() {
        Peer p = peer;
        if (!resumable || p == null || p.viaRelay) return;
        if (state.equals("in_call")) linkLost(callId);
        else if (state.equals("calling") || state.equals("ringing")) startResume(callId);
    }

    private synchronized void startResume(String id) {
        if (!id.equals(callId) || id.equals(resuming)) return;
        ScheduledFuture<?> retry = resumeRetry;
        if (retry != null) retry.cancel(false); // this one goes first
        resuming = id;
        try {
            io.execute(() -> resume(id));
        } catch (RejectedExecutionException stopped) {
            resuming = "";
        }
    }

    /** A socket for a call under resume failed to open: resume is sent again. */
    private synchronized boolean retryResume(String id) {
        if (!reconnecting || !id.equals(callId)) return false;
        retryResumeLater(id);
        return true;
    }

    private synchronized void retryResumeLater(String id) {
        resuming = "";
        try {
            resumeRetry =
                    timer.schedule(() -> startResume(id), RESUME_RETRY_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopped) {
        }
    }

    /**
     * The tunnel came up or its kiosk list changed: a call waiting for a path sends resume now,
     * not with its next try.
     */
    private synchronized void resumeThroughRelay() {
        if (resumable && reconnecting && state.equals("in_call") && relayPort() > 0
                && resuming.isEmpty())
            startResume(callId);
    }

    private boolean resumeLive() {
        return state.equals("calling")
                || state.equals("ringing")
                || (state.equals("in_call") && reconnecting);
    }

    /** Sends resume over the path to the kiosk there is now, and tries again until one works. */
    private void resume(String id) {
        Peer call;
        synchronized (this) {
            if (!id.equals(callId) || peer == null || !resumeLive()) {
                if (id.equals(resuming)) resuming = "";
                return;
            }
            call = peer;
        }
        Peer p = pathTo(call);
        String status = "";
        if (p != null) {
            int port = p.viaRelay ? relayPort() : port();
            try {
                String[] answer =
                        request(
                                p,
                                "/api/intercom/call/" + id,
                                Wire.obj(
                                        "action",
                                        "resume",
                                        "from",
                                        Wire.obj("port", port, "tls", config.tls())),
                                id);
                status =
                        switch (Integer.parseInt(answer[0])) {
                            case 200 -> new JSONObject(answer[1]).optString("status");
                            case 403 -> "refused";
                            case 404 -> "gone";
                            case 409 -> "tls";
                            default -> "";
                        };
            } catch (Exception e) {
                diagnostics.error("Resume", e);
            }
        }
        switch (status) {
            case "resumed" -> resumed(id, p);
            case "gone" -> endIf(id, msg.get(R.string.msg_call_ended), false);
            case "refused", "tls" -> endIf(id, msg.get(R.string.err_connection_lost), false);
            default -> retryResumeLater(id);
        }
    }

    /**
     * Where the kiosk of a call is reached now: directly on a local network, else through the
     * relay, which needs its port P so the kiosk reaches the phone back. Null while there is none.
     */
    private Peer pathTo(Peer call) {
        boolean local = localNetwork.getAsBoolean();
        Peer relayed = null;
        boolean listed = false;
        for (Peer p : peers.values()) {
            if (!call.id.equals(p.id)) continue;
            listed = true;
            if (!p.ready) continue;
            if (!p.viaRelay) {
                if (local) return p;
            } else if (relayPort() > 0) relayed = p;
        }
        if (listed || call.viaRelay) return relayed;
        // A caller that is no listed kiosk, such as the gateway calling for a bridge: its
        // address from the call, directly on a local network, else through the relay, which
        // reaches the gateway's own ports.
        if (local) return call;
        if (relayPort() <= 0) return null;
        Peer p = Peer.from(call.json(), call.host);
        p.viaRelay = true;
        return p;
    }

    /** The kiosk took the call's new path: signals go there, and a call opens its sockets anew. */
    private synchronized void resumed(String id, Peer p) {
        if (!id.equals(callId) || !resumeLive()) return;
        resuming = "";
        peer = p;
        diagnostics.event("Call resumed " + (p.viaRelay ? "through the relay" : "directly"));
        changed();
        if (!state.equals("in_call")) return;
        io.execute(() -> connect(p, id));
        if (peerVideo) io.execute(() -> connectVideo(p, id));
    }

    synchronized void talk(boolean on) {
        if (!state.equals("in_call") && !state.equals("broadcasting")) return;
        sending = on && audio.microphoneAvailable;
        audio.sending(sending);
        String message = Wire.obj("type", "talk", "on", sending).toString();
        if (state.equals("broadcasting")) {
            for (IntercomServer.Link l : announcementLinks.values()) l.text(message);
        } else if (link != null) link.text(message);
        changed();
    }

    synchronized void handsFree(boolean on) {
        handsFree = on;
        talk(on);
    }

    /**
     * Muted or unmuted on a headset, car or watch, through Telecom: the microphone follows,
     * hands-free while it is open.
     */
    synchronized void telecomMute(boolean muted) {
        telecomMuted = muted;
        if (!state.equals("in_call")) return;
        if (muted && sending) {
            handsFree = false;
            talk(false);
        } else if (!muted && !sending && audio.microphoneAvailable) {
            handsFree = true;
            talk(true);
        }
    }

    /** Taken on a headset, car or watch, through Telecom: as a tap on Answer, hands-free. */
    synchronized void answerRemotely() {
        if (!state.equals("ringing")) return;
        answeredRemotely = true;
        answer(false);
        if (!state.equals("connecting")) answeredRemotely = false;
    }

    // ---------------------------------------------------------------- video

    private boolean videoLive() {
        return state.equals("calling")
                || state.equals("ringing")
                || state.equals("connecting")
                || state.equals("in_call");
    }

    public synchronized boolean allowVideo(String id, String token, String host) {
        JSONObject claims = wire.verify(token, id);
        return claims != null
                && id.equals(callId)
                && !outgoing
                && peerVideo
                && videoLive()
                && peer != null
                && peer.id.equals(claims.optString("from"));
    }

    /** The video socket of a call, opened by the caller (either side). */
    public synchronized void attachVideo(String id, IntercomServer.Link l) {
        if (!id.equals(callId) || !peerVideo || !videoLive()) {
            l.close();
            return;
        }
        VideoLink old = videoLink;
        if (old != null) old.close();
        VideoLink next =
                new VideoLink(
                        l,
                        new VideoLink.Events() {
                            public void frame(byte[] frame) {
                                lastFarFrame = System.currentTimeMillis();
                                if (farCamera) video.receive(frame);
                            }

                            public void message(JSONObject m) {
                                switch (m.optString("type")) {
                                    case "camera" -> farCamera(id, m.optBoolean("on"));
                                    case "key" -> video.keyFrame();
                                    default -> {}
                                }
                            }
                        });
        videoLink = next;
        next.send(Wire.obj("type", "camera", "on", cameraOn));
        if (cameraOn) video.keyFrame();
        diagnostics.event("Video connected");
    }

    public void videoMessage(String id, IntercomServer.Link l, String text, byte[] bytes) {
        VideoLink current = videoLink;
        if (current != null && current.link == l && id.equals(callId)) current.receive(text, bytes);
    }

    public synchronized void videoDisconnected(String id, IntercomServer.Link l) {
        VideoLink current = videoLink;
        if (current == null || current.link != l) return;
        videoLink = null;
        retryVideo(id);
    }

    /** The voice carries on without video; the caller keeps trying while the call lasts. */
    private synchronized void retryVideo(String id) {
        if (!id.equals(callId) || !videoLive() || !outgoing || !peerVideo) return;
        Peer p = peer;
        if (videoRetry != null) videoRetry.cancel(false);
        try {
            videoRetry = timer.schedule(() -> connectVideo(p, id), 2, TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopped) {
            videoRetry = null;
        }
    }

    private synchronized void farCamera(String id, boolean on) {
        if (!id.equals(callId) || farCamera == on) return;
        farCamera = on;
        lastFarFrame = 0;
        if (on) video.openFar();
        else video.closeFar();
        changed();
    }

    /** A picture is watched, not held to the ear: the loudspeaker, unless a headset is in. */
    synchronized void speakerForPicture() {
        if (speaker || broadcast || audio.headsetConnected()) return;
        speaker = true;
        audio.speaker(true);
    }

    /** Turns this device's camera on or off in the current call. Only a tap turns it on. */
    synchronized boolean camera(boolean on) {
        if (on == cameraOn) return true;
        if (on) {
            if (broadcast || !peerVideo || !cameraReady() || !videoLive()) return false;
            cameraOn = true;
            video.startCamera(config.videoQuality());
            speakerForPicture();
            diagnostics.event("Camera on");
        } else {
            cameraOn = false;
            video.stopCamera();
            diagnostics.event("Camera off");
        }
        VideoLink l = videoLink;
        if (l != null) l.send(Wire.obj("type", "camera", "on", cameraOn));
        changed();
        return true;
    }

    /** Switches the running camera between front and back. */
    void switchCamera() {
        video.switchCamera(config.videoQuality());
    }

    private void connectVideo(Peer p, String id) {
        synchronized (this) {
            if (p == null || !id.equals(callId) || !videoLive() || videoLink != null) return;
        }
        try {
            OkHttpClient client = tls.client(p, false);
            Request request =
                    new Request.Builder()
                            .url(
                                    p.base(false)
                                            + "/api/intercom/video/"
                                            + id
                                            + "?token="
                                            + URLEncoder.encode(
                                                    wire.token(id, config.id()), "UTF-8"))
                            .build();
            client.newWebSocket(
                    request,
                    new WebSocketListener() {
                        IntercomServer.Link wrapped;

                        void clean() {
                            client.dispatcher().executorService().shutdown();
                            client.connectionPool().evictAll();
                        }

                        public void onOpen(WebSocket s, Response r) {
                            wrapped =
                                    new IntercomServer.Link() {
                                        public void text(String t) {
                                            s.send(t);
                                        }

                                        public void bytes(byte[] b) {
                                            s.send(ByteString.of(b));
                                        }

                                        public void close() {
                                            s.close(1000, "ended");
                                        }

                                        public void ping() {}
                                    };
                            attachVideo(id, wrapped);
                        }

                        public void onMessage(WebSocket s, String text) {
                            videoMessage(id, wrapped, text, null);
                        }

                        public void onMessage(WebSocket s, ByteString b) {
                            videoMessage(id, wrapped, null, b.toByteArray());
                        }

                        public void onClosing(WebSocket s, int code, String reason) {
                            s.close(1000, "ended");
                            videoDisconnected(id, wrapped);
                        }

                        public void onClosed(WebSocket s, int code, String reason) {
                            videoDisconnected(id, wrapped);
                            clean();
                        }

                        public void onFailure(WebSocket s, Throwable t, Response r) {
                            if (wrapped == null) retryVideo(id);
                            else videoDisconnected(id, wrapped);
                            clean();
                        }
                    });
        } catch (Exception e) {
            diagnostics.error("Opening video WebSocket", e);
        }
    }

    private void resetVideo() {
        if (videoRetry != null) videoRetry.cancel(false);
        videoRetry = null;
        VideoLink l = videoLink;
        videoLink = null;
        if (l != null) l.close();
        video.stop();
        peerVideo = false;
        cameraOn = false;
        farCamera = false;
        lastFarFrame = 0;
    }

    public void httpEvent(String event) {
        if (active()) diagnostics.event(event);
    }

    synchronized void endIf(String id, String reason, boolean notify) {
        if (id.equals(callId)) finish(reason, notify);
    }

    synchronized void finish(String reason, boolean notify) {
        if (!active()) return;
        diagnostics.event(
                (notify ? "Ended locally: " : "Ended by remote or connection: ") + reason);
        if (state.equals("calling"))
            diagnostics.event("No accept confirmation received before the call ended");
        endedLocally = notify;
        String id = callId;
        Peer old = peer;
        String oldState = state;
        // Ringing ended without a tap here: the caller gave up or nobody answered in time.
        if (oldState.equals("ringing")
                && !outgoing
                && !broadcast
                && old != null
                && (!notify || reason.equals(msg.get(R.string.msg_call_missed)))) {
            missedPeer = old;
            missed++;
        }
        IntercomServer.Link oldLink = link;
        if (oldState.equals("broadcasting")) {
            Peer all = new Peer("", 2324, false);
            all.id = "";
            all.name = announcementTitle;
            history.add(all, true, true, started, since, reason);
        } else history.add(old, outgoing, broadcast, started, since, reason);
        if (oldState.equals("broadcasting")) {
            for (Peer p : announcementPeers.values()) if (notify) notifyAnnouncementEnd(p, id);
            for (IntercomServer.Link l : announcementLinks.values()) {
                if (notify) l.text(Wire.obj("type", "end").toString());
                l.close();
            }
            announcementLinks.clear();
            announcementPeers.clear();
        }
        state = "idle";
        callId = "";
        link = null;
        peer = null;
        resumable = false;
        reconnecting = false;
        resuming = "";
        sending = false;
        handsFree = false;
        since = 0;
        detail = reason;
        if (timeout != null) timeout.cancel(false);
        audio.stop();
        resetVideo();
        answeredRemotely = false;
        telecomMuted = false;
        if (oldLink != null) {
            if (notify) oldLink.text(Wire.obj("type", "end").toString());
            oldLink.close();
        }
        if (notify && old != null)
            io.execute(
                    () -> {
                        try {
                            post(
                                    old,
                                    "/api/intercom/call/" + id,
                                    Wire.obj(
                                            "action",
                                            oldState.equals("ringing")
                                                    ? (reason.equals(msg.get(R.string.msg_call_missed))
                                                            ? "missed"
                                                            : "decline")
                                                    : oldState.equals("calling")
                                                            ? "cancel"
                                                            : "hangup"),
                                    id);
                        } catch (Exception ignored) {
                        }
                    });
        afterCall();
        changed();
    }

    void arm(String id, long ms, String reason) {
        if (timeout != null) timeout.cancel(false);
        timeout = timer.schedule(() -> endIf(id, reason, true), ms, TimeUnit.MILLISECONDS);
    }

    private void audioFailed(Exception e) {
        diagnostics.error("Audio start / " + audio.startupStep, e);
        finish(
                msg.get(
                        R.string.err_audio_unavailable,
                        audio.startupStep,
                        e.getClass().getSimpleName()),
                true);
    }

    private String reasonForDiagnostics(String status) {
        return switch (status) {
            case "ringing", "auto", "listening", "busy", "dnd", "off", "key", "tls" -> status;
            default -> "unexpected response";
        };
    }

    /** Starts the relay with the current settings, in place of one that runs already. */
    private synchronized void startRelay() throws Exception {
        RelayClient old = relay;
        relay = null;
        if (old != null) old.stop();
        // Connections from 127.0.0.1 are the relay's only while it runs; the servers' rate limit
        // for them is off just as long.
        boolean on = config.relayOn();
        if (plain != null) plain.relayed = on;
        if (encrypted != null) encrypted.relayed = on;
        if (!on) return;
        RelayClient[] self = {null};
        RelayClient r =
                new RelayClient(
                        config.relayUrl(),
                        config.relayToken(),
                        config.id(),
                        config.name(),
                        appVersion,
                        config.tls(),
                        port(),
                        () -> wire.token("relay", config.id()),
                        config.relaySlug(),
                        () -> {
                            RelayClient c = self[0];
                            tls.relay = c == null ? null : c.socketFactory();
                            syncRelayPeers();
                            changed();
                            // Not under the relay's locks, which may be held here.
                            try {
                                timer.execute(this::resumeThroughRelay);
                            } catch (RejectedExecutionException stopped) {
                            }
                        },
                        m -> android.util.Log.i("IntercomRelay", m));
        self[0] = r;
        relay = r;
        r.start();
    }

    /**
     * The gateway announced itself on the home network with its app slug. A new one is
     * saved, and a running relay reconnects with it.
     */
    synchronized void gatewayFound(String slug) {
        if (slug.isEmpty() || slug.equals(config.relaySlug())) return;
        config.setRelaySlug(slug);
        android.util.Log.i("IntercomRelay", "relay: gateway app " + slug);
        // Before the intercom has started its relay, start() picks the new slug up.
        if (!running || relay == null) return;
        try {
            startRelay();
        } catch (Exception e) {
            android.util.Log.w("IntercomRelay", "relay: restart failed", e);
        }
        changed();
    }

    void stop() {
        running = false;
        RelayClient r = relay;
        relay = null;
        if (r != null) r.stop();
        tls.relay = null;
        finish(msg.get(R.string.msg_intercom_off), true);
        if (discovery != null) discovery.stop();
        if (plain != null) plain.stop();
        if (encrypted != null) encrypted.stop();
        timer.shutdownNow();
        io.shutdown();
        changed();
    }

    /** Human-readable reason for a wire status or signal action. */
    String reason(String s) {
        return msg.get(
                switch (s) {
                    case "key" -> R.string.peer_key_mismatch;
                    case "tls" -> R.string.peer_tls_mismatch;
                    case "busy" -> R.string.reason_busy;
                    case "dnd" -> R.string.reason_dnd;
                    case "off" -> R.string.reason_off;
                    case "decline" -> R.string.msg_call_declined;
                    case "missed" -> R.string.reason_missed;
                    case "cancel" -> R.string.reason_cancelled;
                    case "hangup" -> R.string.msg_call_ended;
                    default -> R.string.reason_unavailable;
                });
    }
}
