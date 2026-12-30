package me.meiser79.intercomsatellite

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The baby monitor's screen, laid out as the call screen: the room's state, the threshold on the
 * meter, talking back while held, playing the room always, and stopping.
 */
class MonitorActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var icon: ImageView
    private lateinit var name: TextView
    private lateinit var status: TextView
    private lateinit var time: TextView
    private lateinit var meter: LevelMeter
    private lateinit var alarm: TextView
    private lateinit var silence: MaterialButton
    private lateinit var hint: TextView
    private lateinit var talk: MaterialButton
    private lateinit var always: MaterialButton
    private lateinit var stop: MaterialButton

    /**
     * Talking starts and stops here, in the order pressed: opening the microphone and the call's
     * audio takes a moment, and the button must show it is held at once.
     */
    private val talking: ExecutorService = Executors.newSingleThreadExecutor()

    /** Whether the talk button is held now. */
    private var held = false

    /** Redraws while the screen shows; the meter moves with the room. */
    private val ticker: Runnable =
        object : Runnable {
            override fun run() {
                render()
                handler.postDelayed(this, TICK_MS)
            }
        }

    private fun monitor(): BabyMonitor? = IntercomService.instance?.engine?.monitor

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)
        Ui.setupSubScreen(this, R.string.monitor_action)
        Ui.applyBottomInsets(findViewById(R.id.scroll))
        // Over the lock screen, so the alarm's notification opens it there.
        setShowWhenLocked(true)
        volumeControlStream = AudioManager.STREAM_MUSIC
        icon = findViewById(R.id.monitor_icon)
        name = findViewById(R.id.monitor_name)
        status = findViewById(R.id.monitor_status)
        time = findViewById(R.id.monitor_time)
        meter = findViewById(R.id.monitor_meter)
        alarm = findViewById(R.id.monitor_alarm)
        silence = findViewById(R.id.monitor_silence)
        hint = findViewById(R.id.monitor_hint)
        talk = findViewById(R.id.monitor_talk)
        always = findViewById(R.id.monitor_always)
        stop = findViewById(R.id.monitor_stop)
        meter.setLevelSource { monitor()?.levelShare() ?: 0.0 }
        meter.setThreshold({ monitor()?.thresholdShare() ?: 0.0 }) { monitor()?.setThresholdShare(it) }
        always.addOnCheckedChangeListener { b, on -> if (b.isPressed) monitor()?.playAlways(on) }
        // The kiosk tells when it switched; until then the button shows what was asked.
        silence.setOnClickListener { monitor()?.silence() }
        stop.setOnClickListener {
            talking.execute { monitor()?.stop() }
            finish()
        }
        setUpTalkButton()
    }

    /** Hold to talk, as on the call screen; the button shows it is held before the microphone is open. */
    @SuppressLint("ClickableViewAccessibility") // a tap still clicks it
    private fun setUpTalkButton() {
        talk.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // The scrolling screen would take the touch over and cancel it.
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        Ui.toast(this, R.string.toast_mic_permission_denied)
                        return@setOnTouchListener true
                    }
                    held = true
                    v.isPressed = true
                    IntercomService.instance?.microphone()
                    talking.execute { monitor()?.talk(true) }
                    render()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                    if (held) {
                        held = false
                        talking.execute { monitor()?.talk(false) }
                    }
                    v.isPressed = false
                    if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    render()
                }
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        talking.execute { monitor()?.levels(true) }
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        held = false
        talk.isPressed = false
        talking.execute {
            monitor()?.let {
                it.talk(false)
                it.levels(false)
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        // What is queued still runs, so talking stops.
        talking.shutdown()
        super.onDestroy()
    }

    private fun render() {
        val e = IntercomService.instance?.engine
        val m = e?.monitor
        val p = m?.peer
        if (e == null || p == null) {
            finish()
            return
        }
        name.text = e.config.display(p)
        icon.setImageResource(RoomIcons.drawable(e.config.icon(p.id)))
        status.text = monitorStatus(this, m)
        time.text = DateUtils.formatElapsedTime((System.currentTimeMillis() - m.started) / 1000)
        alarm.text = m.alarm
        alarm.visibility = if (m.alarm.isEmpty()) View.GONE else View.VISIBLE
        silence.visibility = alarm.visibility
        val canTalk = m.linked && !e.active()
        // Not while the talk button is held: a hint of another length would move the button
        // under the finger. The button says that you speak.
        if (!held)
            hint.text =
                getString(
                    when {
                        !m.linked -> R.string.monitor_hint_waiting
                        e.active() -> R.string.monitor_hint_call
                        m.always -> R.string.monitor_hint_always
                        m.gateOpen -> R.string.monitor_hint_sound
                        else -> R.string.monitor_hint_quiet
                    }
                )
        talk.isEnabled = canTalk || held
        talk.setText(if (held) R.string.talk_speaking else R.string.talk_hold)
        if (always.isChecked != m.always) always.isChecked = m.always
        meter.invalidate()
    }

    private companion object {
        const val TICK_MS = 200L
    }
}

/** The monitor's state in a few words, as the screen, the notification and the widget show it. */
internal fun monitorStatus(context: Context, m: BabyMonitor): String =
    when {
        !m.linked -> context.getString(R.string.monitor_status_waiting)
        m.paused == "muted" -> context.getString(R.string.monitor_status_muted)
        m.paused.isNotEmpty() -> context.getString(R.string.monitor_status_paused)
        m.gateOpen -> context.getString(R.string.monitor_status_sound)
        else -> context.getString(R.string.monitor_status_quiet, DateFormat.getTimeFormat(context).format(Date(m.gateSince)))
    }
