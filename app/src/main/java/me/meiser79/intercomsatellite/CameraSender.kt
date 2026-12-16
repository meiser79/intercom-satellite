package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * This device's camera for a call. The camera draws into a GL texture; each frame is drawn upright
 * (and unmirrored) into an H.264 encoder and, mirrored like a mirror, into the self view. So the
 * picture follows the phone's rotation without a second camera stream.
 */
internal class CameraSender(
    private val context: Context?,
    quality: String,
    private val cameraId: String?,
    private var rotation: Int,
    private val events: Events,
    bitrate: Int = 0,
) {
    interface Events {
        /** One encoded frame, ready for the socket. */
        fun frame(frame: ByteArray)

        /** The picture this side sends, at this size. */
        fun self(width: Int, height: Int)

        fun failed(message: String)
    }

    private val quality = quality(quality)

    /** The encoder's bitrate, the quality's or lower as the link asks (VideoRate). */
    @Volatile private var bitrate = rateFor(bitrate)
    private val thread = HandlerThread("intercom-video-camera").apply { start() }
    private val encoderThread = HandlerThread("intercom-video-encode").apply { start() }
    private val gl = Handler(thread.looper)
    private val encode = Handler(encoderThread.looper)

    // GL thread only.
    private var display = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private var uMvp = 0
    private var uTex = 0
    private var aPos = 0
    private var aTex = 0
    private val quad = floats(QUAD)
    private val quadTex = floats(QUAD_TEX)
    private val texMatrix = FloatArray(16)
    private val mvp = FloatArray(16)
    private var cameraTexture: SurfaceTexture? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var front = false
    private var sensorOrientation = 0
    private var cameraWidth = 0
    private var cameraHeight = 0
    private val previewSize = IntArray(2)
    @Volatile private var encoder: MediaCodec? = null
    private var encoderInput: Surface? = null
    @Volatile private var width = 0
    @Volatile private var height = 0
    private var lastEncodedNs = 0L
    private var preview: Any? = null
    private var stopped = false

    // Encoder thread only.
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    init {
        gl.post { open() }
    }

    /** The display rotation in degrees; the picture restarts at the new shape when it turns. */
    fun rotation(degrees: Int) {
        gl.post {
            if (stopped || degrees == rotation) return@post
            val reshape = (degrees - rotation) % 180 != 0
            rotation = degrees
            if (reshape && encoder != null) {
                stopEncoder()
                startEncoder()
            }
        }
    }

    /**
     * The self view, a SurfaceTexture or a Surface, or null when it is not on screen. Returns once
     * the camera no longer draws into the previous one, so its owner can release it right after.
     */
    fun preview(next: Any?) {
        val done = CountDownLatch(1)
        gl.post {
            try {
                if (stopped || next === preview) return@post
                releasePreview()
                preview = next
                attachPreview()
            } finally {
                done.countDown()
            }
        }
        try {
            done.await(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun attachPreview() {
        val target = preview ?: return
        if (display === EGL14.EGL_NO_DISPLAY) return
        previewSurface =
            try {
                EGL14.eglCreateWindowSurface(display, eglConfig, target, intArrayOf(EGL14.EGL_NONE), 0)
            } catch (e: RuntimeException) {
                EGL14.EGL_NO_SURFACE
            }
    }

    fun keyFrame() {
        encode.post {
            val c = encoder ?: return@post
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            try {
                c.setParameters(b)
            } catch (ignored: IllegalStateException) {
            }
        }
    }

    /** Sends at [next] bit/s from now on, at most the quality's; 0 for the quality's own. */
    fun bitrate(next: Int) {
        bitrate = rateFor(next)
        encode.post {
            val c = encoder ?: return@post
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate)
            try {
                c.setParameters(b)
            } catch (ignored: IllegalStateException) {
            }
        }
    }

    private fun rateFor(next: Int): Int = if (next <= 0) quality[3] else minOf(next, quality[3])

    /** Stops the camera and waits briefly, so the next call can open it again. */
    fun stop() {
        val done = CountDownLatch(1)
        gl.post {
            stopped = true
            try {
                session?.close()
            } catch (ignored: RuntimeException) {
            }
            session = null
            camera?.close()
            camera = null
            stopEncoder()
            releasePreview()
            cameraTexture?.release()
            cameraTexture = null
            releaseEgl()
            done.countDown()
            thread.quitSafely()
            encoderThread.quitSafely()
        }
        try {
            done.await(2, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ---------------------------------------------------------------- camera

    @SuppressLint("MissingPermission")
    private fun open() {
        try {
            val manager = context!!.getSystemService(CameraManager::class.java)
            val id = pickCamera(manager, cameraId) ?: throw IllegalStateException("no camera")
            val info = manager.getCameraCharacteristics(id)
            front =
                info.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val size =
                pickSize(map.getOutputSizes(SurfaceTexture::class.java), quality[0], quality[1])
            cameraWidth = size.width
            cameraHeight = size.height
            val fps =
                pickFps(info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), quality[2])

            setUpEgl()
            val frames = SurfaceTexture(texture)
            cameraTexture = frames
            frames.setDefaultBufferSize(cameraWidth, cameraHeight)
            frames.setOnFrameAvailableListener({ draw() }, gl)
            startEncoder()
            attachPreview()

            manager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (stopped) {
                            device.close()
                            return
                        }
                        camera = device
                        startSession(device, fps)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (camera === device) camera = null
                        if (!stopped) events.failed("Camera disconnected")
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (camera === device) camera = null
                        if (!stopped) events.failed("Camera error $error")
                    }
                },
                gl,
            )
        } catch (e: Exception) {
            events.failed("Camera: " + e.message)
        }
    }

    private fun startSession(device: CameraDevice, fps: Range<Int>?) {
        try {
            val target = Surface(cameraTexture)
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            request.addTarget(target)
            if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(target)),
                    { command -> gl.post(command) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (stopped) {
                                s.close()
                                return
                            }
                            session = s
                            try {
                                s.setRepeatingRequest(request.build(), null, gl)
                            } catch (e: Exception) {
                                events.failed("Camera: " + e.message)
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            if (!stopped) events.failed("Camera session failed")
                        }
                    },
                )
            )
        } catch (e: Exception) {
            events.failed("Camera: " + e.message)
        }
    }

    // ---------------------------------------------------------------- encoder

    private fun startEncoder() {
        // The camera texture is upright in the device's natural orientation; a turned display
        // swaps the shape once more.
        val naturalPortrait = (sensorOrientation % 180 != 0) == (cameraWidth > cameraHeight)
        val portrait = naturalPortrait == (rotation % 180 == 0)
        width = if (portrait) quality[1] else quality[0]
        height = if (portrait) quality[0] else quality[1]
        encode.post {
            sps = null
            pps = null
        }
        val started =
            try {
                createEncoder(true)
            } catch (first: Exception) {
                try {
                    createEncoder(false)
                } catch (e: Exception) {
                    encoder = null
                    events.failed("Encoder: " + e.message)
                    return
                }
            }
        encoder = started
        encoderSurface =
            EGL14.eglCreateWindowSurface(
                display,
                eglConfig,
                encoderInput,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
        started.start()
        events.self(width, height)
    }

    private fun createEncoder(baseline: Boolean): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, quality[2])
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        // Baseline decodes everywhere, the Echo Shows' decoders included.
        if (baseline)
            format.setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            )
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}

                    override fun onOutputBufferAvailable(
                        c: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo,
                    ) {
                        output(c, index, info)
                    }

                    override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                        if (c === encoder) events.failed("Encoder: " + e.message)
                    }

                    override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                        f.getByteBuffer("csd-0")?.let { config(it) }
                        f.getByteBuffer("csd-1")?.let { config(it) }
                    }
                },
                encode,
            )
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderInput = codec.createInputSurface()
            return codec
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun config(buffer: ByteBuffer) {
        val bytes = ByteArray(buffer.remaining())
        buffer.duplicate().get(bytes)
        for (unit in VideoWire.nals(bytes)) {
            when (VideoWire.type(unit)) {
                VideoWire.NAL_SPS -> sps = unit
                VideoWire.NAL_PPS -> pps = unit
            }
        }
    }

    /** One encoded access unit, on the encoder thread. */
    private fun output(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        try {
            val buffer = c.getOutputBuffer(index)
            if (buffer == null || info.size == 0) return
            val bytes = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.get(bytes, 0, info.size)
            val units = VideoWire.nals(bytes)
            VideoWire.find(units, VideoWire.NAL_SPS)?.let { sps = it }
            VideoWire.find(units, VideoWire.NAL_PPS)?.let { pps = it }
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
            val key =
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 ||
                    VideoWire.find(units, VideoWire.NAL_IDR) != null
            if (key && (sps == null || pps == null)) return
            events.frame(
                VideoWire.pack(key, width, height, info.presentationTimeUs / 1000, sps, pps, units)
            )
        } catch (ignored: IllegalStateException) {
        } finally {
            try {
                c.releaseOutputBuffer(index, false)
            } catch (ignored: IllegalStateException) {
            }
        }
    }

    private fun stopEncoder() {
        if (encoderSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(display, encoderSurface)
        }
        encoderSurface = EGL14.EGL_NO_SURFACE
        val old = encoder
        encoder = null
        if (old != null) {
            try {
                old.stop()
            } catch (ignored: RuntimeException) {
            }
            old.release()
        }
        encoderInput?.release()
        encoderInput = null
    }

    // ---------------------------------------------------------------- GL

    private fun setUpEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL unavailable" }
        val attributes =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] != 0) {
            "No EGL config"
        }
        eglConfig = configs[0]
        eglContext =
            EGL14.eglCreateContext(
                display,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
        pbuffer =
            EGL14.eglCreatePbufferSurface(
                display,
                eglConfig,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(program)
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texture = t[0]
        val oes = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(oes, texture)
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    /** A new camera frame, on the GL thread. */
    private fun draw() {
        val frames = cameraTexture
        if (stopped || frames == null) return
        try {
            frames.updateTexImage()
        } catch (e: RuntimeException) {
            return
        }
        frames.getTransformMatrix(texMatrix)
        val now = frames.timestamp
        // The texture is upright in the natural orientation; turn it with the display.
        val turned = rotation % 180 != 0
        val naturalPortrait = (sensorOrientation % 180 != 0) == (cameraWidth > cameraHeight)
        val contentShort = min(cameraWidth, cameraHeight)
        val contentLong = max(cameraWidth, cameraHeight)
        val portrait = naturalPortrait != turned
        val contentWidth = if (portrait) contentShort else contentLong
        val contentHeight = if (portrait) contentLong else contentShort

        val interval = 1_000_000_000L / quality[2]
        if (encoderSurface !== EGL14.EGL_NO_SURFACE && now - lastEncodedNs >= interval * 8 / 10) {
            lastEncodedNs = now
            // Others see the picture as it is, not mirrored like the self view.
            render(encoderSurface, width, height, contentWidth, contentHeight, rotation, front, true)
            EGLExt.eglPresentationTimeANDROID(display, encoderSurface, now)
            EGL14.eglSwapBuffers(display, encoderSurface)
        }
        if (previewSurface !== EGL14.EGL_NO_SURFACE) {
            // The view decides its own size.
            EGL14.eglQuerySurface(display, previewSurface, EGL14.EGL_WIDTH, previewSize, 0)
            EGL14.eglQuerySurface(display, previewSurface, EGL14.EGL_HEIGHT, previewSize, 1)
            if (previewSize[0] > 0 && previewSize[1] > 0) {
                render(
                    previewSurface,
                    previewSize[0],
                    previewSize[1],
                    contentWidth,
                    contentHeight,
                    rotation,
                    false,
                    true,
                )
                EGL14.eglSwapBuffers(display, previewSurface)
            }
        }
    }

    private fun render(
        target: EGLSurface,
        w: Int,
        h: Int,
        contentWidth: Int,
        contentHeight: Int,
        turn: Int,
        flip: Boolean,
        crop: Boolean,
    ) {
        if (!EGL14.eglMakeCurrent(display, target, target, eglContext)) return
        GLES20.glViewport(0, 0, w, h)
        val content = contentWidth.toFloat() / contentHeight
        val surface = w.toFloat() / h
        var sx = 1f
        var sy = 1f
        if (crop == (content > surface)) sx = content / surface else sy = surface / content
        Matrix.setIdentityM(mvp, 0)
        Matrix.scaleM(mvp, 0, sx, sy, 1f)
        if (flip) Matrix.scaleM(mvp, 0, -1f, 1f, 1f)
        Matrix.rotateM(mvp, 0, turn.toFloat(), 0f, 0f, 1f)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTex, 1, false, texMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun releasePreview() {
        if (previewSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(display, previewSurface)
        }
        previewSurface = EGL14.EGL_NO_SURFACE
    }

    private fun releaseEgl() {
        if (display === EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        if (pbuffer !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
        display = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        pbuffer = EGL14.EGL_NO_SURFACE
    }

    companion object {
        /** Width, height (landscape), frame rate and bitrate of each video quality. */
        fun quality(q: String?): IntArray =
            when (q) {
                "low" -> intArrayOf(640, 480, 15, 500_000)
                "high" -> intArrayOf(1280, 720, 30, 2_500_000)
                else -> intArrayOf(640, 480, 24, 1_000_000)
            }

        private const val VERTEX =
            "uniform mat4 uMvp;\nuniform mat4 uTex;\nattribute vec4 aPos;\nattribute vec4 aTex;\n" +
                "varying vec2 vTex;\nvoid main() {\n  gl_Position = uMvp * aPos;\n" +
                "  vTex = (uTex * aTex).xy;\n}\n"
        private const val FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\n" +
                "varying vec2 vTex;\nuniform samplerExternalOES sTex;\n" +
                "void main() {\n  gl_FragColor = texture2D(sTex, vTex);\n}\n"
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val QUAD_TEX = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private fun pickCamera(manager: CameraManager, wanted: String?): String? {
            val ids = manager.cameraIdList
            if (wanted != null && wanted in ids) return wanted
            var fallback: String? = null
            for (id in ids) {
                val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) return id
                if (fallback == null) fallback = id
            }
            return fallback
        }

        /** The smallest size at least as large as wanted with its aspect, else the closest one. */
        fun pickSize(sizes: Array<Size>, w: Int, h: Int): Size {
            sizes
                .filter {
                    it.width.toLong() * h == it.height.toLong() * w && it.width >= w && it.height >= h
                }
                .minByOrNull { it.width }
                ?.let { return it }
            return sizes.minBy { abs(it.width.toLong() * it.height - w.toLong() * h) }
        }

        private fun pickFps(ranges: Array<Range<Int>>?, fps: Int): Range<Int>? {
            if (ranges == null) return null
            var best: Range<Int>? = null
            for (r in ranges) {
                if (!r.contains(fps)) continue
                if (best == null ||
                    r.upper < best.upper ||
                    (r.upper == best.upper && r.lower > best.lower)
                ) best = r
            }
            return best
        }

        private fun shader(type: Int, source: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, source)
            GLES20.glCompileShader(s)
            return s
        }

        private fun floats(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }
    }
}
