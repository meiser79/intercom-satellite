package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.os.Process

/**
 * The baby monitor's audio: the room plays as speech on the media stream, without the
 * communication mode, so other audio keeps playing and Bluetooth headphones work. Talking back
 * records the microphone only while the button is held. Without a
 * [context], as in the engine's tests, nothing plays.
 */
internal class MonitorAudio(private val context: Context?) : BabyMonitor.Audio {
    private var track: AudioTrack? = null
    private var mic: Microphone? = null

    @Synchronized
    override fun play(pcm: ByteArray) {
        if (context == null || mic != null || pcm.isEmpty() || pcm.size > 8192 || pcm.size and 1 != 0) return
        val t = track ?: open().also { track = it }
        // Never block the socket's thread for long: what does not fit is dropped.
        t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    @Synchronized
    override fun stopPlaying() {
        track?.let {
            try {
                it.stop()
            } catch (ignored: IllegalStateException) {
            }
            it.release()
        }
        track = null
    }

    /**
     * Talking back records the plain microphone, without a call's communication mode: switching to
     * it takes the phone about a second, which swallowed the start of what was said. The kiosk
     * sends no room meanwhile, so there is no echo to cancel.
     */
    @Synchronized
    override fun talk(on: Boolean, sink: (ByteArray) -> Unit) {
        if (on && mic == null && context != null) {
            stopPlaying()
            mic = Microphone(sink).takeIf { it.start() }
        } else if (!on) {
            mic?.stop()
            mic = null
        }
    }

    private class Microphone(private val sink: (ByteArray) -> Unit) {
        @Volatile private var running = true
        private var record: AudioRecord? = null
        private var gain: AutomaticGainControl? = null
        private var reader: Thread? = null

        @SuppressLint("MissingPermission") // The monitor screen asks before it talks.
        fun start(): Boolean =
            try {
                val min = AudioRecord.getMinBufferSize(Wire.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord(MediaRecorder.AudioSource.MIC, Wire.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, Wire.FRAME_BYTES * 4))
                record = r
                check(r.state == AudioRecord.STATE_INITIALIZED)
                try {
                    if (AutomaticGainControl.isAvailable())
                        gain = AutomaticGainControl.create(r.audioSessionId)?.apply { enabled = true }
                } catch (optional: RuntimeException) {
                }
                r.startRecording()
                reader = Thread({ read(r) }, "monitor-talk").apply { start() }
                true
            } catch (e: Exception) {
                stop()
                false
            }

        private fun read(r: AudioRecord) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val frame = ByteArray(Wire.FRAME_BYTES)
            var filled = 0
            while (running) {
                val n = r.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
                if (n < 0) break
                filled += n
                if (filled == frame.size) {
                    if (running) sink(frame.copyOf())
                    filled = 0
                }
            }
        }

        fun stop() {
            running = false
            try {
                record?.stop()
            } catch (ignored: IllegalStateException) {
            }
            // Stopping ends the blocked read; the reader lets go of the microphone before it goes.
            try {
                reader?.join(500)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            record?.release()
            gain?.release()
        }
    }

    private fun open(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(Wire.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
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
            // A second: the relay's and the Wi-Fi's jitter, without a long delay.
            .setBufferSizeInBytes(maxOf(min, Wire.RATE * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    }
}
