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
import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarNotificationManager
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlin.math.max
import kotlin.math.roundToInt

class IntercomService : Service() {
    @Volatile internal var engine: Engine? = null
    private lateinit var telecom: TelecomCalls
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    /** Whether the wake lock was taken with the baby monitor's time limit. */
    private var wakeForMonitor = false
    private var proximity: PowerManager.WakeLock? = null
    private var screen: PowerManager.WakeLock? = null
    private var buttons: MediaSession? = null
    private var vibrator: Vibrator? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var relayWatch: RelayWatch
    private var ring: Ringtone? = null
    private var ringback: ToneGenerator? = null

    /** The baby monitor's connection alarm while it sounds, and the sound alerts already given. */
    private var alarm: Ringtone? = null
    private var alarmVibrator: Vibrator? = null
    private var alarmScreen: PowerManager.WakeLock? = null
    private var alarmShown = ""
    private var alertsShown = 0

    private var ringingId = ""
    private var ringShown = false
    private var ringNotification: Notification? = null
    private var missedShown = 0
    private var dndShown: Boolean? = null
    private var widgetStatus: String? = ""
    private var monitorWidget: String? = ""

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
        // The baby monitor's own, so it shows even with the intercom's notification turned off. Of
        // default importance, without sound or vibration, so its pacifier shows in the status bar:
        // Android leaves a silent notification's icon out.
        val monitorChannel =
            NotificationChannel(MONITOR, getString(R.string.channel_monitor), NotificationManager.IMPORTANCE_DEFAULT)
        monitorChannel.description = getString(R.string.channel_monitor_description)
        monitorChannel.setShowBadge(false)
        monitorChannel.setSound(null, null)
        monitorChannel.enableVibration(false)
        nm.createNotificationChannel(monitorChannel)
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
        // The baby monitor plays its alarm and vibrates itself; the channels only show.
        for ((id, name) in listOf(MONITOR_ALARM to R.string.channel_monitor_alarm, MONITOR_ALERT to R.string.channel_monitor_alert)) {
            val channel = NotificationChannel(id, getString(name), NotificationManager.IMPORTANCE_HIGH)
            channel.setSound(null, null)
            channel.enableVibration(false)
            channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            nm.createNotificationChannel(channel)
        }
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
            STOP_MONITOR -> {
                engine?.monitor?.stop()
                return START_NOT_STICKY
            }
            STOP_SENDING -> {
                engine?.sender?.stop()
                return START_NOT_STICKY
            }
            SILENCE -> {
                engine?.monitor?.silence()
                return START_NOT_STICKY
            }
            MONITOR_ALWAYS -> {
                engine?.monitor?.playAlways(intent?.getBooleanExtra("on", false) == true)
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
     * answered call, the baby monitor's under its own while it listens, else 1. Going back to 1
     * removes the other; updating it would not when the user turned the channel of 1 off, as
     * Android drops updates there.
     */
    private fun foreground(shown: Notification) {
        val e = engine
        val call = callShown(e)
        val id = ongoingId(e)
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

    private fun ongoingId(e: Engine?): Int =
        when {
            callShown(e) -> CALL_NOTIFICATION
            e != null && (e.monitor.running() || e.sender.running) && !e.active() -> MONITOR_NOTIFICATION
            else -> 1
        }

    /** Posts the service's notification when it changes, a change that comes too soon later. */
    private fun postOngoing(e: Engine) {
        val call = callShown(e)
        val text = ongoingText(e)
        if (ongoingId(e) != shownId) {
            foreground(ongoing(text))
            return
        }
        val key =
            (if (call) "call " else "") + text + " " + monitorLevel(e) + " " + e.monitor.always + " " +
                e.sender.running + e.sender.listeners + e.sender.sound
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
        val e = engine
        // The baby monitor shows itself, unless a call runs; a call's text comes first.
        if (e != null && e.monitor.running() && !e.active()) return monitorOngoing(e)
        if (e != null && e.sender.running && !e.active()) return senderOngoing(e)
        // During the baby monitor the notification opens it, and its button stops it, not the intercom.
        val monitor = engine?.monitor?.running() == true
        val open =
            if (monitor) openApp(23)
            else
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
        val stop =
            PendingIntent.getService(
                this,
                if (monitor) 12 else 10,
                Intent(this, IntercomService::class.java).setAction(if (monitor) STOP_MONITOR else STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(this, "active")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                        null as Icon?,
                        getString(if (monitor) R.string.monitor_stop else R.string.notif_turn_off),
                        stop,
                    )
                    .build()
            )
            .build()
    }

    /**
     * This phone sending its room: how many listen and whether the room makes a sound, with a
     * button to stop.
     */
    private fun senderOngoing(e: Engine): Notification {
        val s = e.sender
        val stop =
            PendingIntent.getService(
                this,
                14,
                Intent(this, IntercomService::class.java).setAction(STOP_SENDING),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val text =
            when {
                s.listeners == 0 -> getString(R.string.send_monitor_nobody)
                s.sound -> resources.getQuantityString(R.plurals.send_monitor_sound, s.listeners, s.listeners)
                else -> resources.getQuantityString(R.plurals.send_monitor_listening, s.listeners, s.listeners)
            }
        return Notification.Builder(this, MONITOR)
            .setSmallIcon(R.drawable.ic_pacifier)
            .setContentTitle(getString(R.string.send_monitor_title))
            .setContentText(text)
            .setContentIntent(openApp(24))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action(R.drawable.ic_call_end, R.string.monitor_stop, stop))
            .build()
    }

    /**
     * The baby monitor's notification: the room, its state, and while it plays the room's level as
     * a bar, with buttons to play the room always or only on a sound, and to stop.
     */
    private fun monitorOngoing(e: Engine): Notification {
        val m = e.monitor
        val always =
            PendingIntent.getService(
                this,
                13,
                Intent(this, IntercomService::class.java).setAction(MONITOR_ALWAYS).putExtra("on", !m.always),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stop =
            PendingIntent.getService(
                this,
                12,
                Intent(this, IntercomService::class.java).setAction(STOP_MONITOR),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val b =
            Notification.Builder(this, MONITOR)
                .setSmallIcon(R.drawable.ic_pacifier)
                .setContentTitle(m.peer?.let { e.config.display(it) } ?: getString(R.string.monitor_action))
                .setContentText(monitorStatus(this, e.monitor))
                .setSubText(getString(R.string.monitor_action))
                .setContentIntent(openApp(23))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(
                    action(
                        if (m.always) R.drawable.ic_pacifier else R.drawable.ic_volume_up,
                        if (m.always) R.string.monitor_only_sound else R.string.monitor_always,
                        always,
                    )
                )
                .addAction(action(R.drawable.ic_call_end, R.string.monitor_stop, stop))
        val level = monitorLevel(e)
        if (level >= 0) b.setProgress(100, level, false)
        return b.build()
    }

    /**
     * The room's level in percent for the notification's bar while the room plays and the screen
     * is on, else -1: with the screen off nobody sees it, and the notification is not redrawn.
     */
    private fun monitorLevel(e: Engine): Int {
        val m = e.monitor
        if (!m.running() || e.active() || !m.linked || !(m.gateOpen || m.always)) return -1
        if (getSystemService(PowerManager::class.java)?.isInteractive != true) return -1
        // In steps of 5 %, so a level that hardly moves does not redraw the notification.
        return (m.heardShare() * 20).roundToInt() * 5
    }

    fun update() {
        if (instance !== this) return
        val e = engine ?: return
        val nm = getSystemService(NotificationManager::class.java)
        relayWatch.sync(e)
        stayAwake(e.active() || e.monitor.running(), e.monitor.running())
        syncMonitor(e)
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
        // Its state changes only now and then, so also during a call.
        monitorWidget = MonitorWidget.refresh(this, monitorWidget)
        syncProximity(e)
        syncButtons(e)
        if (!e.active() && !e.monitor.talking && !e.sender.running && microphone) {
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
        val m = e.monitor
        val p = m.peer
        // A call shows first; the monitor keeps running beside it.
        if (p != null && !e.active()) {
            val name = e.config.display(p)
            return when {
                !m.linked -> getString(R.string.notif_monitor_waiting, name)
                m.gateOpen -> getString(R.string.notif_monitor_sound, name)
                else ->
                    getString(
                        R.string.notif_monitor_quiet,
                        name,
                        DateFormat.getTimeFormat(this).format(java.util.Date(m.gateSince)),
                    )
            }
        }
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
    private fun stayAwake(busy: Boolean, monitor: Boolean) {
        val held = wake
        if (busy && held != null) {
            // A baby monitor started during a call runs the night, and a lock that ran out while
            // still needed is taken again; acquiring it anew sets its new time limit.
            if ((monitor && !wakeForMonitor) || !held.isHeld) {
                held.acquire(if (monitor) MONITOR_WAKE_MAX_MS else CALL_WAKE_MAX_MS)
                wakeForMonitor = monitor
            }
        } else if (busy) {
            wakeForMonitor = monitor
            wake =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:call")
                    // The baby monitor runs the night.
                    .apply {
                        setReferenceCounted(false)
                        acquire(if (monitor) MONITOR_WAKE_MAX_MS else CALL_WAKE_MAX_MS)
                    }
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

    // ---------------------------------------------------------------- baby monitor

    /** The baby monitor's sound alert and connection alarm, as the engine reports them. */
    private fun syncMonitor(e: Engine) {
        val m = e.monitor
        if (!m.running()) alertsShown = 0
        else if (m.alerts != alertsShown) {
            alertsShown = m.alerts
            monitorAlert(e)
        }
        val reason = m.alarm
        if (reason == alarmShown) return
        alarmShown = reason
        if (reason.isEmpty()) stopAlarm() else startAlarm(reason)
    }

    /** Sound in the room after a long quiet: a short vibration, and a notice while the screen is off. */
    private fun monitorAlert(e: Engine) {
        defaultVibrator()?.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 400, 250, 400), -1),
            alarmAttributes(),
        )
        if (getSystemService(PowerManager::class.java).isInteractive) return
        val p = e.monitor.peer
        val name = if (p == null) getString(R.string.fallback_kiosk) else e.config.display(p)
        getSystemService(NotificationManager::class.java)
            .notify(
                MONITOR_ALERT_NOTIFICATION,
                Notification.Builder(this, MONITOR_ALERT)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(getString(R.string.notif_monitor_alert, name))
                    .setContentIntent(openApp(20))
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setTimeoutAfter(MONITOR_ALERT_SHOWN_MS)
                    .build(),
            )
    }

    /**
     * The connection is gone: a loud alarm on the alarm stream, vibration and a notice over the
     * lock screen, until the user stops it. Silent mode and Do not disturb do not hold it back; the
     * user started the monitor on purpose.
     */
    private fun startAlarm(reason: String) {
        stopAlarmSound()
        try {
            val uri =
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            alarm =
                RingtoneManager.getRingtone(this, uri)?.apply {
                    audioAttributes = alarmAttributes()
                    isLooping = true
                    play()
                }
        } catch (ignored: Exception) {
        }
        alarmVibrator =
            defaultVibrator()?.apply {
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 1000, 600), 0), alarmAttributes())
            }
        @Suppress("DEPRECATION") // no other way for a service; activities use setTurnScreenOn
        alarmScreen =
            getSystemService(PowerManager::class.java)
                .newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "IntercomSatellite:monitorAlarm",
                )
                .apply { acquire(60_000) }
        val open = openApp(21)
        val silence =
            PendingIntent.getService(
                this,
                22,
                Intent(this, IntercomService::class.java).setAction(SILENCE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        getSystemService(NotificationManager::class.java)
            .notify(
                MONITOR_ALARM_NOTIFICATION,
                Notification.Builder(this, MONITOR_ALARM)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(getString(R.string.monitor_action))
                    .setContentText(reason)
                    .setStyle(Notification.BigTextStyle().bigText(reason))
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(open)
                    .setFullScreenIntent(open, true)
                    .setOngoing(true)
                    .addAction(action(R.drawable.ic_call_end, R.string.monitor_silence, silence))
                    .build(),
            )
    }

    private fun stopAlarm() {
        stopAlarmSound()
        getSystemService(NotificationManager::class.java).cancel(MONITOR_ALARM_NOTIFICATION)
    }

    private fun stopAlarmSound() {
        alarm?.stop()
        alarm = null
        alarmVibrator?.cancel()
        alarmVibrator = null
        alarmScreen?.let { if (it.isHeld) it.release() }
        alarmScreen = null
    }

    private fun openApp(request: Int): PendingIntent =
        PendingIntent.getActivity(
            this,
            request,
            Intent(this, MonitorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun alarmAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    private fun defaultVibrator(): Vibrator? {
        val v =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                getSystemService(VibratorManager::class.java).defaultVibrator
            else getSystemService(Vibrator::class.java)
        return if (v != null && v.hasVibrator()) v else null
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
        stopAlarm()
        // Without the intercom every kiosk shows offline.
        KioskWidget.refreshStatus(this, widgetStatus)
        MonitorWidget.refresh(this, monitorWidget)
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
        const val STOP_MONITOR = "stopMonitor"
        const val STOP_SENDING = "stopSending"
        const val MONITOR_ALWAYS = "monitorAlways"
        const val SILENCE = "silence"
        private const val CALL_WAKE_MAX_MS = 4 * 60 * 60 * 1000L
        private const val MONITOR_WAKE_MAX_MS = 14 * 60 * 60 * 1000L
        private const val MONITOR = "monitor"
        private const val MONITOR_ALARM = "monitorAlarm"
        private const val MONITOR_ALERT = "monitorAlert"
        private const val MONITOR_ALARM_NOTIFICATION = 4
        private const val MONITOR_ALERT_NOTIFICATION = 5
        private const val MONITOR_ALERT_SHOWN_MS = 60_000L
        private const val RINGBACK_VOLUME = 80

        /** The least time between two updates of notification 1. */
        private const val NOTIFY_GAP_MS = 1_000L
        private const val CALL_NOTIFICATION = 3
        private const val MONITOR_NOTIFICATION = 6

        @Suppress("DEPRECATION")
        private fun keyEvent(intent: Intent): KeyEvent? =
            if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
    }
}
