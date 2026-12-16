package me.meiser79.intercomsatellite

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The calls with kiosks as Android calls, through Core-Telecom: Bluetooth headsets, cars, Android
 * Auto and watches show them and can answer, mute and hang up. The app still rings and shows each
 * call itself; Telecom holds its state and plays its audio where it belongs. Announcements stay
 * out of it. IntercomService calls everything here on the main thread.
 */
internal class TelecomCalls(private val service: IntercomService) : AudioPipe.Router {
    private val manager = CallsManager(service)
    private val scope = MainScope()
    private var registered = false
    private var call: Held? = null

    /** A call Telecom would not take, so it is not offered again. */
    private var refused = ""

    /** A call Telecom holds, and what is known of it there. */
    private inner class Held(val id: String, val engine: Engine, val incoming: Boolean) {
        /** What to tell Telecom, in order, once it holds the call. */
        val commands = Channel<suspend CallControlScope.() -> Unit>(Channel.UNLIMITED)
        var job: Job? = null

        /** Answered or connected in Telecom, here or on a headset, car or watch. */
        var active = false

        /** Taken by Telecom, which then also handles a headset's play button. */
        var taken = false

        /** Ended in Telecom, or ending. */
        var over = false
        var endpoints: List<CallEndpointCompat> = emptyList()
        var endpoint: CallEndpointCompat? = null

        /** Where the app wants the audio: AudioPipe.EARPIECE, SPEAKER or HEADSET; -1 for none. */
        var wanted = -1

        /** Whether the call is muted in Telecom, as last told or set. */
        var muted = false

        /** When the app last muted or unmuted the call, to tell Telecom's late echo of it. */
        var mutedAt = 0L

        /** The endpoint asked for last; Telecom can report the previous call's at first. */
        var asked: String? = null

        /** When the app last asked for an endpoint, to tell a move from outside from its own. */
        var askedAt = 0L

        fun send(command: suspend CallControlScope.() -> Unit) {
            commands.trySend(command)
        }
    }

    /** Registers the app as one that places its own calls; done at start, as Android Auto asks. */
    fun start() {
        register()
    }

    private fun register(): Boolean {
        if (registered) return true
        return try {
            manager.registerAppWithTelecom(
                CallsManager.CAPABILITY_BASELINE or CallsManager.CAPABILITY_SUPPORTS_VIDEO_CALLING
            )
            registered = true
            name()
            true
        } catch (e: Exception) {
            service.engine?.diagnostics?.error("Android call registration", e)
            false
        }
    }

    /**
     * Telecom names a self-managed account after its app, but when Core-Telecom registers the
     * account anew it does not find the app and falls back to the package name, which Android Auto
     * shows under the call. Changing the account once more, Telecom finds it. The account is
     * written as Core-Telecom writes it from Android 14 on, with the app's icon; before, Core-Telecom
     * works through its own connection service and the account stays as it is.
     */
    private fun name() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            val telecom = service.getSystemService(TelecomManager::class.java) ?: return
            for (handle in telecom.ownSelfManagedPhoneAccounts)
                telecom.registerPhoneAccount(
                    PhoneAccount.builder(handle, service.getString(R.string.app_name))
                        .setCapabilities(
                            PhoneAccount.CAPABILITY_SELF_MANAGED or
                                PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS or
                                PhoneAccount.CAPABILITY_VIDEO_CALLING or
                                PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING
                        )
                        .setExtras(Bundle().apply { putBoolean(CORE_TELECOM_ACCOUNT, true) })
                        .setIcon(Icon.createWithResource(service, R.mipmap.ic_launcher))
                        .build()
                )
        } catch (e: Exception) {
            service.engine?.diagnostics?.error("Android call account name", e)
        }
    }

    /** Whether Telecom holds the call, which then also handles a headset's play button. */
    val holding: Boolean
        get() = call?.taken == true

    /** Follows the call: a new one goes to Telecom, an answered one is set active, an ended one leaves. */
    fun sync(e: Engine) {
        val live = e.active() && !e.broadcast && e.callId.isNotEmpty()
        call?.let { held ->
            if (!live || held.id != e.callId || held.engine !== e) end(held, cause(held, e))
        }
        if (live && call == null && e.callId != refused &&
            e.state in setOf(CallState.RINGING, CallState.CALLING)
        ) begin(e)
        val held = call ?: return
        syncMute(held, e)
        if (held.active || held.over) return
        val connected =
            if (held.incoming) e.state in setOf(CallState.CONNECTING, CallState.IN_CALL)
            else e.state == CallState.IN_CALL
        if (!connected) return
        held.active = true
        val type = callType(e)
        held.send {
            if (held.incoming) answer(type) else setActive()
            applyRoute(held)
        }
    }

    /**
     * Tells Telecom, and with it a watch, the car or a headset, whether the microphone is closed.
     * Telecom mutes through the phone's microphone mute, which the app sets the same way.
     */
    private fun syncMute(held: Held, e: Engine) {
        if (!held.active || held.over || e.state != CallState.IN_CALL) return
        val muted = !e.sending
        if (muted == held.muted) return
        mute(held, muted)
    }

    private fun mute(held: Held, muted: Boolean) {
        held.muted = muted
        held.mutedAt = System.currentTimeMillis()
        try {
            service.getSystemService(AudioManager::class.java).isMicrophoneMute = muted
        } catch (x: Exception) {
            held.engine.diagnostics.error("Microphone mute (optional)", x)
        }
    }

    /** Ends the call in Telecom, as the service stops. */
    fun close() {
        call?.let { end(it, DisconnectCause.LOCAL) }
        scope.launch {
            delay(END_MS)
            scope.cancel()
        }
    }

    private fun callType(e: Engine) =
        if (e.peerVideo) CallAttributesCompat.CALL_TYPE_VIDEO_CALL
        else CallAttributesCompat.CALL_TYPE_AUDIO_CALL

    private fun begin(e: Engine) {
        if (!register()) {
            refused = e.callId
            return
        }
        val name = e.peer?.let { e.config.display(it) } ?: service.getString(R.string.fallback_kiosk)
        val held = Held(e.callId, e, e.state == CallState.RINGING)
        // A call made here plays where its call screen says from the start, ringback included.
        if (!held.incoming && e.speaker) held.wanted = AudioPipe.SPEAKER
        call = held
        e.audio.router(this)
        service.phoneCall(true)
        val attributes =
            CallAttributesCompat(
                displayName = name,
                // Some call logs keep only the dialable part of a plain name, but a SIP address
                // with a host whole.
                address = Uri.fromParts("sip", "$name@Intercom", null),
                direction =
                    if (held.incoming) CallAttributesCompat.DIRECTION_INCOMING
                    else CallAttributesCompat.DIRECTION_OUTGOING,
                callType = callType(e),
                callCapabilities = 0,
                // Kiosk calls stay out of the phone app's call log; the app keeps its own.
                isLogExcluded = true,
            )
        e.diagnostics.event("Call handed to Android")
        held.job =
            scope.launch {
                try {
                    manager.addCall(
                        attributes,
                        onAnswer = { answered(held) },
                        onDisconnect = { disconnected(held) },
                        onSetActive = {},
                        // Another call takes over, such as one on the SIM: this one stops talking.
                        onSetInactive = { held.engine.telecomMute(true) },
                    ) {
                        held.taken = true
                        if (call === held) service.callAdded()
                        launch { for (command in held.commands) command() }
                        launch {
                            currentCallEndpoint.collect {
                                val before = held.endpoint
                                held.endpoint = it
                                movedOutside(held, before, it)
                                reportRoute(held)
                                // While a call made here dials, Telecom may still move it.
                                if (!held.incoming && !held.active &&
                                    held.asked != it.identifier.toString()
                                ) {
                                    held.asked = null
                                    applyRoute(held)
                                }
                            }
                        }
                        launch {
                            availableEndpoints.collect {
                                held.endpoints = it
                                applyRoute(held)
                            }
                        }
                        launch {
                            // Telecom tells changes only, with no first state; a call starts
                            // unmuted, so the first mute on a watch or in the car counts too.
                            isMuted.collect {
                                val echo =
                                    System.currentTimeMillis() - held.mutedAt < ECHO_MS
                                if (it != held.muted && !echo) {
                                    held.muted = it
                                    held.engine.telecomMute(it)
                                }
                            }
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (x: Exception) {
                    e.diagnostics.error("Android call", x)
                    if (call === held) {
                        call = null
                        refused = held.id
                        e.audio.router(null)
                        service.phoneCall(false)
                    }
                }
            }
    }

    /** Answered on a headset, car or watch. */
    private fun answered(held: Held) {
        val e = held.engine
        check(call === held && e.callId == held.id && e.state == CallState.RINGING) { "Call gone" }
        // Answering needs the microphone; without the permission only the app can ask for it.
        check(
            service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ) { "No microphone permission" }
        held.active = true
        service.microphone()
        e.answerRemotely()
    }

    /** Declined or hung up on a headset, car or watch. */
    private fun disconnected(held: Held) {
        held.over = true
        val e = held.engine
        if (e.callId == held.id && e.active())
            e.finish(
                e.msg.get(
                    if (e.state == CallState.RINGING) R.string.msg_call_declined
                    else R.string.msg_call_ended
                ),
                true,
            )
        scope.launch { held.job?.cancel() }
    }

    private fun end(held: Held, cause: Int) {
        call = null
        // The phone's microphone is not left muted after the call.
        if (held.muted) mute(held, false)
        held.engine.audio.router(null)
        service.phoneCall(false)
        if (held.over) {
            held.job?.cancel()
            return
        }
        held.over = true
        held.send {
            disconnect(DisconnectCause(cause))
            held.job?.cancel()
        }
        // Also when Telecom never took the call.
        scope.launch {
            delay(END_MS)
            held.job?.cancel()
        }
    }

    /** Why the call ended, as Telecom names it; only a missed call gets the missed-call notice. */
    private fun cause(held: Held, e: Engine): Int {
        val missed = e.msg.get(R.string.msg_call_missed)
        val declined = e.msg.get(R.string.msg_call_declined)
        return when {
            held.incoming && !held.active ->
                when {
                    !e.endedLocally || e.detail == missed -> DisconnectCause.MISSED
                    e.detail == declined -> DisconnectCause.REJECTED
                    else -> DisconnectCause.LOCAL
                }
            e.endedLocally -> DisconnectCause.LOCAL
            else -> DisconnectCause.REMOTE
        }
    }

    /** Where the app wants the call to play; called by AudioPipe from any thread. */
    override fun route(where: Int) {
        scope.launch {
            val held = call ?: return@launch
            held.wanted = where
            applyRoute(held)
            reportRoute(held)
        }
    }

    /** Asks Telecom for the endpoint the app wants: for a call made here at once, else once taken. */
    private fun applyRoute(held: Held) {
        if (held.incoming && !held.active || held.wanted < 0) return
        val types =
            when (held.wanted) {
                AudioPipe.SPEAKER -> listOf(CallEndpointCompat.TYPE_SPEAKER)
                AudioPipe.HEADSET ->
                    listOf(CallEndpointCompat.TYPE_BLUETOOTH, CallEndpointCompat.TYPE_WIRED_HEADSET)
                // Off the loudspeaker the call stays where Telecom plays it, such as on a watch
                // that answered it, which the app does not see as a headset.
                else ->
                    if (held.endpoint.let { it != null && it.type != CallEndpointCompat.TYPE_SPEAKER })
                        return
                    else listOf(CallEndpointCompat.TYPE_EARPIECE)
            }
        val target =
            types.firstNotNullOfOrNull { type -> held.endpoints.firstOrNull { it.type == type } }
                ?: return
        val id = target.identifier.toString()
        if (held.endpoint?.identifier == target.identifier && held.asked == id) return
        held.asked = id
        held.askedAt = System.currentTimeMillis()
        held.send { requestEndpointChange(target) }
    }

    /**
     * A call moved to a watch, the car or a headset through Android, not by the app: the
     * loudspeaker goes off, as the app would otherwise take the call straight back, and the
     * microphone turns hands-free.
     */
    private fun movedOutside(held: Held, before: CallEndpointCompat?, endpoint: CallEndpointCompat) {
        if (!held.active || endpoint.type != CallEndpointCompat.TYPE_BLUETOOTH ||
            before?.identifier == endpoint.identifier ||
            held.asked == endpoint.identifier.toString() ||
            System.currentTimeMillis() - held.askedAt < ECHO_MS
        ) return
        if (held.wanted == AudioPipe.SPEAKER) held.wanted = -1
        held.engine.telecomRoute(endpoint.name.toString())
    }

    private fun reportRoute(held: Held) {
        held.engine.audio.routedTo(held.endpoint?.type == CallEndpointCompat.TYPE_EARPIECE)
    }

    private companion object {
        /** How long ending a call in Telecom may take before it is let go. */
        const val END_MS = 6_000L

        /** How long a mute report from Telecom after the app's own change counts as its echo. */
        const val ECHO_MS = 1_500L

        /** How Core-Telecom marks its account. */
        const val CORE_TELECOM_ACCOUNT = "isCoreTelecomAccount"
    }
}
