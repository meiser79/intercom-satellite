package me.meiser79.intercomsatellite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.Surface

/**
 * The video hardware of a call: this device's camera and the decoder for the other side's picture.
 * The call screen, the picture-in-picture window and full screen hand over their surfaces as they
 * come and go. The call itself lives in [Engine].
 */
internal class VideoPipe(private val context: Context?, private val sink: Sink) {
    interface Sink {
        /** An encoded frame of this device's camera. */
        fun frame(frame: ByteArray)

        /** The decoder needs a key frame from the other side. */
        fun requestKey()

        /** The camera could not send. */
        fun failed(message: String)

        fun changed()
    }

    private var camera: CameraSender? = null
    private var far: VideoDecoder? = null
    private val farSurfaces = arrayOfNulls<Surface>(3)

    /** A SurfaceTexture each. */
    private val selfWindows = arrayOfNulls<Any>(3)
    private var selfWindow: Any? = null
    private var farSurface: Surface? = null
    private var rotation = 0
    private var cameraId: String? = null
    @Volatile var selfWidth = 0
    @Volatile var selfHeight = 0
    @Volatile var farWidth = 0
    @Volatile var farHeight = 0
    @Volatile var farShown = false
    private var hasCamera: Boolean? = null
    private var canSwitch: Boolean? = null

    @Synchronized
    fun hasCamera(): Boolean =
        hasCamera
            ?: (context != null &&
                    context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                .also { hasCamera = it }

    /** Whether the camera may be used now, permission included. */
    fun cameraAllowed(): Boolean =
        hasCamera() &&
            context!!.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    @Synchronized fun cameraOn(): Boolean = camera != null

    /** The bitrate the link asks for, 0 for the quality's; a camera started anew keeps it. */
    private var bitrate = 0

    @Synchronized
    fun bitrate(next: Int) {
        bitrate = next
        camera?.bitrate(next)
    }

    @Synchronized
    fun startCamera(quality: String) {
        if (camera != null) return
        val started =
            CameraSender(
                context,
                quality,
                cameraId,
                rotation,
                bitrate = bitrate,
                events = object : CameraSender.Events {
                    override fun frame(frame: ByteArray) {
                        sink.frame(frame)
                    }

                    override fun self(width: Int, height: Int) {
                        selfWidth = width
                        selfHeight = height
                        sink.changed()
                    }

                    override fun failed(message: String) {
                        sink.failed(message)
                    }
                },
            )
        camera = started
        selfWindow?.let { started.preview(it) }
    }

    fun stopCamera() {
        val old: CameraSender?
        synchronized(this) {
            old = camera
            camera = null
            selfWidth = 0
            selfHeight = 0
        }
        old?.stop()
    }

    /** The camera to use, null for the front one. A running camera restarts on the new one. */
    private fun useCamera(id: String?, quality: String) {
        val restart: Boolean
        synchronized(this) {
            if (id == cameraId) return
            cameraId = id
            restart = camera != null
        }
        if (!restart) return
        stopCamera()
        startCamera(quality)
    }

    /** Whether there are a front and a back camera to switch between. */
    @Synchronized
    fun canSwitchCamera(): Boolean =
        canSwitch
            ?: (facingCamera(CameraCharacteristics.LENS_FACING_FRONT) != null &&
                    facingCamera(CameraCharacteristics.LENS_FACING_BACK) != null)
                .also { canSwitch = it }

    /** Moves the camera from the front to the back or back again; null picks the front one. */
    fun switchCamera(quality: String) {
        val next: String?
        synchronized(this) {
            val back = facingCamera(CameraCharacteristics.LENS_FACING_BACK)
            next = if (back != null && back != cameraId) back else null
        }
        useCamera(next, quality)
    }

    /** The first camera facing [facing], or null. */
    private fun facingCamera(facing: Int): String? {
        if (context == null) return null
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            for (id in manager.cameraIdList)
                if (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    facing
                ) return id
        } catch (ignored: Exception) {
        }
        return null
    }

    @Synchronized
    fun keyFrame() {
        camera?.keyFrame()
    }

    /** Starts showing the other side's picture. */
    @Synchronized
    fun openFar() {
        if (far != null) return
        farShown = false
        val decoder =
            VideoDecoder(
                object : VideoDecoder.Events {
                    override fun requestKey() {
                        sink.requestKey()
                    }

                    override fun shown(width: Int, height: Int) {
                        farWidth = width
                        farHeight = height
                        farShown = true
                        sink.changed()
                    }

                    override fun failed(message: String) {}
                }
            )
        far = decoder
        decoder.surface(farSurface)
    }

    @Synchronized
    fun closeFar() {
        far?.close()
        far = null
        farShown = false
        farWidth = 0
        farHeight = 0
    }

    fun receive(frame: ByteArray) {
        val decoder = synchronized(this) { far }
        decoder?.push(frame)
    }

    /** A screen's surface for the other side's picture, or null when it is gone. */
    @Synchronized
    fun farSurface(source: Int, surface: Surface?) {
        farSurfaces[source] = surface
        val next = first(farSurfaces)
        if (next === farSurface) return
        farSurface = next
        far?.surface(next)
    }

    /**
     * A screen's self view, a SurfaceTexture or a Surface, or null when it is gone. Returns once the
     * camera no longer draws into a view taken away.
     */
    fun selfSurface(source: Int, window: Any?) {
        val current: CameraSender?
        val next: Any?
        synchronized(this) {
            selfWindows[source] = window
            next = first(selfWindows)
            if (next === selfWindow) return
            selfWindow = next
            current = camera
        }
        current?.preview(next)
    }

    /** The display rotation in degrees. */
    @Synchronized
    fun rotation(degrees: Int) {
        if (degrees == rotation) return
        rotation = degrees
        camera?.rotation(degrees)
    }

    fun stop() {
        stopCamera()
        closeFar()
    }

    companion object {
        /**
         * Who hands over a surface: the call screen, the picture-in-picture window, or the call in
         * full screen. The first of picture-in-picture, full screen and call screen that has one
         * shows the picture.
         */
        const val APP = 0
        const val PIP = 1
        const val FULL = 2

        private fun <T> first(by: Array<T?>): T? =
            listOf(PIP, FULL, APP).firstNotNullOfOrNull { by[it] }
    }
}
