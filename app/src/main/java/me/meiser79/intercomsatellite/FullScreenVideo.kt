package me.meiser79.intercomsatellite

import android.app.Activity
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A video call over the whole screen, without the system bars: the other side's picture as large
 * as it fits, this phone's camera in a corner, and the call's controls, which a tap on the picture
 * hides and shows. Like the camera, it turns the loudspeaker on unless a headset is in. Back or its
 * button returns to the call screen; it closes by itself when the call ends or no picture is left.
 * Its views take over the pictures from the call screen while it shows (VideoPipe.FULL).
 */
internal class FullScreenVideo(private val frame: View, private val host: CallPanel.Host) {
    val mic: MaterialButton = frame.findViewById(R.id.full_mic)
    val speaker: MaterialButton = frame.findViewById(R.id.full_speaker)
    val camera: MaterialButton = frame.findViewById(R.id.full_camera)
    val switchCamera: MaterialButton = frame.findViewById(R.id.full_switch_camera)
    val end: MaterialButton = frame.findViewById(R.id.full_end)

    private val selfCard: View = frame.findViewById(R.id.full_self_card)
    private val controls: View = frame.findViewById(R.id.full_controls)
    private val exit: View = frame.findViewById(R.id.full_exit)
    private val farView: TextureView = frame.findViewById(R.id.full_far)
    private val selfView: TextureView = frame.findViewById(R.id.full_self)
    private val note: TextView = frame.findViewById(R.id.full_note)
    private val window = (frame.context as Activity).window
    private val leaveOnBack =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                leave()
            }
        }
    private var farSurface: Surface? = null
    private var selfTexture: SurfaceTexture? = null
    private var shown = false
    private var controlsShown = true
    private var lightBars = false
    private var shownFarWidth = -1
    private var shownFarHeight = -1
    private var shownSelfWidth = -1
    private var shownSelfHeight = -1
    private var shownRoomWidth = -1
    private var shownRoomHeight = -1

    init {
        exit.setOnClickListener { leave() }
        frame.setOnClickListener { showControls(!controlsShown) }
        val activity = frame.context
        if (activity is ComponentActivity)
            activity.onBackPressedDispatcher.addCallback(activity, leaveOnBack)
        // Clear of a camera cutout, and of the system bars while they are swiped in; the same on
        // both sides, so the picture and the controls stay in the middle of the screen also when a
        // turned phone has its cutout on one side.
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val safe =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            val side = max(safe.left, safe.right)
            v.setPadding(side, safe.top, side, safe.bottom)
            insets
        }
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val e = host.engine()
            if (shown && e != null) layout(e)
        }
        setUpViews()
    }

    fun shown(): Boolean = shown

    fun enter() {
        val e = host.engine()
        if (shown || !possible(e)) return
        shown = true
        leaveOnBack.isEnabled = true
        e!!.speakerForPicture()
        frame.visibility = View.VISIBLE
        showControls(true)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        lightBars = bars.isAppearanceLightStatusBars
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        shownFarWidth = -1
        shownFarHeight = -1
        shownSelfWidth = -1
        shownSelfHeight = -1
        render(e)
    }

    fun leave() {
        if (!shown) return
        shown = false
        leaveOnBack.isEnabled = false
        frame.visibility = View.GONE
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.show(WindowInsetsCompat.Type.systemBars())
        bars.isAppearanceLightStatusBars = lightBars
        bars.isAppearanceLightNavigationBars = lightBars
        // A hidden TextureView keeps its surface, which would keep the pictures from the call
        // screen.
        host.engine()?.let {
            it.video.farSurface(VideoPipe.FULL, null)
            it.video.selfSurface(VideoPipe.FULL, null)
        }
    }

    /** What changed in the call: closes when there is no picture left, else shows what there is. */
    fun render(e: Engine?) {
        if (!shown) return
        if (e == null || !possible(e)) {
            leave()
            return
        }
        farView.visibility = if (e.farCamera) View.VISIBLE else View.INVISIBLE
        selfCard.visibility = if (e.cameraOn) View.VISIBLE else View.GONE
        farSurface?.let { e.video.farSurface(VideoPipe.FULL, it) }
        e.video.selfSurface(VideoPipe.FULL, if (e.cameraOn) selfTexture else null)
        layout(e)
    }

    /** Where the kiosk's picture is on screen, or null when it is not shown here. */
    fun farBounds(): Rect? = bounds(farView)

    /** Where this phone's camera is on screen, or null when it is not shown here. */
    fun selfBounds(): Rect? = bounds(selfView)

    private fun bounds(view: View): Rect? {
        val r = Rect()
        return if (shown && view.isShown && view.getGlobalVisibleRect(r)) r else null
    }

    fun showNote(text: Int) {
        note.visibility = if (text == 0) View.GONE else View.VISIBLE
        if (text != 0) note.setText(text)
    }

    private fun showControls(show: Boolean) {
        controlsShown = show
        val v = if (show) View.VISIBLE else View.GONE
        controls.visibility = v
        exit.visibility = v
    }

    /** The kiosk's picture as large as it fits, uncut; this phone's camera at its shape. */
    fun layout(e: Engine) {
        val v = e.video
        val roomWidth = frame.width - frame.paddingLeft - frame.paddingRight
        val roomHeight = frame.height - frame.paddingTop - frame.paddingBottom
        if (roomWidth <= 0 || roomHeight <= 0) return
        val farWidth = v.farWidth
        val farHeight = v.farHeight
        val selfWidth = v.selfWidth
        val selfHeight = v.selfHeight
        if (farWidth == shownFarWidth &&
            farHeight == shownFarHeight &&
            selfWidth == shownSelfWidth &&
            selfHeight == shownSelfHeight &&
            roomWidth == shownRoomWidth &&
            roomHeight == shownRoomHeight
        ) return
        if (farWidth > 0 && farHeight > 0) {
            val scale = min(roomWidth.toFloat() / farWidth, roomHeight.toFloat() / farHeight)
            setSize(farView, (farWidth * scale).roundToInt(), (farHeight * scale).roundToInt())
        } else {
            val all = ViewGroup.LayoutParams.MATCH_PARENT
            setSize(farView, all, all)
        }
        val density = frame.resources.displayMetrics.density
        // A little larger than on the call screen, but never more than a third of the screen.
        val selfLong = min((160 * density).roundToInt(), min(roomWidth, roomHeight) / 3)
        if (selfWidth > 0 && selfHeight > 0) {
            if (selfHeight >= selfWidth) setSize(selfCard, selfLong * selfWidth / selfHeight, selfLong)
            else setSize(selfCard, selfLong, selfLong * selfHeight / selfWidth)
        }
        shownFarWidth = farWidth
        shownFarHeight = farHeight
        shownSelfWidth = selfWidth
        shownSelfHeight = selfHeight
        shownRoomWidth = roomWidth
        shownRoomHeight = roomHeight
    }

    /** Hands the picture surfaces to the call's video while full screen shows. */
    private fun setUpViews() {
        farView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    val surface = Surface(t)
                    farSurface = surface
                    val e = host.engine()
                    if (e != null && shown) e.video.farSurface(VideoPipe.FULL, surface)
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    host.engine()?.video?.farSurface(VideoPipe.FULL, null)
                    farSurface?.release()
                    farSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }
        selfView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    selfTexture = t
                    val e = host.engine()
                    if (e != null && shown && e.cameraOn) e.video.selfSurface(VideoPipe.FULL, t)
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    host.engine()?.video?.selfSurface(VideoPipe.FULL, null)
                    selfTexture = null
                    return true
                }

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }
    }

    companion object {
        /** Whether the call has a picture to show in full screen. */
        fun possible(e: Engine?): Boolean = e != null && e.active() && (e.cameraOn || e.farCamera)

        private fun setSize(view: View, width: Int, height: Int) {
            val p = view.layoutParams
            if (p.width == width && p.height == height) return
            p.width = width
            p.height = height
            view.layoutParams = p
        }
    }
}
