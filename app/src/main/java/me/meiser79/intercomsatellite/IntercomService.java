package me.meiser79.intercomsatellite;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.*;
import android.view.KeyEvent;

import androidx.car.app.notification.CarAppExtender;
import androidx.car.app.notification.CarNotificationManager;
import androidx.car.app.notification.CarPendingIntent;
import androidx.core.app.NotificationCompat;

public final class IntercomService extends Service {
    static volatile IntercomService instance;
    volatile Engine engine;
    TelecomCalls telecom;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake, proximity, screen;
    private MediaSession buttons;
    private Vibrator vibrator;
    private WifiManager.WifiLock wifiLock;
    private RelayWatch relayWatch;
    private Ringtone ring;
    /** The least time between two updates of notification 1. */
    private static final long NOTIFY_GAP_MS = 1_000;

    private String ringingId = "";
    private boolean ringShown;
    private Notification ringNotification;
    private int missedShown;
    private Boolean dndShown;
    private String widgetStatus = "";
    /** Whether the service holds the microphone for a call, and whether Telecom holds a call. */
    private boolean microphone, phoneCall;
    private String availability = "";
    /**
     * Whether this phone takes calls shows in the notification, the widgets and the tile. It
     * changes with the settings, with Android's Do not disturb and by the clock (a snooze that
     * ends, the quiet hours), so it is checked on each of these rather than polled. The clock's
     * moments come from a handler, whose time stands still while the phone sleeps: the check
     * then comes when the screen turns on, without waking the phone. Calls ask the settings
     * themselves and are not affected.
     */
    private final Runnable availabilityTick =
            new Runnable() {
                public void run() {
                    main.removeCallbacks(this);
                    Engine current = engine;
                    if (current != null) {
                        String next =
                                current.config.dnd()
                                        + ":"
                                        + current.config.androidDnd()
                                        + ":"
                                        + current.config.quiet();
                        if (!next.equals(availability)) {
                            availability = next;
                            update();
                        }
                        long at = current.config.nextAvailabilityChange();
                        if (at > 0)
                            main.postDelayed(
                                    this, Math.max(1000, at - System.currentTimeMillis() + 500));
                    }
                }
            };
    private final BroadcastReceiver availabilityChanges =
            new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) {
                    main.post(availabilityTick);
                }
            };
    private final SharedPreferences.OnSharedPreferenceChangeListener settingsChanges =
            (prefs, key) -> {
                if (key == null
                        || key.startsWith("dnd")
                        || key.startsWith("quiet")
                        || key.equals("followAndroidDnd")) main.post(availabilityTick);
            };
    static volatile String lastError = "";
    static final String ENABLE = "enable",
            STOP = "stop",
            DECLINE = "decline",
            HANG_UP = "hangUp",
            DISMISS = "dismiss",
            RELOAD = "reload";

    public void onCreate() {
        super.onCreate();
        instance = this;
        telecom = new TelecomCalls(this);
        telecom.start();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel active =
                new NotificationChannel(
                        "active",
                        getString(R.string.channel_active),
                        NotificationManager.IMPORTANCE_LOW);
        active.setDescription(getString(R.string.channel_active_description));
        nm.createNotificationChannel(active);
        NotificationChannel incoming =
                new NotificationChannel(
                        "calls",
                        getString(R.string.channel_calls),
                        NotificationManager.IMPORTANCE_HIGH);
        incoming.setSound(null, null);
        incoming.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(incoming);
        nm.createNotificationChannel(
                new NotificationChannel(
                        "missed",
                        getString(R.string.channel_missed),
                        NotificationManager.IMPORTANCE_DEFAULT));
        startForeground(
                1,
                ongoing(getString(R.string.notif_starting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        IntentFilter changes = new IntentFilter();
        changes.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        changes.addAction(Intent.ACTION_SCREEN_ON);
        changes.addAction(Intent.ACTION_TIME_CHANGED);
        changes.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(availabilityChanges, changes, Context.RECEIVER_NOT_EXPORTED);
        getSharedPreferences("intercom", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(settingsChanges);
        main.post(availabilityTick);
        relayWatch = new RelayWatch(this);
    }

    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ENABLE : intent.getAction();
        if (STOP.equals(action)) {
            new Config(this).prefs.edit().putBoolean("enabledBefore", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (DECLINE.equals(action)) {
            if (engine != null && engine.callId.equals(intent.getStringExtra("call")))
                engine.finish(getString(R.string.msg_call_declined), true);
            return START_NOT_STICKY;
        }
        // A notice cleared in Android Auto goes from the phone too.
        if (DISMISS.equals(action)) {
            getSystemService(NotificationManager.class).cancel(intent.getIntExtra("id", 0));
            return START_NOT_STICKY;
        }
        if (HANG_UP.equals(action)) {
            if (engine != null && engine.callId.equals(intent.getStringExtra("call")))
                engine.finish(getString(R.string.msg_call_ended), true);
            return START_NOT_STICKY;
        }
        if (RELOAD.equals(action) && engine != null) {
            engine.stop();
            engine = null;
        }
        if (engine == null) {
            try {
                Config config = new Config(this);
                if (config.key().isEmpty())
                    throw new Exception(getString(R.string.err_key_missing));
                engine = new Engine(this, config, () -> main.post(this::update));
                engine.start();
                main.post(availabilityTick);
                lastError = "";
                config.prefs.edit().putBoolean("enabledBefore", true).apply();
            } catch (Exception e) {
                lastError = getString(R.string.toast_start_failed, e.getMessage());
                stopSelf();
            }
        }
        update();
        return START_NOT_STICKY;
    }

    /** The microphone for a call, and the camera with it. */
    void microphone() {
        microphone = true;
        foreground(ongoing(getString(R.string.notif_call_active)));
    }

    /** Telecom holds a call, or no longer: Core-Telecom wants a phone call service meanwhile. */
    void phoneCall(boolean on) {
        if (phoneCall == on) return;
        phoneCall = on;
        Engine e = engine;
        foreground(ongoing(e == null ? getString(R.string.notif_reachable) : ongoingText(e)));
    }

    private int foregroundTypes() {
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                | (phoneCall ? ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL : 0)
                | (microphone
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | (cameraAllowed() ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA : 0)
                        : 0);
    }

    private boolean cameraAllowed() {
        Engine e = engine;
        return e != null && e.peerVideo && e.video.cameraAllowed();
    }

    /**
     * The service's notification: a call notification under its own number while Telecom holds an
     * answered call, else 1. Going back to 1 removes the call notification; updating it would not
     * when the user turned the channel off, as Android drops updates there but shows calls.
     */
    private void foreground(Notification n) {
        Engine e = engine;
        boolean call = callShown(e);
        int id = call ? CALL_NOTIFICATION : 1;
        if (call) n = ongoingCall(e);
        int types = foregroundTypes();
        try {
            startForeground(id, n, types);
        } catch (SecurityException backgrounded) {
            // Android 17 keeps the microphone from a service started in the background, at boot or
            // after an update, unless the app shows or Telecom lends its rights for a call.
            startForeground(
                    id,
                    n,
                    types
                            & ~ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                            & ~ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        }
        shownId = id;
        shownOngoing = "";
        shownAt = SystemClock.elapsedRealtime();
        updateLater();
    }

    private static final int CALL_NOTIFICATION = 3;

    /** The service's notification, what it shows and since when; Android 17 drops fast updates. */
    private int shownId = 1;

    private String shownOngoing = "";

    private long shownAt;
    private boolean updatePending;

    /**
     * Telecom holds the call now. Android lends the app its rights to record for a call taken on a
     * headset or in the car only once a call notification comes after this, within 5 seconds; the
     * one posted as the call began came too early, so it goes up again.
     */
    void callAdded() {
        if (ringShown && ringNotification != null)
            getSystemService(NotificationManager.class).notify(2, ringNotification);
        else if (callShown(engine)) foreground(ongoing(ongoingText(engine)));
    }

    private boolean callShown(Engine e) {
        return phoneCall && e != null && !e.state.equals("ringing");
    }

    /** Posts the service's notification when it changes, a change that comes too soon later. */
    private void postOngoing(Engine e) {
        boolean call = callShown(e);
        String text = ongoingText(e);
        if ((call ? CALL_NOTIFICATION : 1) != shownId) {
            foreground(ongoing(text));
            return;
        }
        String key = (call ? "call " : "") + text;
        if (key.equals(shownOngoing)) return;
        if (SystemClock.elapsedRealtime() - shownAt < NOTIFY_GAP_MS) {
            updateLater();
            return;
        }
        shownOngoing = key;
        shownAt = SystemClock.elapsedRealtime();
        getSystemService(NotificationManager.class)
                .notify(shownId, call ? ongoingCall(e) : ongoing(text));
    }

    private void updateLater() {
        if (updatePending) return;
        updatePending = true;
        main.postDelayed(
                () -> {
                    updatePending = false;
                    update();
                },
                NOTIFY_GAP_MS);
    }

    /**
     * A call in Telecom, as Core-Telecom wants it shown: a call notification, with hang-up, for the
     * phone call service.
     */
    private Notification ongoingCall(Engine e) {
        PendingIntent open =
                PendingIntent.getActivity(
                        this,
                        0,
                        new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent hangUp =
                PendingIntent.getService(
                        this,
                        11,
                        new Intent(this, IntercomService.class)
                                .setAction(HANG_UP)
                                .putExtra("call", e.callId),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Person caller =
                new Person.Builder()
                        .setName(
                                e.peer == null
                                        ? getString(R.string.fallback_kiosk)
                                        : e.config.display(e.peer))
                        .setImportant(true)
                        .build();
        return new Notification.Builder(this, "active")
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setStyle(Notification.CallStyle.forOngoingCall(caller, hangUp))
                .build();
    }

    private Notification ongoing(String text) {
        PendingIntent open =
                PendingIntent.getActivity(
                        this,
                        0,
                        new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop =
                PendingIntent.getService(
                        this,
                        10,
                        new Intent(this, IntercomService.class).setAction(STOP),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "active")
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.notif_turn_off), stop).build())
                .build();
    }

    void update() {
        if (instance != this) return;
        Engine e = engine;
        if (e == null) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        relayWatch.sync(e);
        stayAwake(e.active());
        telecom.sync(e);
        boolean ringing = e.state.equals("ringing");
        if (ringing && !ringingId.equals(e.callId)) {
            stopRing();
            ringingId = e.callId;
            try {
                Uri tone = Ringtones.forCall(e.config, e.peer == null ? null : e.peer.id);
                ring = tone == null ? null : RingtoneManager.getRingtone(this, tone);
                if (ring != null) {
                    ring.setLooping(true);
                    ring.play();
                }
            } catch (Exception ignored) {
            }
            vibrate();
            wakeScreen();
            int request = e.callId.hashCode() & 0x3fffffff;
            Intent show =
                    new Intent(this, MainActivity.class)
                            .putExtra("call", e.callId)
                            .addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK
                                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent open =
                    PendingIntent.getActivity(
                            this,
                            request,
                            show,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent answer =
                    PendingIntent.getActivity(
                            this,
                            request + 1,
                            new Intent(show).putExtra("answer", true),
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent reject =
                    PendingIntent.getService(
                            this,
                            request + 2,
                            new Intent(this, IntercomService.class)
                                    .setAction(DECLINE)
                                    .putExtra("call", e.callId),
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Person caller =
                    new Person.Builder()
                            .setName(
                                    e.peer == null
                                            ? getString(R.string.fallback_kiosk)
                                            : e.config.display(e.peer))
                            .setImportant(true)
                            .build();
            Notification n =
                    new Notification.Builder(this, "calls")
                            .setSmallIcon(R.drawable.ic_notification)
                            .setContentTitle(caller.getName())
                            .setContentText(getString(R.string.notif_incoming_call))
                            .setCategory(Notification.CATEGORY_CALL)
                            .setVisibility(Notification.VISIBILITY_PUBLIC)
                            .setContentIntent(open)
                            .setFullScreenIntent(open, true)
                            .setOngoing(true)
                            .setOnlyAlertOnce(true)
                            .setStyle(
                                    Notification.CallStyle.forIncomingCall(caller, reject, answer))
                            .build();
            nm.notify(2, n);
            ringShown = true;
            ringNotification = n;
        } else if (!ringing) {
            stopRing();
            if (ringShown) nm.cancel(2);
            ringShown = false;
            ringNotification = null;
        }
        if (e.missed != missedShown) {
            missedShown = e.missed;
            Peer p = e.missedPeer;
            if (p != null) notifyMissed(e, p);
        }
        boolean dnd = e.config.dnd();
        if (!Boolean.valueOf(dnd).equals(dndShown)) {
            dndShown = dnd;
            DndTileService.refresh(this);
        }
        // Not during calls, when video and audio report changes many times a second.
        if (!e.active()) widgetStatus = KioskWidget.refreshStatus(this, widgetStatus);
        syncProximity(e);
        syncButtons(e);
        if (!e.active() && microphone) {
            microphone = false;
            foreground(ongoing(getString(R.string.notif_reachable)));
        } else postOngoing(e);
    }

    /** One notice per kiosk: a second missed call from it replaces the first. */
    private void notifyMissed(Engine e, Peer p) {
        int id = 1000 + (p.id.hashCode() & 0xffff);
        String name = e.config.display(p);
        PendingIntent history =
                PendingIntent.getActivity(
                        this,
                        id,
                        new Intent(this, HistoryActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent callBack =
                PendingIntent.getActivity(
                        this,
                        id + 0x10000,
                        new Intent(this, MainActivity.class)
                                .putExtra("quickPeer", p.id)
                                .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK
                                                | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // In Android Auto too: the call list there, or the kiosk called back.
        ComponentName car = new ComponentName(this, IntercomCarAppService.class);
        PendingIntent carCalls =
                CarPendingIntent.getCarApp(
                        this,
                        id,
                        new Intent(Intent.ACTION_VIEW)
                                .setComponent(car)
                                .putExtra(IntercomCarAppService.EXTRA_CALLS, true),
                        PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent carCallBack =
                CarPendingIntent.getCarApp(
                        this,
                        id + 0x10000,
                        new Intent(Intent.ACTION_VIEW)
                                .setComponent(car)
                                .putExtra(IntercomCarAppService.EXTRA_CALL_BACK, p.id),
                        PendingIntent.FLAG_UPDATE_CURRENT);
        CarNotificationManager.from(this)
                .notify(
                        id,
                        new NotificationCompat.Builder(this, "missed")
                                .setSmallIcon(R.drawable.ic_notification)
                                .setContentTitle(getString(R.string.msg_call_missed))
                                .setContentText(name)
                                .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                                .setShowWhen(true)
                                .setContentIntent(history)
                                .setAutoCancel(true)
                                .addAction(0, getString(R.string.notif_call_back), callBack)
                                .extend(
                                        new CarAppExtender.Builder()
                                                .setSmallIcon(R.drawable.ic_notification)
                                                .setContentTitle(getString(R.string.msg_call_missed))
                                                .setContentText(name)
                                                .setContentIntent(carCalls)
                                                .setDeleteIntent(
                                                        PendingIntent.getService(
                                                                this,
                                                                id + 0x20000,
                                                                new Intent(this, IntercomService.class)
                                                                        .setAction(DISMISS)
                                                                        .putExtra("id", id),
                                                                PendingIntent.FLAG_UPDATE_CURRENT
                                                                        | PendingIntent.FLAG_IMMUTABLE))
                                                .addAction(
                                                        R.drawable.ic_call,
                                                        getString(R.string.notif_call_back),
                                                        carCallBack)
                                                .build()));
    }

    private String ongoingText(Engine e) {
        if (e.state.equals("broadcasting")) return getString(R.string.notif_announcement_running);
        if (e.active()) {
            String name =
                    e.peer == null ? getString(R.string.fallback_kiosk) : e.config.display(e.peer);
            return getString(R.string.notif_call_with, name);
        }
        if (e.config.dnd()) return getString(R.string.notif_dnd_active);
        if (e.config.androidDnd()) return getString(R.string.notif_android_dnd_active);
        if (e.config.quiet()) return getString(R.string.notif_quiet_active);
        return getString(R.string.notif_reachable);
    }

    private void stopRing() {
        if (ring != null) {
            ring.stop();
            ring = null;
        }
        if (vibrator != null) {
            vibrator.cancel();
            vibrator = null;
        }
        if (screen != null) {
            if (screen.isHeld()) screen.release();
            screen = null;
        }
        ringingId = "";
    }

    /**
     * Turns the display on while a call rings, also where the full-screen call screen isn't
     * allowed and only the notification shows. The display then goes off as it normally would.
     */
    @SuppressWarnings("deprecation") // no other way for a service; activities use setTurnScreenOn
    private void wakeScreen() {
        screen =
                getSystemService(PowerManager.class)
                        .newWakeLock(
                                PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                        | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                        | PowerManager.ON_AFTER_RELEASE,
                                "IntercomSatellite:ringing");
        screen.acquire(60_000);
    }

    /** Vibrates while a call rings, as the phone does for its own calls; silent mode stays silent. */
    private void vibrate() {
        AudioManager audio = getSystemService(AudioManager.class);
        if (audio == null || audio.getRingerMode() == AudioManager.RINGER_MODE_SILENT) return;
        Vibrator v = getSystemService(VibratorManager.class).getDefaultVibrator();
        if (!v.hasVibrator()) return;
        vibrator = v;
        v.vibrate(
                VibrationEffect.createWaveform(new long[] {0, 800, 800}, 0),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .build());
    }

    /**
     * Turns the screen off while the phone is held to the ear, so a cheek cannot tap the call
     * screen.
     */
    private void syncProximity(Engine e) {
        boolean near = e.active() && e.audio.earpiece();
        if (near && proximity == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return;
            proximity =
                    pm.newWakeLock(
                            PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                            "IntercomSatellite:proximity");
            // Released when the call leaves the earpiece; the timeout only guards against a leak.
            proximity.acquire(4 * 60 * 60 * 1000L);
        } else if (!near && proximity != null) {
            releaseProximity();
        }
    }

    /**
     * Keeps the CPU awake only while a call or announcement runs. In between, the phone may sleep:
     * a kiosk connecting wakes it, and the Engine then holds a short lock until the call is set up.
     */
    /**
     * From the ring to the end of a call the CPU stays awake and Wi-Fi out of its power save, for
     * steady sound and pictures. Between calls Wi-Fi saves power: a call coming in still arrives,
     * a moment later. Since Android 14 the Wi-Fi lock acts as WIFI_MODE_FULL_LOW_LATENCY, which
     * works only while the app is on screen.
     */
    @SuppressWarnings("deprecation") // WIFI_MODE_FULL_HIGH_PERF: Android replaces it, see above
    private void stayAwake(boolean busy) {
        if (busy && wake == null) {
            wake =
                    getSystemService(PowerManager.class)
                            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:call");
            wake.acquire();
            WifiManager wifi =
                    (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi != null) {
                wifiLock =
                        wifi.createWifiLock(
                                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "IntercomSatellite:call");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } else if (!busy && wake != null) {
            if (wake.isHeld()) wake.release();
            wake = null;
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            wifiLock = null;
        }
    }

    private void releaseProximity() {
        if (proximity == null) return;
        // A phone still at the ear keeps its screen off until it is taken away.
        if (proximity.isHeld()) proximity.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
        proximity = null;
    }

    /**
     * The play button of a headset answers a ringing call and ends a running one; the call
     * buttons of headsets and cars reach the call through Telecom.
     */
    private void syncButtons(Engine e) {
        boolean wanted = e.active() && !e.state.equals("calling");
        if (wanted && buttons == null) {
            buttons = new MediaSession(this, "IntercomSatellite");
            buttons.setCallback(
                    new MediaSession.Callback() {
                        @Override
                        public boolean onMediaButtonEvent(Intent intent) {
                            KeyEvent key = keyEvent(intent);
                            if (key == null || key.getAction() != KeyEvent.ACTION_DOWN) return false;
                            switch (key.getKeyCode()) {
                                case KeyEvent.KEYCODE_HEADSETHOOK:
                                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                                case KeyEvent.KEYCODE_MEDIA_PLAY:
                                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                                    headsetButton();
                                    return true;
                                default:
                                    return false;
                            }
                        }
                    },
                    main);
            buttons.setPlaybackState(
                    new PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY_PAUSE)
                            .setState(PlaybackState.STATE_PLAYING, 0, 1)
                            .build());
            buttons.setActive(true);
        } else if (!wanted && buttons != null) {
            releaseButtons();
        }
    }

    @SuppressWarnings("deprecation")
    private static KeyEvent keyEvent(Intent intent) {
        return Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                : intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
    }

    private void releaseButtons() {
        if (buttons == null) return;
        buttons.setActive(false);
        buttons.release();
        buttons = null;
    }

    private void headsetButton() {
        Engine e = engine;
        if (e == null) return;
        if (e.state.equals("ringing")) {
            // Answering needs the microphone; without the permission only the app can ask for it.
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) return;
            microphone();
            e.answer();
        } else if (e.active()) {
            e.finish(getString(R.string.msg_call_ended), true);
        }
    }

    public void onDestroy() {
        main.removeCallbacks(availabilityTick);
        unregisterReceiver(availabilityChanges);
        getSharedPreferences("intercom", MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(settingsChanges);
        instance = null;
        relayWatch.close();
        if (engine != null) {
            engine.stop();
            engine = null;
        }
        telecom.close();
        // Without the intercom every kiosk shows offline.
        KioskWidget.refreshStatus(this, widgetStatus);
        stopRing();
        releaseProximity();
        releaseButtons();
        getSystemService(NotificationManager.class).cancel(2);
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    public IBinder onBind(Intent intent) {
        return null;
    }
}
