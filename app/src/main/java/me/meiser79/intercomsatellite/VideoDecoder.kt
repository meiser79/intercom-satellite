package me.meiser79.intercomsatellite

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * The other kiosk's picture: one H.264 decoder onto the surface the call screen hands over. Without
 * a surface frames are dropped and the next one asks for a key frame.
 */
internal class VideoDecoder(private val events: Events) {
    interface Events {
        /** The decoder needs a key frame from the other side. */
        fun requestKey()

        /** A picture of this size reached the screen. */
        fun shown(width: Int, height: Int)

        fun failed(message: String)
    }

    private val thread = HandlerThread("intercom-video-decode").apply { start() }
    private val handler = Handler(thread.looper)
    private val lock = Any()
    private val free = ArrayDeque<Int>()
    private val pending = ArrayDeque<ByteArray>()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var generation = 0
    private var width = 0
    private var height = 0
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var waitingKey = true
    private var firstShown = false
    private var closed = false
    private var lastKeyAsk = 0L

    /** The screen's surface, or null when the call screen is not visible. */
    fun surface(next: Surface?) {
        synchronized(lock) {
            if (next === surface) return
            stopCodec()
            surface = next
            waitingKey = true
        }
        if (next != null) askKey(true)
    }

    /** One frame from the socket, header included. */
    fun push(frame: ByteArray) {
        if (frame.size <= VideoWire.HEADER) return
        val key = VideoWire.isKey(frame)
        val frameWidth = VideoWire.width(frame)
        val frameHeight = VideoWire.height(frame)
        val timeUs = VideoWire.timeMs(frame) * 1000
        val bytes = VideoWire.payload(frame)
        var ask = false
        synchronized(lock) {
            if (closed || surface == null) return
            if (key) {
                val units = VideoWire.nals(bytes)
                val nextSps = VideoWire.find(units, VideoWire.NAL_SPS) ?: return
                val nextPps = VideoWire.find(units, VideoWire.NAL_PPS) ?: return
                val changed =
                    codec == null ||
                        frameWidth != width ||
                        frameHeight != height ||
                        !nextSps.contentEquals(sps) ||
                        !nextPps.contentEquals(pps)
                if (changed && !start(frameWidth, frameHeight, nextSps, nextPps)) return
                waitingKey = false
            }
            if (waitingKey || codec == null) ask = true
            else {
                val index = free.pollFirst()
                if (index != null) queue(index, bytes, timeUs)
                else {
                    pending.addLast(bytes)
                    if (pending.size > MAX_PENDING) {
                        pending.clear()
                        waitingKey = true
                        ask = true
                    }
                }
            }
        }
        if (ask) askKey(false)
    }

    private fun start(w: Int, h: Int, nextSps: ByteArray, nextPps: ByteArray): Boolean {
        if (preferSoftware) return tryStart(w, h, nextSps, nextPps, true)
        if (tryStart(w, h, nextSps, nextPps, false)) return true
        if (!tryStart(w, h, nextSps, nextPps, true)) {
            events.failed("No decoder for ${w}x$h")
            return false
        }
        preferSoftware = true
        return true
    }

    private fun tryStart(
        w: Int,
        h: Int,
        nextSps: ByteArray,
        nextPps: ByteArray,
        software: Boolean,
    ): Boolean {
        stopCodec()
        val mine = ++generation
        var decoder: MediaCodec? = null
        try {
            val name = if (software) softwareDecoder() else null
            if (software && name == null) return false
            val created =
                if (name != null) MediaCodec.createByCodecName(name)
                else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder = created
            // Asking a decoder without the feature fails configure outright on some chips.
            val lowLatency =
                created.codecInfo
                    .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(annexB(nextSps)))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(annexB(nextPps)))
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            created.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                        synchronized(lock) {
                            if (mine != generation) return
                            val next = pending.pollFirst()
                            if (next != null) queue(index, next, 0) else free.addLast(index)
                        }
                    }

                    override fun onOutputBufferAvailable(
                        c: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        val report: Boolean
                        synchronized(lock) {
                            if (mine != generation) return
                            try {
                                c.releaseOutputBuffer(index, true)
                            } catch (e: IllegalStateException) {
                                return
                            }
                            report = !firstShown
                            firstShown = true
                        }
                        if (report) events.shown(width, height)
                    }

                    override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {}

                    override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                        synchronized(lock) {
                            if (mine != generation) return
                            stopCodec()
                            waitingKey = true
                        }
                        askKey(false)
                    }
                },
                handler,
            )
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            sps = nextSps
            pps = nextPps
            width = w
            height = h
            firstShown = false
            return true
        } catch (e: Exception) {
            try {
                decoder?.release()
            } catch (ignored: RuntimeException) {
            }
            stopCodec()
            return false
        }
    }

    private fun queue(index: Int, bytes: ByteArray, timeUs: Long) {
        val decoder = codec ?: return
        try {
            val input = decoder.getInputBuffer(index) ?: return
            input.clear()
            if (bytes.size > input.capacity()) {
                free.addLast(index)
                waitingKey = true
                return
            }
            input.put(bytes)
            decoder.queueInputBuffer(index, 0, bytes.size, timeUs, 0)
        } catch (ignored: IllegalStateException) {
        }
    }

    private fun stopCodec() {
        generation++
        free.clear()
        pending.clear()
        val decoder = codec ?: return
        codec = null
        try {
            decoder.stop()
        } catch (ignored: Exception) {
        }
        try {
            decoder.release()
        } catch (ignored: Exception) {
        }
    }

    /** Asks the other side for a key frame, at most once a second unless forced. */
    private fun askKey(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!force && now - lastKeyAsk < 1000) return
            lastKeyAsk = now
        }
        events.requestKey()
    }

    /** Releases the codec off the caller's thread: a codec release is a binder call. */
    fun close() {
        handler.post {
            synchronized(lock) {
                closed = true
                stopCodec()
            }
            thread.quitSafely()
        }
    }

    private companion object {
        const val MAX_PENDING = 12

        /** Hardware first; the software decoder is the last resort and remembered once it worked. */
        @Volatile var preferSoftware = false

        fun softwareDecoder(): String? =
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .codecInfos
                .firstOrNull { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any {
                            it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                        } &&
                        (info.name.startsWith("c2.android.") || info.name.startsWith("OMX.google."))
                }
                ?.name

        fun annexB(unit: ByteArray): ByteArray =
            ByteArray(unit.size + 4).also {
                it[3] = 1
                unit.copyInto(it, 4)
            }
    }
}
