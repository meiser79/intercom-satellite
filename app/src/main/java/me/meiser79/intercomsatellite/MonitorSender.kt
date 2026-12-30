package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Process
import javax.net.ssl.SSLServerSocketFactory

/**
 * This phone left in a room as the baby monitor (docs/BabyMonitor.md, step 5): its microphone is
 * served as a kiosk's plugin serves its own, on [MonitorServer.PORT], and announced over mDNS as
 * `_intercom-bm._tcp` with the phone's name, so other phones and kiosks listen to it at home. A
 * listener's voice plays on the loudspeaker. The microphone is open only while anyone listens:
 * Android lets an app open it in the background as long as its foreground service keeps the type
 * `microphone`, which the service does while the phone sends. Without a [context], as in the
 * tests, there is no microphone, playback or announcement.
 */
internal class MonitorSender(
    private val context: Context?,
    private val config: Config,
    private val wire: Wire,
    private val changed: () -> Unit,
    private val port: Int = MonitorServer.PORT,
    /** The phone started or stopped sending, with TLS or without: the relay tells the gateway. */
    private val sending: (Boolean, Boolean) -> Unit = { _, _ -> },
    /** The app's own certificate from Android Keystore while the app is set to TLS, else null. */
    private val tls: () -> SSLServerSocketFactory? = { if (config.tls()) Tls(config).server() else null },
) : MonitorServer.Room {
    @Volatile var running = false
        private set

    @Volatile var listeners = 0
        private set

    /** Whether the room makes a sound now, by any listener's gate. */
    @Volatile var sound = false
        private set

    /** Why it could not start, or an empty string. */
    @Volatile var problem = ""
        private set

    private var server: MonitorServer? = null
    @Volatile private var record: AudioRecord? = null
    /** Opens and closes the microphone in order, off the listeners' threads. */
    private val microphone =
        java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "monitor-microphone-switch").apply { isDaemon = true } }
    private var capture: Thread? = null
    private var speaker: AudioTrack? = null
    private var announced: NsdManager.RegistrationListener? = null

    fun port(): Int = port

    /** Whether listeners connect with TLS. */
    fun secure(): Boolean = server?.secure == true

    /** Starts sending; false with a [problem] when the port or the microphone could not open. */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        problem = ""
        val s: MonitorServer
        try {
            s = MonitorServer(port, this, tls())
            s.open()
        } catch (e: Exception) {
            problem = "Port $port: ${e.message}"
            return false
        }
        server = s
        // Once on screen, where Android surely allows it: a phone that cannot is told at once.
        if (context != null) {
            if (!openMicrophone(s)) {
                s.stop()
                server = null
                problem = "microphone"
                return false
            }
            closeMicrophone()
        }
        running = true
        announce()
        sending(true, s.secure)
        changed()
        return true
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        unannounce()
        sending(false, false)
        server?.stop()
        server = null
        microphone.execute { closeMicrophone() }
        speaker?.release()
        speaker = null
        listeners = 0
        sound = false
        changed()
    }

    /** One frame of the room, as the microphone gives it; for the tests without one. */
    fun feed(pcm: ByteArray) {
        server?.feed(pcm)
    }

    @SuppressLint("MissingPermission") // The switch asks for the microphone before it starts.
    private fun openMicrophone(s: MonitorServer): Boolean =
        try {
            val min = AudioRecord.getMinBufferSize(Wire.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r =
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    Wire.RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, Wire.FRAME_BYTES * 4),
                )
            check(r.state == AudioRecord.STATE_INITIALIZED)
            r.startRecording()
            record = r
            capture =
                Thread(
                        {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                            val frame = ByteArray(Wire.FRAME_BYTES)
                            var filled = 0
                            while (record === r) {
                                val n = r.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
                                if (n < 0) {
                                    // Not when closed on purpose, after the last listener left: the
                                    // microphone went, e.g. with the audio server, and is opened
                                    // again while anyone listens.
                                    if (record === r) {
                                        s.paused("paused")
                                        microphone.execute {
                                            if (record === r) {
                                                closeMicrophone()
                                                reopenLater()
                                            }
                                        }
                                    }
                                    break
                                }
                                filled += n
                                if (filled == frame.size) {
                                    s.feed(frame.copyOf())
                                    filled = 0
                                }
                            }
                        },
                        "monitor-microphone",
                    )
                    .apply { start() }
            true
        } catch (e: Exception) {
            closeMicrophone()
            false
        }

    /** The microphone follows the listeners, open from the first to the last. */
    private fun microphoneFor(count: Int) {
        if (context == null) return
        microphone.execute {
            val s = synchronized(this) { server.takeIf { running } }
            if (s != null && count > 0 && record == null) {
                // Without it the listeners hear nothing; they are told, as for a muted kiosk, and it
                // is tried again after a moment.
                val open = openMicrophone(s)
                s.paused(if (open) null else "paused")
                if (!open) reopenLater()
            } else if (count == 0 || s == null) {
                closeMicrophone()
            }
        }
    }

    /** Tries the microphone again after a moment, on its own thread, while anyone listens. */
    private fun reopenLater() {
        microphone.execute {
            try {
                Thread.sleep(REOPEN_MS)
            } catch (interrupted: InterruptedException) {
                return@execute
            }
            if (listeners > 0) microphoneFor(listeners)
        }
    }

    private fun closeMicrophone() {
        val r = record ?: return
        record = null
        try {
            r.stop()
        } catch (ignored: IllegalStateException) {
        }
        // Stopping ends the blocked read; the thread lets go of the microphone before it goes.
        try {
            capture?.join(500)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        capture = null
        r.release()
    }

    private fun announce() {
        val nsd = context?.getSystemService(NsdManager::class.java) ?: return
        val name = config.name()
        val info =
            NsdServiceInfo().apply {
                serviceType = SERVICE
                serviceName = name.ifEmpty { "Intercom Satellite" }
                port = this@MonitorSender.port
                setAttribute("version", MonitorServer.VERSION)
                // Listeners connect with TLS or without, as this phone is set.
                setAttribute("tls", if (server?.secure == true) "1" else "0")
                // The service name may be cut or made unique; kiosks list the room by this.
                if (name.isNotEmpty()) setAttribute("name", name)
            }
        val l =
            object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(i: NsdServiceInfo?, e: Int) {}

                override fun onUnregistrationFailed(i: NsdServiceInfo?, e: Int) {}

                override fun onServiceRegistered(i: NsdServiceInfo?) {}

                override fun onServiceUnregistered(i: NsdServiceInfo?) {}
            }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            announced = l
        } catch (e: RuntimeException) {
            // Phones still find it by its intercom announcement; kiosks do not.
        }
    }

    private fun unannounce() {
        val l = announced ?: return
        announced = null
        try {
            context?.getSystemService(NsdManager::class.java)?.unregisterService(l)
        } catch (ignored: RuntimeException) {
        }
    }

    // ---------------------------------------------------------------- MonitorServer.Room

    override fun fingerprint(): String = Wire.fingerprint(config.key())

    override fun verify(token: String?): String? =
        wire.verify(token, Wire.MONITOR)?.optString("from")?.takeIf { it.isNotEmpty() }

    override fun listeners(count: Int) {
        listeners = count
        microphoneFor(count)
        changed()
    }

    @Synchronized
    override fun talking(on: Boolean) {
        if (context == null) return
        if (on && speaker == null) {
            val min = AudioTrack.getMinBufferSize(Wire.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            speaker =
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(Wire.RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(min, Wire.FRAME_BYTES * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
        }
        // Stopping lets what arrived play out; the player stays for the next time.
        if (on) speaker?.play() else speaker?.stop()
    }

    override fun talk(pcm: ByteArray) {
        val s = synchronized(this) { speaker } ?: return
        s.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    override fun sound(on: Boolean) {
        sound = on
        changed()
    }

    companion object {
        /** How long the microphone rests before it is tried again after it failed. */
        const val REOPEN_MS = 2_000L

        const val SERVICE = "_intercom-bm._tcp."
    }
}
