package me.meiser79.intercomsatellite

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class AudioPipe(private val context: Context, private val sink: Sink) {
    interface Sink {
        fun frame(bytes: ByteArray)

        fun failed(message: String)

        /** The call moved to another output, such as from the earpiece to a headset. */
        fun routed() {}
    }

    /** Takes the call's audio where it should go, while Android's Telecom holds the call. */
    interface Router {
        /** One of EARPIECE, SPEAKER and HEADSET. */
        fun route(where: Int)
    }

    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val queue = ArrayBlockingQueue<ByteArray>(6)

    /** For the call's quality in the diagnostics: frames from the far side, those dropped as the
     * queue was full, and frames sent. */
    @Volatile private var received = 0
    @Volatile private var dropped = 0
    @Volatile private var sent = 0
    @Volatile private var running = false
    @Volatile private var sending = false
    @Volatile var level = 0.0
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var capture: Thread? = null
    private var playback: Thread? = null
    private var focus: AudioFocusRequest? = null
    private var managed = false
    @Volatile private var speakerOn = false
    @Volatile private var earpiece = false
    private var legacyRoute: String? = null
    private val devices =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
                route()
            }

            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                route()
            }
        }
    private var watchingDevices = false
    @Volatile private var router: Router? = null

    @Volatile var microphoneAvailable = false
    @Volatile var microphoneProblem = ""
    @Volatile var startupStep = ""
    private var diagnostics = CallDiagnostics()

    /**
     * Telecom holds the call, or no longer: audio started after leaves focus, mode and route to it,
     * as Telecom asks, and only says where the call should play.
     */
    fun router(r: Router?) {
        router = r
    }

    /** Where Telecom plays the call now: whether that is the earpiece. */
    fun routedTo(ear: Boolean) {
        if (!managed || ear == earpiece) return
        earpiece = ear
        sink.routed()
    }

    fun diagnostics(d: CallDiagnostics) {
        diagnostics = d
    }

    @Synchronized
    fun start(microphone: Boolean) {
        if (running) return
        received = 0
        dropped = 0
        sent = 0
        microphoneAvailable = false
        microphoneProblem = ""
        startupStep = "audio focus"
        managed = router != null
        val attr =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        if (!managed) {
            val request =
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attr)
                    .setOnAudioFocusChangeListener(
                        { change ->
                            if (running &&
                                (change == AudioManager.AUDIOFOCUS_LOSS ||
                                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                            ) sink.failed(context.getString(R.string.err_interrupted_call))
                        },
                        Handler(Looper.getMainLooper()),
                    )
                    .build()
            focus = request
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                throw Exception("Audio is busy")
            startupStep = "audio mode"
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        try {
            // A call keeps the output chosen while it dialed; listening takes the loudspeaker.
            speaker(if (microphone) speakerOn else !headsetConnected())
        } catch (ex: RuntimeException) {
            diagnostics.error("Speaker selection (optional)", ex)
        }
        manager.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        watchingDevices = true
        startupStep = "playback"
        val format =
            AudioFormat.Builder()
                .setSampleRate(Wire.RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        val out =
            AudioTrack.Builder()
                .setAudioAttributes(attr)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(
                    max(
                        7680,
                        AudioTrack.getMinBufferSize(
                            Wire.RATE,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                        ),
                    )
                )
                .build()
        track = out
        if (out.state != AudioTrack.STATE_INITIALIZED) throw Exception("Speaker unavailable")
        if (microphone) {
            startupStep = "microphone"
            openMicrophone()
        }
        startupStep = "Wiedergabe starten"
        out.play()
        running = true
        playback =
            Thread(
                    {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                        try {
                            while (running) {
                                val b = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                                out.write(b, 0, b.size, AudioTrack.WRITE_BLOCKING)
                                if (!sending) level = meter(b)
                            }
                        } catch (e: Exception) {
                            if (running)
                                sink.failed(context.getString(R.string.err_playback_interrupted))
                        }
                    },
                    "intercom-playback",
                )
                .apply { start() }
        val mic = record
        if (mic != null) {
            capture =
                Thread(
                        {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                            val frame = ByteArray(Wire.FRAME_BYTES)
                            var filled = 0
                            try {
                                while (running) {
                                    val n =
                                        mic.read(
                                            frame,
                                            filled,
                                            frame.size - filled,
                                            AudioRecord.READ_BLOCKING,
                                        )
                                    check(n >= 0)
                                    filled += n
                                    if (filled == frame.size) {
                                        if (sending) {
                                            level = meter(frame)
                                            sink.frame(frame.copyOf())
                                            sent++
                                        }
                                        filled = 0
                                    }
                                }
                            } catch (e: Exception) {
                                if (running) {
                                    diagnostics.error("Reading microphone", e)
                                    sink.failed(context.getString(R.string.err_mic_interrupted))
                                }
                            }
                        },
                        "intercom-microphone",
                    )
                    .apply { start() }
        }
        startupStep = "ready"
        diagnostics.event(
            if (microphoneAvailable) "Audio ready, microphone can be enabled"
            else "Audio ready, listen only"
        )
    }

    private fun openMicrophone() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            microphoneProblem = context.getString(R.string.mic_problem_permission)
            diagnostics.event(microphoneProblem)
            return
        }
        val sources =
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
        for (source in sources) {
            try {
                val minimum =
                    AudioRecord.getMinBufferSize(
                        Wire.RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    )
                check(minimum > 0) { "unsupported capture format" }
                val mic =
                    AudioRecord(
                        source,
                        Wire.RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        max(10240, minimum),
                    )
                record = mic
                check(mic.state == AudioRecord.STATE_INITIALIZED) { "capture not initialized" }
                // Some devices advertise an effect they cannot instantiate. It must not end a call.
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echo = AcousticEchoCanceler.create(mic.audioSessionId)
                        echo?.enabled = true
                    }
                } catch (effectError: RuntimeException) {
                    diagnostics.error("Echo cancellation (optional)", effectError)
                    releaseEcho()
                }
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "capture did not start"
                }
                microphoneAvailable = true
                diagnostics.event("Microphone source $source started")
                return
            } catch (ex: RuntimeException) {
                diagnostics.error("Microphone source $source", ex)
                releaseEcho()
                try {
                    record?.release()
                } catch (ignored: RuntimeException) {
                }
                record = null
            }
        }
        microphoneProblem = context.getString(R.string.mic_problem_source)
    }

    private fun releaseEcho() {
        try {
            echo?.release()
        } catch (ignored: RuntimeException) {
        }
        echo = null
    }

    fun sending(on: Boolean) {
        sending = on && microphoneAvailable
    }

    fun receive(b: ByteArray) {
        if (!running || b.isEmpty() || b.size > 8192 || b.size and 1 != 0) return
        received++
        if (!queue.offer(b)) {
            queue.poll()
            queue.offer(b)
            dropped++
        }
    }

    fun speaker(on: Boolean) {
        speakerOn = on
        route()
    }

    /** Whether the call plays from the earpiece, so the phone is held to the ear. */
    fun earpiece(): Boolean = running && earpiece

    fun headsetConnected(): Boolean = headset() != null

    private fun headset(): AudioDeviceInfo? {
        val available =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) manager.availableCommunicationDevices
            else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        for (type in HEADSETS) available.firstOrNull { it.type == type }?.let { return it }
        return null
    }

    /** Speaker when requested, otherwise a connected headset, otherwise the earpiece. */
    private fun route() {
        // Before the audio starts only Telecom, when it holds the call, can move it.
        if (managed || !running && router != null) {
            router?.route(
                when {
                    speakerOn -> SPEAKER
                    headset() != null -> HEADSET
                    else -> EARPIECE
                }
            )
            return
        }
        if (!running) return
        try {
            val ear = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) routeTo() else routeBefore12()
            if (ear != earpiece) {
                earpiece = ear
                sink.routed()
            }
        } catch (ex: RuntimeException) {
            diagnostics.error("Audio routing (optional)", ex)
        }
    }

    /** Moves the call to its device, and tells whether that is the earpiece. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun routeTo(): Boolean {
        var target = if (speakerOn) null else headset()
        if (target == null) {
            val type =
                if (speakerOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            target = manager.availableCommunicationDevices.firstOrNull { it.type == type }
        }
        val current = manager.communicationDevice
        if (target != null && (current == null || current.id != target.id)) {
            manager.setCommunicationDevice(target)
            diagnostics.event("Audio route: " + target.type)
        }
        return target != null && target.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    }

    /** Android 10 and 11 route with the speakerphone and Bluetooth SCO switches instead. */
    @Suppress("DEPRECATION")
    private fun routeBefore12(): Boolean {
        val target = if (speakerOn) null else headset()
        val sco = target?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        if (sco != manager.isBluetoothScoOn) {
            if (sco) manager.startBluetoothSco() else manager.stopBluetoothSco()
            manager.isBluetoothScoOn = sco
        }
        if (speakerOn != manager.isSpeakerphoneOn) manager.isSpeakerphoneOn = speakerOn
        val route = if (speakerOn) "speaker" else target?.type?.toString() ?: "earpiece"
        if (route != legacyRoute) {
            legacyRoute = route
            diagnostics.event("Audio route: $route")
        }
        return !speakerOn && target == null
    }

    @Suppress("DEPRECATION")
    private fun clearRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.clearCommunicationDevice()
            return
        }
        if (manager.isBluetoothScoOn) {
            manager.stopBluetoothSco()
            manager.isBluetoothScoOn = false
        }
        manager.isSpeakerphoneOn = false
        legacyRoute = null
    }

    @Synchronized
    fun stop() {
        running = false
        earpiece = false
        sending = false
        microphoneAvailable = false
        level = 0.0
        try {
            record?.stop()
        } catch (ignored: Exception) {
        }
        try {
            track?.let {
                it.pause()
                it.flush()
            }
        } catch (ignored: Exception) {
        }
        join(capture)
        join(playback)
        val gaps = try { track?.underrunCount ?: 0 } catch (e: Exception) { 0 }
        if (received > 0 || sent > 0)
            diagnostics.event("Audio: received $received frames, dropped $dropped, playback gaps $gaps, sent $sent")
        record?.release()
        record = null
        track?.release()
        track = null
        echo?.release()
        echo = null
        queue.clear()
        if (watchingDevices) {
            manager.unregisterAudioDeviceCallback(devices)
            watchingDevices = false
        }
        if (!managed) {
            clearRoute()
            manager.mode = AudioManager.MODE_NORMAL
            focus?.let { manager.abandonAudioFocusRequest(it) }
        }
        focus = null
        managed = false
        speakerOn = false
    }

    private fun join(t: Thread?) {
        if (t != null && t !== Thread.currentThread())
            try {
                t.join(600)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
    }

    companion object {
        const val EARPIECE = 0
        const val SPEAKER = 1
        const val HEADSET = 2

        /** Preferred headset routes, most specific first; Android 10 and 11 know no BLE headsets. */
        @SuppressLint("InlinedApi")
        private val HEADSETS =
            intArrayOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            )

        fun meter(b: ByteArray): Double {
            var sum = 0.0
            var i = 0
            while (i + 1 < b.size) {
                val v = ((b[i].toInt() and 255) or (b[i + 1].toInt() shl 8)).toShort().toInt()
                sum += v.toDouble() * v
                i += 2
            }
            return min(1.0, sqrt(sum / max(1, b.size / 2)) / 8000)
        }
    }
}
