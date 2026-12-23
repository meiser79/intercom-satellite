package me.meiser79.intercomsatellite

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarNotificationManager
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlin.math.max

class IntercomService : Service() {
    @Volatile internal var engine: Engine? = null
    private lateinit var telecom: TelecomCalls
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var proximity: PowerManager.WakeLock? = null
    private var screen: PowerManager.WakeLock? = null
    private var buttons: MediaSession? = null
    private var vibrator: Vibrator? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var relayWatch: RelayWatch
    private var ring: Ringtone? = null
    private var ringback: ToneGenerator? = null

    private var ringingId = ""
    private var ringShown = false
    private var ringNotification: Notification? = null
    private var missedShown = 0
    private var dndShown: Boolean? = null
    private var widgetStatus: String? = ""

    /** Whether the service holds the microphone for a call, and whether Telecom holds a call. */
    private var microphone = false
    private var phoneCall = false
    private var availability = ""

    /** The service's notification, what it shows and since when; Android 17 drops fast updates. */
    private var shownId = 1
    private var shownOngoing = ""
    private var shownAt = 0L
    private var updatePending = false

    /**
     * Whether this phone takes calls shows in the notification, the widgets and the tile. It
     * changes with the settings, with Android's Do not disturb and by the clock (a snooze that
     * ends, the quiet hours), so it is checked on each of these rather than polled. The clock's
     * moments come from a handler, whose time stands still while the phone sleeps: the check then
     * comes when the screen turns on, without waking the phone. Calls ask the settings themselves
     * and are not affected.
     */
    private val availabilityTick: Runnable =
        object : Runnable {
            override fun run() {
                main.removeCallbacks(this)
                val current = engine ?: return
                val next =
                    "${current.config.dnd()}:${current.config.androidDnd()}:${current.config.quiet()}"
                if (next != availability) {
                    availability = next
                    update()
                }
                val at = current.config.nextAvailabilityChange()
                if (at > 0)
                    main.postDelayed(this, max(1000, at - System.currentTimeMillis() + 500))
            }
        }
    private val availabilityChanges =
        object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                main.post(availabilityTick)
            }
        }
    private val settingsChanges =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null ||
                key.startsWith("dnd") ||
                key.startsWith("quiet") ||
                key == "followAndroidDnd"
            ) main.post(availabilityTick)
        }

    override fun onCreate() {
        super.onCreate()
        instance = this
        telecom = TelecomCalls(this)
        telecom.start()
        val nm = getSystemService(NotificationManager::class.java)
        val active =
            NotificationChannel(
                "active",
                getString(R.string.channel_active),
                NotificationManager.IMPORTANCE_LOW,
            )
        active.description = getString(R.string.channel_active_description)
        nm.createNotificationChannel(active)
        val incoming =
            NotificationChannel(
                "calls",
                getString(R.string.channel_calls),
                NotificationManager.IMPORTANCE_HIGH,
            )
        incoming.setSound(null, null)
        incoming.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannel(incoming)
        nm.createNotificationChannel(
            NotificationChannel(
                "missed",
                getString(R.string.channel_missed),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )
        startForeground(
            1,
            ongoing(getString(R.string.notif_starting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        val changes = IntentFilter()
        changes.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        changes.addAction(Intent.ACTION_SCREEN_ON)
        changes.addAction(Intent.ACTION_TIME_CHANGED)
        changes.addAction(Intent.ACTION_TIMEZONE_CHANGED)
        ContextCompat.registerReceiver(this, availabilityChanges, changes, ContextCompat.RECEIVER_NOT_EXPORTED)
        getSharedPreferences("intercom", MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(settingsChanges)
        main.post(availabilityTick)
        relayWatch = RelayWatch(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = if (intent == null) ENABLE else intent.action
        when (action) {
            STOP -> {
                Config(this).prefs.edit { putBoolean("enabledBefore", false) }
                stopSelf()
                return START_NOT_STICKY
            }
            DECLINE -> {
                val e = engine
                if (e != null && e.callId == intent?.getStringExtra("call"))
                    e.finish(getString(R.string.msg_call_declined), true)
                return START_NOT_STICKY
            }
            // A notice cleared in Android Auto goes from the phone too.
            DISMISS -> {
                getSystemService(NotificationManager::class.java)
                    .cancel(intent?.getIntExtra("id", 0) ?: 0)
                return START_NOT_STICKY
            }
            HANG_UP -> {
                val e = engine
                if (e != null && e.callId == intent?.getStringExtra("call"))
                    e.finish(getString(R.string.msg_call_ended), true)
                return START_NOT_STICKY
            }
        }
        if (action == RELOAD) {
            engine?.let {
                it.stop()
                engine = null
            }
        }
        if (engine == null) {
            try {
                val config = Config(this)
                if (config.key().isEmpty()) throw Exception(getString(R.string.err_key_missing))
                // Android 17 keeps the kiosks out of reach without it, also after an update or a
                // restart, which start the service without asking.
                if (Build.VERSION.SDK_INT >= 37 &&
                    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
                        PackageManager.PERMISSION_GRANTED
                )
                    throw Exception(getString(R.string.err_local_network_missing))
                val started = Engine(this, config) { main.post { update() } }
                engine = started
                started.start()
                main.post(availabilityTick)
                lastError = ""
                config.prefs.edit { putBoolean("enabledBefore", true) }
            } catch (e: Exception) {
                lastError = getString(R.string.toast_start_failed, e.message)
                stopSelf()
            }
        }
        update()
        return START_NOT_STICKY
    }

    /** The microphone for a call, and the camera with it. */
    fun microphone() {
        microphone = true
        foreground(ongoing(getString(R.string.notif_call_active)))
    }

    /** Telecom holds a call, or no longer: Core-Telecom wants a phone call service meanwhile. */
    fun phoneCall(on: Boolean) {
        if (phoneCall == on) return
        phoneCall = on
        val e = engine
        foreground(ongoing(if (e == null) getString(R.string.notif_reachable) else ongoingText(e)))
    }

    private fun foregroundTypes(): Int =
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (phoneCall) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0) or
            // Android 10 has no microphone or camera types; there the app may use both anyway.
            if (microphone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    if (cameraAllowed()) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            else 0

    private fun cameraAllowed(): Boolean {
        val e = engine
        return e != null && e.peerVideo && e.video.cameraAllowed()
    }

    /**
     * The service's notification: a call notification under its own number while Telecom holds an
     * answered call, else 1. Going back to 1 removes the call notification; updating it would not
     * when the user turned the channel off, as Android drops updates there but shows calls.
     */
    private fun foreground(shown: Notification) {
        val e = engine
        val call = callShown(e)
        val id = if (call) CALL_NOTIFICATION else 1
        val n = if (call) ongoingCall(e!!) else shown
        val types = foregroundTypes()
        try {
            startForeground(id, n, types)
        } catch (backgrounded: SecurityException) {
            // Android 17 keeps the microphone from a service started in the background, at boot or
            // after an update, unless the app shows or Telecom lends its rights for a call.
            startForeground(
                id,
                n,
                types and
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv() and
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv(),
            )
        }
        shownId = id
        shownOngoing = ""
        shownAt = SystemClock.elapsedRealtime()
        updateLater()
    }

    /**
     * Telecom holds the call now. Android lends the app its rights to record for a call taken on a
     * headset or in the car only once a call notification comes after this, within 5 seconds; the
     * one posted as the call began came too early, so it goes up again.
     */
    fun callAdded() {
        val ringing = ringNotification
        val e = engine
        if (ringShown && ringing != null)
            getSystemService(NotificationManager::class.java).notify(2, ringing)
        else if (callShown(e)) foreground(ongoing(ongoingText(e!!)))
        if (e != null) syncButtons(e)
    }

    private fun callShown(e: Engine?): Boolean = phoneCall && e != null && e.state != CallState.RINGING

    /** Posts the service's notification when it changes, a change that comes too soon later. */
    private fun postOngoing(e: Engine) {
        val call = callShown(e)
        val text = ongoingText(e)
        if ((if (call) CALL_NOTIFICATION else 1) != shownId) {
            foreground(ongoing(text))
            return
        }
        val key = (if (call) "call " else "") + text
        if (key == shownOngoing) return
        if (SystemClock.elapsedRealtime() - shownAt < NOTIFY_GAP_MS) {
            updateLater()
            return
        }
        shownOngoing = key
        shownAt = SystemClock.elapsedRealtime()
        getSystemService(NotificationManager::class.java)
            .notify(shownId, if (call) ongoingCall(e) else ongoing(text))
    }

    private fun updateLater() {
        if (updatePending) return
        updatePending = true
        main.postDelayed(
            {
                updatePending = false
                update()
            },
            NOTIFY_GAP_MS,
        )
    }

    private fun caller(e: Engine): Person =
        Person.Builder()
            .setName(e.peer?.let { e.config.display(it) } ?: getString(R.string.fallback_kiosk))
            .setImportant(true)
            .build()

    /**
     * A call in Telecom, as Core-Telecom wants it shown: a call notification, with hang-up, for the
     * phone call service.
     */
    private fun ongoingCall(e: Engine): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val hangUp =
            PendingIntent.getService(
                this,
                11,
                Intent(this, IntercomService::class.java).setAction(HANG_UP).putExtra("call", e.callId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val caller = caller(e)
        val builder =
            Notification.Builder(this, "active")
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            builder.setStyle(Notification.CallStyle.forOngoingCall(caller, hangUp))
        else
            builder
                .setContentTitle(caller.name)
                .setContentText(getString(R.string.notif_call_active))
                .addPerson(caller)
                .addAction(action(R.drawable.ic_call_end, R.string.end_call, hangUp))
        return builder.build()
    }

    private fun action(icon: Int, label: Int, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(label), intent).build()

    private fun ongoing(text: String): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stop =
            PendingIntent.getService(
                this,
                10,
                Intent(this, IntercomService::class.java).setAction(STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(this, "active")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null as Icon?, getString(R.string.notif_turn_off), stop)
                    .build()
            )
            .build()
    }

    fun update() {
        if (instance !== this) return
        val e = engine ?: return
        val nm = getSystemService(NotificationManager::class.java)
        relayWatch.sync(e)
        stayAwake(e.active())
        telecom.sync(e)
        ringback(e.state == CallState.CALLING && e.kioskRings)
        val ringing = e.state == CallState.RINGING
        if (ringing && ringingId != e.callId) {
            stopRing()
            ringingId = e.callId
            try {
                val tone = Ringtones.forCall(e.config, e.peer?.id)
                ring = if (tone == null) null else RingtoneManager.getRingtone(this, tone)
                ring?.let {
                    it.isLooping = true
                    it.play()
                }
            } catch (ignored: Exception) {
            }
            vibrate()
            wakeScreen()
            val request = e.callId.hashCode() and 0x3fffffff
            val show =
                Intent(this, MainActivity::class.java)
                    .putExtra("call", e.callId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open =
                PendingIntent.getActivity(
                    this,
                    request,
                    show,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            // A video call is answered with the camera on the system's answer button, on the
            // right, which shows a camera then; audio alone goes in the middle. Android places the
            // call's own buttons and keeps further actions between them.
            val video = e.peerVideo && !e.broadcast && e.cameraReady()
            val answer =
                PendingIntent.getActivity(
                    this,
                    request + 1,
                    Intent(show).putExtra("answer", true).putExtra("answer_video", video),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val reject =
                PendingIntent.getService(
                    this,
                    request + 2,
                    Intent(this, IntercomService::class.java)
                        .setAction(DECLINE)
                        .putExtra("call", e.callId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val caller = caller(e)
            val builder =
                Notification.Builder(this, "calls")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(caller.name)
                    .setContentText(getString(R.string.notif_incoming_call))
                    .setCategory(Notification.CATEGORY_CALL)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(open)
                    .setFullScreenIntent(open, true)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
            val audioOnly =
                if (!video) null
                else
                    PendingIntent.getActivity(
                        this,
                        request + 3,
                        Intent(show).putExtra("answer", true),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setStyle(
                    Notification.CallStyle.forIncomingCall(caller, reject, answer).setIsVideo(video)
                )
                audioOnly?.let { builder.addAction(action(R.drawable.ic_mic, R.string.accept_audio, it)) }
            } else {
                // Before Android 12 the buttons are plain actions, shown in the order added.
                builder.addPerson(caller).addAction(action(R.drawable.ic_call_end, R.string.decline, reject))
                audioOnly?.let { builder.addAction(action(R.drawable.ic_mic, R.string.accept_audio, it)) }
                builder.addAction(
                    action(
                        if (video) R.drawable.ic_videocam else R.drawable.ic_call,
                        if (video) R.string.accept_video else R.string.accept_call,
                        answer,
                    )
                )
            }
            val n = builder.build()
            nm.notify(2, n)
            ringShown = true
            ringNotification = n
        } else if (!ringing) {
            stopRing()
            if (ringShown) nm.cancel(2)
            ringShown = false
            ringNotification = null
        }
        if (e.missed != missedShown) {
            missedShown = e.missed
            e.missedPeer?.let { notifyMissed(e, it) }
        }
        val dnd = e.config.dnd()
        if (dnd != dndShown) {
            dndShown = dnd
            DndTileService.refresh(this)
        }
        // Not during calls, when video and audio report changes many times a second.
        if (!e.active()) widgetStatus = KioskWidget.refreshStatus(this, widgetStatus)
        syncProximity(e)
        syncButtons(e)
        if (!e.active() && microphone) {
            microphone = false
            foreground(ongoing(getString(R.string.notif_reachable)))
        } else postOngoing(e)
    }

    /** One notice per kiosk: a second missed call from it replaces the first. */
    private fun notifyMissed(e: Engine, p: Peer) {
        val id = 1000 + (p.id.hashCode() and 0xffff)
        val name = e.config.display(p)
        val history =
            PendingIntent.getActivity(
                this,
                id,
                Intent(this, HistoryActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val callBack =
            PendingIntent.getActivity(
                this,
                id + 0x10000,
                Intent(this, MainActivity::class.java)
                    .putExtra("quickPeer", p.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        // In Android Auto too: the call list there, or the kiosk called back.
        val car = ComponentName(this, IntercomCarAppService::class.java)
        val carCalls =
            CarPendingIntent.getCarApp(
                this,
                id,
                Intent(Intent.ACTION_VIEW)
                    .setComponent(car)
                    .putExtra(IntercomCarAppService.EXTRA_CALLS, true),
                PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val carCallBack =
            CarPendingIntent.getCarApp(
                this,
                id + 0x10000,
                Intent(Intent.ACTION_VIEW)
                    .setComponent(car)
                    .putExtra(IntercomCarAppService.EXTRA_CALL_BACK, p.id),
                PendingIntent.FLAG_UPDATE_CURRENT,
            )
        CarNotificationManager.from(this)
            .notify(
                id,
                NotificationCompat.Builder(this, "missed")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(getString(R.string.msg_call_missed))
                    .setContentText(name)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .setShowWhen(true)
                    .setContentIntent(history)
                    .setAutoCancel(true)
                    .addAction(0, getString(R.string.notif_call_back), callBack)
                    .extend(
                        CarAppExtender.Builder()
                            .setSmallIcon(R.drawable.ic_notification)
                            .setContentTitle(getString(R.string.msg_call_missed))
                            .setContentText(name)
                            .setContentIntent(carCalls)
                            .setDeleteIntent(
                                PendingIntent.getService(
                                    this,
                                    id + 0x20000,
                                    Intent(this, IntercomService::class.java)
                                        .setAction(DISMISS)
                                        .putExtra("id", id),
                                    PendingIntent.FLAG_UPDATE_CURRENT or
                                        PendingIntent.FLAG_IMMUTABLE,
                                )
                            )
                            .addAction(
                                R.drawable.ic_call,
                                getString(R.string.notif_call_back),
                                carCallBack,
                            )
                            .build()
                    ),
            )
    }

    private fun ongoingText(e: Engine): String {
        if (e.state == CallState.BROADCASTING) return getString(R.string.notif_announcement_running)
        if (e.active()) {
            val name = e.peer?.let { e.config.display(it) } ?: getString(R.string.fallback_kiosk)
            return getString(R.string.notif_call_with, name)
        }
        if (e.config.dnd()) return getString(R.string.notif_dnd_active)
        if (e.config.androidDnd()) return getString(R.string.notif_android_dnd_active)
        if (e.config.quiet()) return getString(R.string.notif_quiet_active)
        return getString(R.string.notif_reachable)
    }

    /** The ringback tone while the called kiosk rings, until it answers or the call ends. */
    private fun ringback(on: Boolean) {
        if (on && ringback == null) {
            ringback =
                try {
                    ToneGenerator(AudioManager.STREAM_VOICE_CALL, RINGBACK_VOLUME).apply {
                        startTone(ToneGenerator.TONE_SUP_RINGTONE)
                    }
                } catch (e: RuntimeException) {
                    null
                }
        } else if (!on) {
            ringback?.release()
            ringback = null
        }
    }

    private fun stopRing() {
        ring?.stop()
        ring = null
        vibrator?.cancel()
        vibrator = null
        screen?.let { if (it.isHeld) it.release() }
        screen = null
        ringingId = ""
    }

    /**
     * Turns the display on while a call rings, also where the full-screen call screen isn't
     * allowed and only the notification shows. The display then goes off as it normally would.
     */
    @Suppress("DEPRECATION") // no other way for a service; activities use setTurnScreenOn
    private fun wakeScreen() {
        screen =
            getSystemService(PowerManager::class.java)
                .newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "IntercomSatellite:ringing",
                )
                .apply { acquire(60_000) }
    }

    /** Vibrates while a call rings, as the phone does for its own calls; silent mode stays silent. */
    private fun vibrate() {
        val audio = getSystemService(AudioManager::class.java)
        if (audio == null || audio.ringerMode == AudioManager.RINGER_MODE_SILENT) return
        val v =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                getSystemService(VibratorManager::class.java).defaultVibrator
            else getSystemService(Vibrator::class.java)
        if (v == null || !v.hasVibrator()) return
        vibrator = v
        v.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
        )
    }

    /**
     * Turns the screen off while the phone is held to the ear, so a cheek cannot tap the call
     * screen.
     */
    private fun syncProximity(e: Engine) {
        val near = e.active() && e.audio.earpiece()
        if (near && proximity == null) {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            // Released when the call leaves the earpiece; the timeout only guards against a leak.
            proximity =
                pm.newWakeLock(
                        PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                        "IntercomSatellite:proximity",
                    )
                    .apply { acquire(4 * 60 * 60 * 1000L) }
        } else if (!near && proximity != null) {
            releaseProximity()
        }
    }

    /**
     * From the ring to the end of a call the CPU stays awake and Wi-Fi out of its power save, for
     * steady sound and pictures. Between calls Wi-Fi saves power: a call coming in still arrives,
     * a moment later. Since Android 14 the Wi-Fi lock acts as WIFI_MODE_FULL_LOW_LATENCY, which
     * works only while the app is on screen. The wake lock lets go after four hours at the latest,
     * should a call never end.
     */
    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: Android replaces it, see above
    private fun stayAwake(busy: Boolean) {
        if (busy && wake == null) {
            wake =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:call")
                    .apply { acquire(CALL_WAKE_MAX_MS) }
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager?
            if (wifi != null) {
                wifiLock =
                    wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "IntercomSatellite:call")
                        .apply {
                            setReferenceCounted(false)
                            acquire()
                        }
            }
        } else if (!busy && wake != null) {
            releaseWake()
        }
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private fun releaseProximity() {
        val p = proximity ?: return
        // A phone still at the ear keeps its screen off until it is taken away.
        if (p.isHeld) p.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        proximity = null
    }

    /**
     * The play button of a headset answers a ringing call and ends a running one; the call buttons
     * of headsets and cars reach the call through Telecom. For a call Telecom holds, Telecom
     * takes the play button too, and a session here would only show as media on a watch.
     */
    private fun syncButtons(e: Engine) {
        val wanted = e.active() && e.state != CallState.CALLING && !telecom.holding
        if (wanted && buttons == null) {
            val session = MediaSession(this, "IntercomSatellite")
            buttons = session
            session.setCallback(
                object : MediaSession.Callback() {
                    override fun onMediaButtonEvent(intent: Intent): Boolean {
                        val key = keyEvent(intent)
                        if (key == null || key.action != KeyEvent.ACTION_DOWN) return false
                        return when (key.keyCode) {
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_PLAY,
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                headsetButton()
                                true
                            }
                            else -> false
                        }
                    }
                },
                main,
            )
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                    .build()
            )
            session.isActive = true
        } else if (!wanted && buttons != null) {
            releaseButtons()
        }
    }

    private fun releaseButtons() {
        val b = buttons ?: return
        b.isActive = false
        b.release()
        buttons = null
    }

    private fun headsetButton() {
        val e = engine ?: return
        if (e.state == CallState.RINGING) {
            // Answering needs the microphone; without the permission only the app can ask for it.
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            microphone()
            e.answer()
        } else if (e.active()) {
            e.finish(getString(R.string.msg_call_ended), true)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(availabilityTick)
        unregisterReceiver(availabilityChanges)
        getSharedPreferences("intercom", MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(settingsChanges)
        instance = null
        relayWatch.close()
        engine?.let {
            it.stop()
            engine = null
        }
        telecom.close()
        ringback(false)
        // Without the intercom every kiosk shows offline.
        KioskWidget.refreshStatus(this, widgetStatus)
        stopRing()
        releaseProximity()
        releaseButtons()
        getSystemService(NotificationManager::class.java).cancel(2)
        releaseWake()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile var instance: IntercomService? = null
        @Volatile var lastError: String = ""
        const val ENABLE = "enable"
        const val STOP = "stop"
        const val DECLINE = "decline"
        const val HANG_UP = "hangUp"
        const val DISMISS = "dismiss"
        const val RELOAD = "reload"
        private const val CALL_WAKE_MAX_MS = 4 * 60 * 60 * 1000L
        private const val RINGBACK_VOLUME = 80

        /** The least time between two updates of notification 1. */
        private const val NOTIFY_GAP_MS = 1_000L
        private const val CALL_NOTIFICATION = 3

        @Suppress("DEPRECATION")
        private fun keyEvent(intent: Intent): KeyEvent? =
            if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
    }
}
