package me.meiser79.intercomsatellite

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Home screen (availability + kiosk list) and the in-call screen, which swap inside the same
 * activity.
 */
internal class MainActivity : AppCompatActivity(), CallPanel.Host, KioskDialogs.Host {
    private val handler = Handler(Looper.getMainLooper())
    private val permissions = PermissionHelper(this)
    private val ticker: Runnable =
        object : Runnable {
            override fun run() {
                if (!resumed && !pip) return
                refresh()
                handler.postDelayed(this, TICK_MS)
            }
        }
    private val endCallOnBack =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                confirmEndCall()
            }
        }

    private lateinit var config: Config
    private lateinit var dialogs: KioskDialogs
    private lateinit var callPanel: CallPanel
    private lateinit var toolbar: MaterialToolbar
    private lateinit var homeContent: View
    private lateinit var callContent: View

    private lateinit var statusTitle: TextView
    private lateinit var statusHint: TextView
    private lateinit var dndUntil: TextView
    private lateinit var textError: TextView
    private lateinit var emptyTitle: TextView
    private lateinit var btnPower: MaterialButton
    private lateinit var btnEnable: MaterialButton
    private lateinit var btnSnooze: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnAnnounce: MaterialButton
    private lateinit var btnAddKiosk: MaterialButton
    private lateinit var switchDnd: MaterialSwitch
    private lateinit var switchSendMonitor: MaterialSwitch
    private lateinit var dndGroup: View
    private lateinit var cardEmpty: View
    private lateinit var actions: View
    private lateinit var kioskList: LinearLayout

    private var fingerprint = ""
    private var resumed = false
    private var pip = false
    private lateinit var pipFrame: View
    private lateinit var pipView: TextureView
    private lateinit var pipSelfView: TextureView
    private var pipSurface: Surface? = null
    private var pipSelf: SurfaceTexture? = null
    private var pipParams = ""
    /** The window to enter on leaving the app before Android 12, when there is video. */
    private var pipOnLeave: PictureInPictureParams? = null
    private var answerPending = false

    /** Whether the notification's answer asked for the camera too. */
    private var answerWithVideo = false

    /** The setup checklist gets one question per return to the app, once the intercom runs. */
    private var checklistPending = false
    private var quickStarted = false
    private var quickPeer = ""
    private var quickVideo = false
    private var quickUntil = 0L

    /** The kiosk a baby monitor widget asked to listen to, until it is reachable or time runs out. */
    private var quickMonitor = ""
    private var announceSince = 0L
    private var quickAnnounce = ""

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        config = Config(this)
        dialogs = KioskDialogs(this, config, this)
        setContentView(R.layout.activity_main)
        // Before the call screen's: back leaves full screen before it ends the call.
        onBackPressedDispatcher.addCallback(this, endCallOnBack)
        bindViews()
        Ui.applyBottomInsets(findViewById(R.id.scroll))
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        handleIntent(intent)
        render(engine())
    }

    private fun bindViews() {
        toolbar = findViewById(R.id.toolbar)
        toolbar.setTitle(R.string.app_name)
        toolbar.inflateMenu(R.menu.main_menu)
        toolbar.setOnMenuItemClickListener { onMenuItem(it) }

        pipFrame = findViewById(R.id.pip_frame)
        pipView = findViewById(R.id.pip_video)
        pipSelfView = findViewById(R.id.pip_self)
        pipView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    val surface = Surface(t)
                    pipSurface = surface
                    engine()?.video?.farSurface(VideoPipe.PIP, surface)
                }

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    engine()?.video?.farSurface(VideoPipe.PIP, null)
                    pipSurface?.release()
                    pipSurface = null
                    return true
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }
        pipSelfView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    pipSelf = t
                }

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    engine()?.video?.selfSurface(VideoPipe.PIP, null)
                    pipSelf = null
                    return true
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }

        homeContent = findViewById(R.id.home_content)
        callContent = findViewById(R.id.call_content)
        callPanel = CallPanel(callContent, findViewById(R.id.full_frame), config, this)

        statusTitle = homeContent.findViewById(R.id.status_title)
        statusHint = homeContent.findViewById(R.id.status_hint)
        btnPower = homeContent.findViewById(R.id.btn_power)
        btnEnable = homeContent.findViewById(R.id.btn_enable)
        dndGroup = homeContent.findViewById(R.id.dnd_group)
        switchDnd = homeContent.findViewById(R.id.switch_dnd)
        switchSendMonitor = homeContent.findViewById(R.id.switch_send_monitor)
        dndUntil = homeContent.findViewById(R.id.dnd_until)
        btnSnooze = homeContent.findViewById(R.id.btn_snooze)
        textError = homeContent.findViewById(R.id.text_error)
        btnRefresh = homeContent.findViewById(R.id.btn_refresh)
        kioskList = homeContent.findViewById(R.id.kiosk_list)
        cardEmpty = homeContent.findViewById(R.id.card_empty)
        emptyTitle = homeContent.findViewById(R.id.empty_title)
        actions = homeContent.findViewById(R.id.actions)
        btnAnnounce = homeContent.findViewById(R.id.btn_announce)
        btnAddKiosk = homeContent.findViewById(R.id.btn_add_kiosk)

        btnPower.setOnClickListener { IntercomControl.stop(this) }
        btnSnooze.setOnClickListener { dialogs.snooze() }
        btnRefresh.setOnClickListener { engine()?.refresh() }
        btnAnnounce.setOnClickListener { dialogs.chooseAnnouncement() }
        btnAddKiosk.setOnClickListener { dialogs.addPeer() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        invalidate()
    }

    private fun handleIntent(intent: Intent) {
        answerPending = intent.getBooleanExtra(EXTRA_ANSWER, false)
        answerWithVideo = intent.getBooleanExtra(EXTRA_ANSWER_VIDEO, false)
        // A ringing call: over the lock screen and with the display on right away. render() sets
        // these too, but an activity that was already open, stopped behind the lock screen, would
        // never resume to render.
        if (intent.hasExtra(EXTRA_CALL)) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val wanted = intent.getStringExtra(EXTRA_QUICK_PEER)
        if (!wanted.isNullOrEmpty()) {
            quickPeer = wanted
            quickVideo = intent.getBooleanExtra(EXTRA_QUICK_VIDEO, false)
            quickUntil = System.currentTimeMillis() + QUICK_CALL_WINDOW_MS
            quickStarted = false
            // Lets the launcher rank the kiosks called most often first.
            getSystemService(ShortcutManager::class.java)?.reportShortcutUsed("kiosk:$wanted")
        }
        val monitor = intent.getStringExtra(EXTRA_QUICK_MONITOR)
        if (!monitor.isNullOrEmpty()) {
            quickMonitor = monitor
            quickUntil = System.currentTimeMillis() + QUICK_CALL_WINDOW_MS
            quickStarted = false
        }
        val announce = intent.getStringExtra(EXTRA_ANNOUNCE)
        if (!announce.isNullOrEmpty()) {
            quickPeer = ""
            quickAnnounce = announce
            announceSince = System.currentTimeMillis()
            quickUntil = announceSince + QUICK_CALL_WINDOW_MS
            quickStarted = false
        }
    }

    override fun onResume() {
        super.onResume()
        KioskWidget.refreshAll(this)
        checklistPending = true
        invalidate()
        resumed = true
        handler.post(ticker)
        engine()?.setVisible(true)
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(ticker)
        val e = engine()
        if (e != null) {
            e.setVisible(false)
            if (!e.handsFree) e.talk(false)
        }
        super.onPause()
    }

    override fun onStop() {
        // The camera only sends while a call screen is visible; turning the phone keeps it on.
        val e = engine()
        if (e != null && e.cameraOn && !isChangingConfigurations) e.camera(false)
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Turned or resized here rather than recreated: the kiosk tiles take the new width.
        fingerprint = ""
        refresh()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        pip = inPip
        pipFrame.isVisible = inPip
        if (inPip) handler.post(ticker)
        else {
            // A hidden TextureView keeps its surface, which would keep taking the kiosk's picture
            // from the call screen.
            engine()?.let {
                it.video.farSurface(VideoPipe.PIP, null)
                it.video.selfSurface(VideoPipe.PIP, null)
            }
            invalidate()
        }
    }

    /**
     * Leaving the app during a call with video shrinks it to a picture-in-picture window instead
     * of hiding it, so the camera keeps sending; the window shows the kiosk's picture, or this
     * phone's camera without one, and closes when the call ends.
     */
    private fun syncPip(e: Engine?) {
        val shown = e != null && e.active()
        val far = shown && e!!.farCamera && e.video.farShown
        val self = shown && !far && e!!.cameraOn
        val video = far || self
        if (pip && !video) {
            moveTaskToBack(false)
            return
        }
        if (pip) {
            pipView.visibility = if (far) View.VISIBLE else View.INVISIBLE
            pipSelfView.visibility = if (self) View.VISIBLE else View.INVISIBLE
            pipSurface?.let { e!!.video.farSurface(VideoPipe.PIP, it) }
            e!!.video.selfSurface(VideoPipe.PIP, if (self) pipSelf else null)
            return
        }
        val width = if (far) e!!.video.farWidth else if (self) e!!.video.selfWidth else 0
        val height = if (far) e!!.video.farHeight else if (self) e!!.video.selfHeight else 0
        // The window grows out of the picture on the call screen.
        val from = if (far) callPanel.farBounds() else if (self) callPanel.selfBounds() else null
        val key = "$video:${width}x$height:$from"
        if (key == pipParams) return
        pipParams = key
        val params = PictureInPictureParams.Builder().setSourceRectHint(from)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.setAutoEnterEnabled(video)
        // Android takes aspect ratios between 1:2.39 and 2.39:1.
        if (width > 0 && height > 0 && width * 100 <= height * 239 && height * 100 <= width * 239)
            params.setAspectRatio(Rational(width, height))
        val built = params.build()
        setPictureInPictureParams(built)
        pipOnLeave = if (video) built else null
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12 enters the window by itself, from the auto-enter flag.
        val params = pipOnLeave
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !pip && params != null)
            enterPictureInPictureMode(params)
    }

    override fun engine(): Engine? = IntercomService.instance?.engine

    override fun invalidate() {
        fingerprint = ""
    }

    // ---------------------------------------------------------------- polling

    private fun refresh() {
        val e = engine()
        // An open kiosk menu follows a baby monitor announced meanwhile.
        dialogs.refresh(e)
        val current = fingerprint(e)
        if (current != fingerprint) {
            fingerprint = current
            render(e)
        }
        if (e != null && e.active()) callPanel.tick(e)
        syncPip(e)
        if (answerPending &&
            e != null &&
            e.state == CallState.RINGING &&
            e.callId == intent.getStringExtra(EXTRA_CALL)
        ) {
            answerPending = false
            if (answerWithVideo) acceptVideoCall() else acceptCall()
        }
        if (quickPeer.isNotEmpty()) continueQuickCall(e)
        if (quickAnnounce.isNotEmpty()) continueQuickAnnouncement(e)
        if (quickMonitor.isNotEmpty()) continueQuickMonitor(e)
    }

    /**
     * Starts the baby monitor a widget asked for once the kiosk's plugin answered, or opens its
     * screen when it listens already.
     */
    private fun continueQuickMonitor(e: Engine?) {
        val id = quickMonitor
        if (e == null) {
            if (System.currentTimeMillis() > quickUntil) {
                quickMonitor = ""
                Ui.toast(this, R.string.toast_peer_unreachable)
            } else if (!quickStarted && config.key().isNotEmpty()) {
                quickStarted = true
                IntercomControl.enable(this, permissions)
            }
            return
        }
        val m = e.monitor
        if (m.peer?.id == id) {
            quickMonitor = ""
            startActivity(Intent(this, MonitorActivity::class.java))
            return
        }
        val p = e.peers.values.filter { it.id == id && it.babyMonitor != BabyMonitor.Probe.NONE }.minByOrNull { it.viaRelay }
        when {
            p?.babyMonitor == BabyMonitor.Probe.AVAILABLE -> {
                quickMonitor = ""
                m.start(p)
                startActivity(Intent(this, MonitorActivity::class.java))
            }
            p?.babyMonitor == BabyMonitor.Probe.OTHER_KEY || p?.babyMonitor == BabyMonitor.Probe.OTHER_TLS -> {
                quickMonitor = ""
                Ui.toast(this, refusal(p.babyMonitor))
            }
            System.currentTimeMillis() > quickUntil -> {
                quickMonitor = ""
                Ui.toast(this, getString(R.string.monitor_unavailable, config.peerName(id)))
            }
        }
    }

    /** Everything that changes what is on screen; the UI is only rebuilt when this string changes. */
    private fun fingerprint(e: Engine?): String {
        if (e == null) return "off" + IntercomService.lastError
        val f = StringBuilder()
        f.append(e.state)
            .append(e.callId)
            .append(e.detail)
            .append(e.broadcast)
            .append(e.announcementTitle)
            .append(e.audio.microphoneAvailable)
            // Also changed by a watch, the car or a headset, not only by the call screen's buttons.
            .append(e.sending)
            .append(e.handsFree)
            .append(e.speaker)
            .append(e.peerVideo)
            .append(e.cameraOn)
            .append(e.farCamera)
            .append(e.video.farShown)
            .append(e.video.selfWidth)
            .append(e.video.farWidth)
            .append(e.video.farHeight)
            .append(e.cameraReady())
            .append(config.dnd())
            .append(config.dndUntil())
            .append(config.androidDnd())
            .append(config.quiet())
            .append(IntercomService.lastError)
        e.relay?.let { f.append(it.state()).append(it.port()) }
        for (p in Peers.sorted(e, config)) {
            f.append(p.name)
                .append(p.status)
                .append(p.ready)
                .append(p.video)
                .append(p.host)
                .append(p.viaRelay)
                .append(config.alias(p.id))
                .append(config.favorite(p.id))
        }
        return f.toString()
    }

    // ---------------------------------------------------------------- rendering

    private fun render(e: Engine?) {
        val calling = e != null && e.active()
        homeContent.isVisible = !calling
        callContent.isVisible = calling
        toolbar.menu.setGroupVisible(R.id.group_main, !calling)
        endCallOnBack.isEnabled = calling
        // Only a call may appear above the lock screen or wake the display. Otherwise the app
        // would stay on top of the keyguard whenever it was open while the phone locked.
        setShowWhenLocked(calling)
        setTurnScreenOn(calling && e!!.state == CallState.RINGING)
        // The screen stays on through a call, which is watched or held rather than touched; held
        // to the ear, the proximity lock still turns it off.
        if (calling) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (calling) callPanel.render(e!!)
        else {
            callPanel.leaveFullScreen()
            renderHome(e)
        }
        // Not while a widget, shortcut or notification is about to start something.
        if (checklistPending &&
            resumed &&
            e != null &&
            !calling &&
            !answerPending &&
            quickPeer.isEmpty() &&
            quickAnnounce.isEmpty()
        ) {
            checklistPending = false
            SetupChecklist.next(this, config, permissions)
        }
    }

    private fun renderHome(e: Engine?) {
        val on = e != null
        renderAvailability(e)

        showText(textError, IntercomService.lastError)

        btnRefresh.isVisible = on
        actions.isVisible = on
        btnAnnounce.isEnabled = e != null && Peers.anyReady(e)

        kioskList.removeAllViews()
        val hasPeers = e != null && e.peers.isNotEmpty()
        cardEmpty.isVisible = !hasPeers
        emptyTitle.setText(if (on) R.string.empty_searching_title else R.string.empty_off_title)
        if (e == null || !hasPeers) return
        // Tiles side by side, two to a row on a phone and three on a wider screen or turned.
        val columns = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        val gap = (8 * resources.displayMetrics.density).roundToInt()
        var row: LinearLayout? = null
        var inRow = 0
        for (p in Peers.sorted(e, config)) {
            if (inRow == columns) row = null
            val current =
                row
                    ?: LinearLayout(this).also {
                        it.orientation = LinearLayout.HORIZONTAL
                        val lp =
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                        lp.topMargin = gap
                        kioskList.addView(it, lp)
                        row = it
                        inRow = 0
                    }
            val tile = createKioskRow(e, p, current)
            if (inRow > 0)
                tile.updateLayoutParams<ViewGroup.MarginLayoutParams> { marginStart = gap }
            current.addView(tile)
            inRow++
        }
        // An unfilled last row keeps its tiles as wide as the others. The filler matches the row's
        // height like the tiles: a row with any other child would take that child's height and
        // leave the tiles, which match the row, at none.
        val last = row ?: return
        while (inRow < columns) {
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.marginStart = gap
            last.addView(Space(this), lp)
            inRow++
        }
    }

    private fun renderAvailability(e: Engine?) {
        val on = e != null
        val title =
            when {
                !on -> R.string.status_offline
                config.dnd() -> R.string.status_dnd
                config.androidDnd() -> R.string.status_android_dnd
                config.quiet() -> R.string.status_quiet
                else -> R.string.status_online
            }
        statusTitle.setText(title)
        statusTitle.setTextColor(if (on) Ui.primary(this) else Ui.onSurfaceVariant(this))
        statusHint.text =
            if (on) getString(R.string.status_online_hint, config.name(), localAddress())
            else getString(R.string.status_offline_hint)

        btnPower.isVisible = on
        val needsKey = config.key().isEmpty()
        btnEnable.isVisible = !on
        btnEnable.setText(if (needsKey) R.string.action_setup else R.string.action_enable)
        btnEnable.setOnClickListener {
            if (needsKey) openSettings() else IntercomControl.enable(this, permissions)
        }

        dndGroup.isVisible = on
        switchSendMonitor.setOnCheckedChangeListener(null)
        switchSendMonitor.isChecked = engine()?.sender?.running == true
        switchSendMonitor.setOnCheckedChangeListener { _, checked -> sendMonitor(checked) }
        switchDnd.setOnCheckedChangeListener(null)
        switchDnd.isChecked = config.dnd()
        switchDnd.setOnCheckedChangeListener { _, checked ->
            config.setDnd(checked)
            engine()?.changed()
            invalidate()
        }
        if (config.dnd()) {
            val until = config.dndUntil()
            dndUntil.text =
                if (until == 0L) getString(R.string.dnd_until_manual)
                else
                    getString(
                        R.string.dnd_until_time,
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                            .format(Date(until)),
                    )
            dndUntil.visibility = View.VISIBLE
        } else {
            dndUntil.visibility = View.GONE
        }
    }

    /**
     * This phone as the baby monitor in its room. Android opens the microphone only for an app on
     * screen, so it starts here and the service keeps it while it sends.
     */
    private fun sendMonitor(on: Boolean) {
        if (!on) {
            engine()?.sender?.stop()
            invalidate()
            return
        }
        permissions.requireMicrophone {
            val service = IntercomService.instance
            val e = service?.engine
            if (service == null || e == null) {
                invalidate()
                return@requireMicrophone
            }
            service.microphone()
            if (!e.sender.start()) Ui.toast(this, getString(R.string.send_monitor_failed, e.sender.problem))
            service.update()
            invalidate()
        }
        // Denied: the switch goes back off.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) invalidate()
    }

    /**
     * Where the kiosks reach the phone: through the relay while its tunnel is up (it pauses at
     * home, so that is away, also on someone else's Wi-Fi), else the phone's LAN address.
     */
    private fun localAddress(): String {
        val r = engine()?.relay
        if (r != null && r.state() == RelayClient.State.CONNECTED) return getString(R.string.via_relay)
        val ip = Discovery.localIp()
        return ip.ifEmpty { getString(R.string.no_local_network) }
    }

    private fun createKioskRow(e: Engine, p: Peer, parent: ViewGroup): View {
        val row = LayoutInflater.from(this).inflate(R.layout.item_kiosk, parent, false)
        row.findViewById<ImageView>(R.id.kiosk_glyph)
            .setImageResource(RoomIcons.drawable(config.icon(p.id)))
        row.findViewById<TextView>(R.id.kiosk_name).text = config.display(p)
        row.findViewById<View>(R.id.kiosk_favorite).isVisible = config.favorite(p.id)
        // Online, Do not disturb or not reachable; the info button below explains the reason.
        val badge = row.findViewById<ImageView>(R.id.kiosk_badge)
        badge.setImageResource(
            when {
                p.ready -> R.drawable.status_online
                p.status == Peer.Status.DND -> R.drawable.status_dnd
                else -> R.drawable.status_offline
            }
        )
        badge.contentDescription = getString(p.status.label)
        row.findViewById<TextView>(R.id.kiosk_host).text = p.host

        val call = row.findViewById<MaterialButton>(R.id.kiosk_call)
        val video = row.findViewById<MaterialButton>(R.id.kiosk_video)
        val info = row.findViewById<MaterialButton>(R.id.kiosk_info)
        call.isVisible = p.ready
        call.contentDescription = getString(R.string.kiosk_call_description, config.display(p))
        val videoReady = p.ready && p.video && e.cameraReady()
        video.isVisible = videoReady
        video.contentDescription =
            getString(R.string.kiosk_video_call_description, config.display(p))
        video.setOnClickListener { callPeer(e, p, true) }
        info.isVisible = !p.ready
        call.setOnClickListener { callPeer(e, p) }
        info.setOnClickListener { dialogs.explain(p) }
        row.findViewById<View>(R.id.kiosk_more).setOnClickListener { dialogs.roomOptions(e, p) }
        return row
    }

    // ---------------------------------------------------------------- actions

    /** Why the kiosk's plugin cannot be listened to: another key, or another encryption. */
    private fun refusal(probe: BabyMonitor.Probe): Int =
        if (probe == BabyMonitor.Probe.OTHER_TLS) R.string.monitor_other_tls else R.string.monitor_other_key

    /** Listens to the kiosk's room, from its menu, and shows the monitor. */
    override fun openMonitor(p: Peer) {
        val e = engine() ?: return
        val listening = e.monitor.peer?.id == p.id
        if (!listening && (p.babyMonitor == BabyMonitor.Probe.OTHER_KEY || p.babyMonitor == BabyMonitor.Probe.OTHER_TLS)) {
            Ui.toast(this, refusal(p.babyMonitor))
            return
        }
        if (!listening) e.monitor.start(p)
        startActivity(Intent(this, MonitorActivity::class.java))
    }

    private fun onMenuItem(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_history -> startActivity(Intent(this, HistoryActivity::class.java))
            R.id.action_groups -> startActivity(Intent(this, GroupsActivity::class.java))
            R.id.action_settings -> openSettings()
            else -> return false
        }
        return true
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /** Calls a kiosk; with video the camera is asked for too, and a refusal calls voice only. */
    private fun callPeer(e: Engine, p: Peer, withVideo: Boolean = false) {
        permissions.requireMicrophone {
            val call = Runnable {
                val service = IntercomService.instance ?: return@Runnable
                service.microphone()
                e.call(p, withVideo && permissions.has(Manifest.permission.CAMERA))
            }
            if (withVideo) withCamera(call) else call.run()
        }
    }

    /** Asks for the camera, then runs [action] either way (it checks the grant itself). */
    private fun withCamera(action: Runnable) {
        permissions.require(Manifest.permission.CAMERA, R.string.toast_camera_permission_denied, true, action)
    }

    override fun acceptCall() {
        val expected = engine()?.callId ?: return
        permissions.requireMicrophone {
            val service = IntercomService.instance ?: return@requireMicrophone
            val e = service.engine ?: return@requireMicrophone
            if (e.callId == expected) {
                service.microphone()
                e.answer()
            }
        }
    }

    override fun acceptVideoCall() {
        val expected = engine()?.callId ?: return
        permissions.requireMicrophone {
            withCamera {
                val service = IntercomService.instance ?: return@withCamera
                val e = service.engine ?: return@withCamera
                if (e.callId == expected) {
                    service.microphone()
                    e.answer(permissions.has(Manifest.permission.CAMERA))
                }
            }
        }
    }

    override fun toggleCamera() {
        val current = engine() ?: return
        if (current.cameraOn) {
            current.camera(false)
            return
        }
        val expected = current.callId
        permissions.require(Manifest.permission.CAMERA, R.string.toast_camera_permission_denied, false) {
            val e = engine()
            if (e == null || e.callId != expected) return@require
            if (!e.camera(true)) Ui.toast(this, R.string.toast_camera_unavailable)
        }
    }


    override fun startAnnouncement(members: Set<String>?, title: String) {
        permissions.requireMicrophone {
            val service = IntercomService.instance
            val e = service?.engine
            if (e == null) {
                Ui.toast(this, R.string.toast_enable_intercom)
                return@requireMicrophone
            }
            if (e.active()) {
                Ui.toast(this, R.string.toast_finish_call_first)
                return@requireMicrophone
            }
            service.microphone()
            e.announce(members?.let { LinkedHashSet(it) }, title)
            if (!e.active()) e.changed()
        }
    }

    private fun confirmEndCall() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.end_call_confirm)
            .setNegativeButton(R.string.keep_talking, null)
            .setPositiveButton(R.string.end) { _, _ ->
                engine()?.finish(getString(R.string.msg_call_ended), true)
            }
            .show()
    }

    // ---------------------------------------------------------------- widget / history quick call

    /** Calls the kiosk requested by a widget or the call history once it is reachable (max. 15 s). */
    private fun continueQuickCall(e: Engine?) {
        if (System.currentTimeMillis() > quickUntil) {
            quickPeer = ""
            Ui.toast(this, R.string.toast_peer_unreachable)
            return
        }
        if (e == null) {
            if (!quickStarted && config.key().isNotEmpty()) {
                quickStarted = true
                IntercomControl.enable(this, permissions)
            }
            return
        }
        if (e.active()) {
            quickPeer = ""
            Ui.toast(this, R.string.toast_finish_call_first)
            return
        }
        val p = Peers.ready(e, quickPeer)
        if (p != null) {
            quickPeer = ""
            // A kiosk without video, or a phone without a camera, gets a voice call.
            callPeer(e, p, quickVideo && p.video && e.cameraReady())
            return
        }
        val known = findKnownPeer(quickPeer)
        if (known == null) {
            quickPeer = ""
            Ui.toast(this, R.string.toast_peer_not_saved)
            return
        }
        try {
            probe(e, known)
        } catch (ex: Exception) {
            quickPeer = ""
            Ui.toast(this, R.string.toast_peer_address_invalid)
        }
    }

    /**
     * Starts the announcement requested by a widget once its rooms are reachable: right away when
     * all are, otherwise a moment after the first one, so rooms still being found join.
     */
    private fun continueQuickAnnouncement(e: Engine?) {
        val now = System.currentTimeMillis()
        if (now > quickUntil) {
            quickAnnounce = ""
            Ui.toast(this, R.string.toast_no_peer_ready)
            return
        }
        if (e == null) {
            if (!quickStarted && config.key().isNotEmpty()) {
                quickStarted = true
                IntercomControl.enable(this, permissions)
            }
            return
        }
        if (e.active()) {
            quickAnnounce = ""
            Ui.toast(this, R.string.toast_finish_call_first)
            return
        }
        var members: Set<String>? = null
        val title = AnnounceWidget.title(this, quickAnnounce)
        if (title == null) {
            quickAnnounce = ""
            Ui.toast(this, R.string.toast_group_missing)
            return
        }
        val wanted = LinkedHashSet<String>()
        if (AnnounceWidget.ALL == quickAnnounce) {
            val known = config.known()
            for (i in 0 until known.length()) {
                val item = known.optJSONObject(i)
                if (item != null && item.optString("id").isNotEmpty()) wanted.add(item.optString("id"))
            }
        } else {
            members = AnnounceWidget.group(this, quickAnnounce)!!.members
            wanted.addAll(members)
        }
        val ready = HashSet<String>()
        for (p in e.peers.values) if (p.ready && (members == null || p.id in members)) ready.add(p.id)
        if (ready.isEmpty() || (!ready.containsAll(wanted) && now - announceSince < ANNOUNCE_GATHER_MS)) {
            for (id in wanted) {
                val known = findKnownPeer(id)
                if (known == null || id in ready) continue
                try {
                    probe(e, known)
                } catch (ignored: Exception) {
                }
            }
            return
        }
        quickAnnounce = ""
        startAnnouncement(members, title)
    }

    private fun findKnownPeer(id: String): JSONObject? {
        val items = config.known()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i)
            if (item != null && id == item.optString("id")) return item
        }
        return null
    }

    private companion object {
        const val EXTRA_ANSWER = "answer"
        const val EXTRA_ANSWER_VIDEO = "answer_video"
        const val EXTRA_CALL = "call"
        const val EXTRA_QUICK_PEER = "quickPeer"
        const val EXTRA_QUICK_VIDEO = "quickVideo"
        const val EXTRA_ANNOUNCE = "announce"
        const val EXTRA_QUICK_MONITOR = "quickMonitor"

        /** How long an announcement from the widget waits for rooms still being found. */
        const val ANNOUNCE_GATHER_MS = 3000L
        const val TICK_MS = 200L
        const val QUICK_CALL_WINDOW_MS = 15_000L

        fun showText(view: TextView, text: String?) {
            view.text = text
            view.isVisible = !text.isNullOrEmpty()
        }

        /** Looks for a saved kiosk at its last address, unless that is already under way. */
        fun probe(e: Engine, known: JSONObject) {
            val host = known.optString("host")
            val port = known.optInt("port", 2324)
            if (e.peers.values.any { host == it.host && port == it.adminPort }) return
            e.add((if (known.optBoolean("tls")) "https://" else "http://") + host + ":" + port)
        }
    }
}
