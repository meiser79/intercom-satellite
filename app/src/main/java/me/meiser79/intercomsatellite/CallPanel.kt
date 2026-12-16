package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The in-call screen (incoming, outgoing, announcement). Views are created once and updated in
 * place.
 */
internal class CallPanel(
    private val root: View,
    fullFrame: View,
    private val config: Config,
    private val host: Host,
) {
    interface Host {
        fun engine(): Engine?

        fun acceptCall()

        /** Answers with the camera on, after asking for it. */
        fun acceptVideoCall()

        /** Turns the camera on (after asking for it) or off. */
        fun toggleCamera()

        fun trust(peer: Peer)
    }

    private val tag: TextView = root.findViewById(R.id.call_tag)
    private val glyph: ImageView = root.findViewById(R.id.call_glyph)
    private val name: TextView = root.findViewById(R.id.call_name)
    private val status: TextView = root.findViewById(R.id.call_status)
    private val timer: TextView = root.findViewById(R.id.call_timer)
    private val error: TextView = root.findViewById(R.id.call_error)
    private val hint: TextView = root.findViewById(R.id.call_hint)
    private val meter: LevelMeter = root.findViewById(R.id.level_meter)
    private val trust: MaterialButton = root.findViewById(R.id.btn_trust)
    private val accept: MaterialButton = root.findViewById(R.id.btn_accept)
    private val acceptVideo: MaterialButton = root.findViewById(R.id.btn_accept_video)
    private val camera: MaterialButton = root.findViewById(R.id.btn_camera)
    private val switchCamera: MaterialButton = root.findViewById(R.id.btn_switch_camera)
    private val controls: View = root.findViewById(R.id.call_controls)
    private val video: View = root.findViewById(R.id.call_video)
    private val avatar: View = root.findViewById(R.id.call_avatar)
    private val selfCard: View = root.findViewById(R.id.video_self_card)
    private val farView: TextureView = root.findViewById(R.id.video_far)
    private val selfView: TextureView = root.findViewById(R.id.video_self)
    private val videoNote: TextView = root.findViewById(R.id.video_note)
    private val talk: MaterialButton = root.findViewById(R.id.btn_talk)
    private val decline: MaterialButton = root.findViewById(R.id.btn_decline)
    private val speaker: MaterialButton = root.findViewById(R.id.btn_speaker)
    private val pushToTalk: MaterialButton = root.findViewById(R.id.btn_push_to_talk)
    private val fullscreen: MaterialButton = root.findViewById(R.id.btn_fullscreen)
    private val full = FullScreenVideo(fullFrame, host)
    private var farSurface: Surface? = null
    private var shownFarWidth = 0
    private var shownFarHeight = 0
    private var shownSelfWidth = 0
    private var shownSelfHeight = 0
    private var shownMaxHeight = 0
    private var rotation = -1
    private var touchHeld = false
    private var finishReason = R.string.msg_call_ended

    /** The call that opened in full screen already. */
    private var fullScreenCall = ""

    init {
        meter.setLevelSource({ host.engine()?.audio?.level ?: 0.0 })
        accept.setOnClickListener { host.acceptCall() }
        acceptVideo.setOnClickListener { host.acceptVideoCall() }
        camera.setOnClickListener { host.toggleCamera() }
        full.camera.setOnClickListener { host.toggleCamera() }
        val switchIt = View.OnClickListener { host.engine()?.switchCamera() }
        switchCamera.setOnClickListener(switchIt)
        full.switchCamera.setOnClickListener(switchIt)
        fullscreen.setOnClickListener { full.enter() }
        video.setOnClickListener { full.enter() }
        setUpVideoViews()
        trust.setOnClickListener {
            val e = host.engine()
            val peer = e?.peer
            if (peer != null) host.trust(peer)
        }
        val finish = View.OnClickListener {
            host.engine()?.finish(root.context.getString(finishReason), true)
        }
        decline.setOnClickListener(finish)
        full.end.setOnClickListener(finish)
        setUpTalkButton(talk)
        setUpTalkButton(full.mic)

        // The buttons toggle themselves on a tap; the next render sets them from the engine.
        pushToTalk.setOnClickListener {
            val e = host.engine() ?: return@setOnClickListener
            e.handsFree(!e.handsFree)
            updateTalk(e)
        }
        val toggleSpeaker = View.OnClickListener {
            val e = host.engine() ?: return@OnClickListener
            e.speaker = !e.speaker
            e.audio.speaker(e.speaker)
            updateTalk(e)
        }
        speaker.setOnClickListener(toggleSpeaker)
        full.speaker.setOnClickListener(toggleSpeaker)
    }

    /** Hands the picture surfaces to the call's video while they exist. */
    private fun setUpVideoViews() {
        farView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    val surface = Surface(t)
                    farSurface = surface
                    host.engine()?.video?.farSurface(VideoPipe.APP, surface)
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    host.engine()?.video?.farSurface(VideoPipe.APP, null)
                    farSurface?.release()
                    farSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }
        selfView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                    host.engine()?.video?.selfSurface(VideoPipe.APP, t)
                }

                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    host.engine()?.video?.selfSurface(VideoPipe.APP, null)
                    return true
                }

                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            }
    }

    /** Hold to talk, or tap to toggle the microphone while hands-free is on. */
    @SuppressLint("ClickableViewAccessibility") // a tap still clicks it
    private fun setUpTalkButton(talk: MaterialButton) {
        talk.setOnTouchListener { v, event ->
            val e = host.engine() ?: return@setOnTouchListener true
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                v.parent.requestDisallowInterceptTouchEvent(true)
                if (!e.handsFree) {
                    touchHeld = true
                    e.talk(true)
                    updateTalk(e)
                }
                return@setOnTouchListener true
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (touchHeld) {
                    e.talk(false)
                    updateTalk(e)
                }
                v.parent.requestDisallowInterceptTouchEvent(false)
                if (action == MotionEvent.ACTION_UP) v.performClick() else touchHeld = false
            }
            true
        }
        talk.setOnClickListener {
            if (touchHeld) {
                touchHeld = false
                return@setOnClickListener
            }
            val e = host.engine() ?: return@setOnClickListener
            if (e.handsFree) e.talk(!e.sending) else e.handsFree(true)
            updateTalk(e)
        }
    }

    /** Structural update: which controls are visible and what the texts say. */
    fun render(e: Engine) {
        val ringing = e.state == CallState.RINGING
        val live = e.state in setOf(CallState.IN_CALL, CallState.BROADCASTING)
        val peer = e.peer

        tag.setText(
            when {
                ringing -> R.string.tag_incoming
                e.broadcast -> R.string.tag_announcement
                else -> R.string.tag_call
            }
        )
        glyph.setImageResource(
            when {
                e.broadcast -> R.drawable.ic_volume_up
                peer == null -> R.drawable.ic_call
                else -> RoomIcons.drawable(config.icon(peer.id))
            }
        )
        name.text =
            when {
                e.state == CallState.BROADCASTING -> e.announcementTitle
                peer == null -> root.context.getString(R.string.fallback_kiosk)
                else -> config.display(peer)
            }
        status.text = statusText(e)

        val showError = e.detail.isNotEmpty() && !live
        error.visibility = if (showError) View.VISIBLE else View.GONE
        error.text = e.detail
        trust.visibility =
            if (peer != null && peer.candidatePin.isNotEmpty()) View.VISIBLE else View.GONE

        accept.visibility = if (ringing) View.VISIBLE else View.GONE
        val cameraUsable = e.peerVideo && !e.broadcast && e.cameraReady()
        acceptVideo.visibility = if (ringing && cameraUsable) View.VISIBLE else View.GONE
        val callUnderway =
            e.state in setOf(CallState.CALLING, CallState.CONNECTING, CallState.IN_CALL)
        camera.visibility = if (callUnderway && cameraUsable) View.VISIBLE else View.GONE
        switchCamera.visibility =
            if (callUnderway && cameraUsable && e.cameraOn && e.video.canSwitchCamera())
                View.VISIBLE
            else View.GONE
        camera.isChecked = e.cameraOn
        val cameraLabel =
            root.context.getString(
                if (e.cameraOn) R.string.camera_turn_off else R.string.camera_turn_on
            )
        camera.contentDescription = cameraLabel
        camera.tooltipText = cameraLabel
        renderVideo(e)
        full.mic.visibility = if (live) View.VISIBLE else View.GONE
        full.speaker.visibility = if (live) View.VISIBLE else View.GONE
        full.camera.visibility = camera.visibility
        full.camera.isChecked = e.cameraOn
        full.camera.contentDescription = cameraLabel
        full.camera.tooltipText = cameraLabel
        full.switchCamera.visibility = switchCamera.visibility
        // A video call opens in full screen once, as it is answered; leaving it stays left.
        val activity = root.context as? Activity
        if (e.state == CallState.IN_CALL &&
            !e.broadcast &&
            FullScreenVideo.possible(e) &&
            e.callId != fullScreenCall &&
            activity?.isInPictureInPictureMode != true
        ) {
            fullScreenCall = e.callId
            full.enter()
        }
        full.render(e)
        talk.visibility = if (live) View.VISIBLE else View.GONE
        // While a call made here rings, the loudspeaker can already be chosen.
        val dialing = e.state == CallState.CALLING && !e.broadcast
        speaker.visibility = if (live || dialing) View.VISIBLE else View.GONE
        if (dialing) speaker.isChecked = e.speaker
        pushToTalk.visibility = if (live) View.VISIBLE else View.GONE
        controls.isVisible = camera.isVisible || speaker.isVisible
        hint.visibility = if (live) View.VISIBLE else View.GONE

        if (live) updateTalk(e)

        when {
            ringing -> {
                decline.setText(R.string.decline)
                finishReason = R.string.msg_call_declined
            }
            live -> {
                decline.setText(R.string.end_call)
                finishReason = R.string.msg_call_ended
            }
            else -> {
                decline.setText(
                    if (e.broadcast) R.string.close_announcement else R.string.cancel_call
                )
                finishReason = R.string.msg_call_ended
            }
        }
    }

    /** Where the kiosk's picture is on screen, or null when it is not shown. */
    fun farBounds(): Rect? = if (full.shown()) full.farBounds() else bounds(farView)

    /** Where this phone's camera is on screen, or null when it is not shown. */
    fun selfBounds(): Rect? = if (full.shown()) full.selfBounds() else bounds(selfView)

    private fun bounds(view: View): Rect? {
        val r = Rect()
        return if (view.isShown && view.getGlobalVisibleRect(r)) r else null
    }

    /** The picture area: the other side's picture with this side's camera in the corner. */
    private fun renderVideo(e: Engine) {
        val show = e.cameraOn || e.farCamera
        video.visibility = if (show) View.VISIBLE else View.GONE
        avatar.visibility = if (show) View.GONE else View.VISIBLE
        farView.visibility = if (e.farCamera) View.VISIBLE else View.INVISIBLE
        selfCard.visibility = if (e.cameraOn) View.VISIBLE else View.GONE
        fullscreen.visibility = if (FullScreenVideo.possible(e)) View.VISIBLE else View.GONE
        shownFarWidth = -1
        shownFarHeight = -1
        shownSelfWidth = -1
        shownSelfHeight = -1
        if (show) layoutVideo(e)
        updateVideoNote(e)
    }

    /** Sizes the picture area to the pictures' shapes; they change when either phone turns. */
    private fun layoutVideo(e: Engine) {
        val v = e.video
        val farWidth = v.farWidth
        val farHeight = v.farHeight
        val selfWidth = v.selfWidth
        val selfHeight = v.selfHeight
        val maxHeight = maxVideoHeight()
        if (farWidth == shownFarWidth &&
            farHeight == shownFarHeight &&
            selfWidth == shownSelfWidth &&
            selfHeight == shownSelfHeight &&
            maxHeight == shownMaxHeight
        ) return
        val metrics = root.resources.displayMetrics
        val available = if (root.width > 0) root.width else metrics.widthPixels
        val density = metrics.density
        // The card around the picture has 16dp padding.
        val width = max(1, available - (32 * density).roundToInt())
        val frameHeight =
            if (farWidth > 0 && farHeight > 0)
                min(maxHeight, (width.toFloat() * farHeight / farWidth).roundToInt())
            else min(maxHeight, width * 3 / 4)
        setSize(video, ViewGroup.LayoutParams.MATCH_PARENT, frameHeight)
        if (farWidth > 0 && farHeight > 0) {
            val scale = min(width.toFloat() / farWidth, frameHeight.toFloat() / farHeight)
            setSize(farView, (farWidth * scale).roundToInt(), (farHeight * scale).roundToInt())
        } else
            setSize(farView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val selfLong = (128 * density).roundToInt()
        if (selfWidth > 0 && selfHeight > 0) {
            if (selfHeight >= selfWidth) setSize(selfCard, selfLong * selfWidth / selfHeight, selfLong)
            else setSize(selfCard, selfLong, selfLong * selfHeight / selfWidth)
        }
        shownFarWidth = farWidth
        shownFarHeight = farHeight
        shownSelfWidth = selfWidth
        shownSelfHeight = selfHeight
        shownMaxHeight = maxHeight
    }

    /**
     * The picture gets what the screen has left beside the rest of the call screen, so the end
     * button stays in view without scrolling; at least 160dp.
     */
    private fun maxVideoHeight(): Int {
        val metrics = root.resources.displayMetrics
        val density = metrics.density
        val scroll = root.rootView.findViewById<View>(R.id.scroll)
        if (scroll == null || scroll.height == 0 || root.height == 0)
            return (metrics.heightPixels * 0.3f).roundToInt()
        val others = root.height - if (video.isVisible) video.height else 0
        // The 16dp padding around the call screen, above and below.
        val room =
            scroll.height -
                scroll.paddingTop -
                scroll.paddingBottom -
                (32 * density).roundToInt() -
                others
        return max((160 * density).roundToInt(), room)
    }

    private fun updateVideoNote(e: Engine) {
        val note =
            when {
                !e.farCamera -> if (e.cameraOn) R.string.video_far_off else 0
                !e.video.farShown -> R.string.video_waiting
                System.currentTimeMillis() - e.lastFarFrame > VIDEO_STALL_MS ->
                    R.string.video_reconnecting
                else -> 0
            }
        videoNote.visibility = if (note == 0) View.GONE else View.VISIBLE
        if (note != 0) videoNote.setText(note)
        full.showNote(note)
    }

    /** Leaves full screen, when the call is over. */
    fun leaveFullScreen() {
        full.leave()
    }

    /** Cheap per-tick update: elapsed time and level meter. */
    fun tick(e: Engine) {
        val seconds = if (e.since == 0L) 0 else (System.currentTimeMillis() - e.since) / 1000
        timer.text = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        meter.invalidate()
        if (video.isVisible) {
            layoutVideo(e)
            updateVideoNote(e)
        }
        if (full.shown()) full.layout(e)
        val turned = displayRotation()
        if (turned != rotation) {
            rotation = turned
            e.video.rotation(turned)
        }
    }

    private fun displayRotation(): Int = (root.display?.rotation ?: 0) * 90

    private fun statusText(e: Engine): String {
        val res =
            when (e.state) {
                CallState.CALLING -> R.string.status_calling
                CallState.RINGING -> R.string.status_ringing
                CallState.CONNECTING -> R.string.status_connecting
                CallState.LISTENING -> R.string.status_listening
                CallState.BROADCASTING -> return e.detail
                else ->
                    if (e.reconnecting) R.string.status_reconnecting
                    else R.string.status_connected
            }
        return root.context.getString(res)
    }

    private fun updateTalk(e: Engine) {
        val mic = e.audio.microphoneAvailable
        talk.isEnabled = mic
        pushToTalk.isEnabled = mic
        when {
            !mic -> {
                talk.setText(R.string.talk_unavailable)
                hint.setText(R.string.mic_unavailable_hint)
            }
            e.handsFree -> {
                talk.setText(if (e.sending) R.string.talk_mute else R.string.talk_unmute)
                hint.setText(if (e.sending) R.string.hint_handsfree_on else R.string.hint_muted)
            }
            else -> {
                talk.setText(if (e.sending) R.string.talk_speaking else R.string.talk_hold)
                hint.setText(if (e.sending) R.string.hint_transmitting else R.string.hint_hold)
            }
        }
        pushToTalk.isChecked = !e.handsFree
        full.mic.isEnabled = mic
        full.mic.isChecked = mic && e.sending
        full.mic.setIconResource(if (mic && e.sending) R.drawable.ic_mic else R.drawable.ic_mic_off)
        full.mic.contentDescription = talk.text
        full.mic.tooltipText = talk.text
        speaker.isChecked = e.speaker
        full.speaker.isChecked = e.speaker
    }

    private companion object {
        /** A picture that stopped arriving for this long says so instead of freezing silently. */
        const val VIDEO_STALL_MS = 3000L

        fun setSize(view: View, width: Int, height: Int) {
            val p = view.layoutParams
            if (p.width == width && p.height == height) return
            p.width = width
            p.height = height
            view.layoutParams = p
        }
    }
}
