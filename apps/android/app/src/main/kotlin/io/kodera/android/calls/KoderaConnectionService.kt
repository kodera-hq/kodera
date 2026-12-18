package io.kodera.android.calls

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallSession
import java.util.concurrent.Executor

/** The platform binder permission protects this sole exported call service. */
class KoderaConnectionService : ConnectionService() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(NativeTelecomRuntime.CALL_ID)
        val isVoiceRoom = intent?.getBooleanExtra(EXTRA_VOICE_ROOM, false) == true
        if (isVoiceRoom) {
            // Android 9+/31+ contract: any Service started via startForegroundService MUST call
            // startForeground(...) BEFORE stopping, even if the call already ended before onStartCommand ran.
            VoiceRoomTelecomBridge.startMinimalForeground(this, id ?: "voice-room")
            val bridge = VoiceRoomTelecomBridge.current.get()
            if (bridge != null && id != null) {
                bridge.attachForegroundService(id, this)
            } else {
                releaseForegroundIfIdle(this)
            }
            return START_NOT_STICKY
        }
        val runtime = NativeTelecomRuntime.current.get()
        if (runtime != null && id != null) runtime.answerWithForeground(id, this) else releaseForegroundIfIdle(this)
        return START_NOT_STICKY
    }

    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest): Connection {
        val runtime = NativeTelecomRuntime.current.get()
        val id = request.extras?.getString(NativeTelecomRuntime.CALL_ID)
        if (runtime == null || id == null) return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        val connection = KoderaConnection(runtime, id)
        if (!runtime.attach(id, connection)) return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        connection.connectionProperties = Connection.PROPERTY_SELF_MANAGED
        connection.connectionCapabilities =
            Connection.CAPABILITY_HOLD or Connection.CAPABILITY_SUPPORT_HOLD or Connection.CAPABILITY_MUTE
        connection.audioModeIsVoip = true
        connection.setRinging()
        return connection
    }

    override fun onCreateIncomingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest) {
        request.extras?.getString(NativeTelecomRuntime.CALL_ID)?.let { NativeTelecomRuntime.current.get()?.end(it, false) }
    }

    /**
     * F8 Zero Ringing: voice room joins are declared as self-managed outgoing connections
     * (`STATE_DIALING` -> `STATE_ACTIVE`), never as ringing incoming calls.
     * If LiveKit already connected before Telecom attached, transitions directly to `STATE_ACTIVE`.
     */
    override fun onCreateOutgoingConnection(account: PhoneAccountHandle?, request: ConnectionRequest): Connection {
        val bridge = VoiceRoomTelecomBridge.current.get()
        val id = request.extras?.getString(NativeTelecomRuntime.CALL_ID)
        if (bridge == null || id == null) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        val connection = KoderaVoiceRoomConnection(bridge, id)
        val attachState = bridge.attachOutgoingConnection(id, connection)
        if (attachState == VoiceRoomAttachState.REJECTED) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        connection.connectionProperties = Connection.PROPERTY_SELF_MANAGED
        connection.connectionCapabilities =
            Connection.CAPABILITY_HOLD or Connection.CAPABILITY_SUPPORT_HOLD or Connection.CAPABILITY_MUTE
        connection.audioModeIsVoip = true
        connection.applyVideoActive(bridge.isVoiceRoomVideoActive(id))
        if (attachState == VoiceRoomAttachState.ALREADY_ACTIVE) {
            connection.setActive()
        } else {
            connection.setDialing()
        }
        return connection
    }

    override fun onCreateOutgoingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest) {
        request.extras?.getString(NativeTelecomRuntime.CALL_ID)?.let {
            VoiceRoomTelecomBridge.current.get()?.onOutgoingConnectionFailed(it)
        }
    }

    companion object {
        internal const val EXTRA_VOICE_ROOM = "voice_room"

        /**
         * Stops foreground ownership and the service only when BOTH native 1:1 calls AND voice
         * room connections are inactive.
         */
        internal fun releaseForegroundIfIdle(service: Service?) {
            if (service == null) return
            if (NativeTelecomRuntime.hasActiveCall() || VoiceRoomTelecomBridge.hasActiveCall()) return
            runCatching { service.stopForeground(Service.STOP_FOREGROUND_REMOVE) }
            runCatching { service.stopSelf() }
        }
    }
}

internal enum class VoiceRoomAttachState {
    REJECTED,
    DIALING,
    ALREADY_ACTIVE,
}

internal class KoderaConnection(
    private val runtime: NativeTelecomRuntime,
    private val id: String,
) : Connection() {
    override fun onShowIncomingCallUi() { runtime.showIncoming(id) }
    override fun onAnswer() { runtime.answer(id) }
    override fun onAnswer(videoState: Int) { onAnswer() }
    override fun onHold() {
        setOnHold()
        runtime.hold(id)
    }
    override fun onUnhold() {
        setActive()
        runtime.unhold(id)
    }
    override fun onReject() { runtime.end(id, true) }
    override fun onDisconnect() { runtime.end(id, false) }
    override fun onAbort() { runtime.end(id, false) }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Android API 34 in favour of onCallEndpointChanged")
    override fun onCallAudioStateChanged(state: CallAudioState) {
        runtime.muted(id, state.isMuted)
    }
}

/**
 * Self-managed outgoing Telecom connection for voice room calls:
 * - Zero ringing (`F8`): starts dialing (or active if already connected), never ringing.
 * - GSM hold (`CAPABILITY_HOLD | CAPABILITY_SUPPORT_HOLD`): holds/unholds without disconnecting.
 * - Mute privacy (P0 #1): never forwards `state.isMuted` from `onCallAudioStateChanged` (route
 *   changes cannot unmute a muted user), and only forwards an actual state change from
 *   `onMuteStateChanged`.
 * - Audio routing (`R7`): defaults to speakerphone unless wired headset or Bluetooth is connected,
 *   using API 34+ `CallEndpoint` or legacy `setAudioRoute` on API 26-33.
 */
internal class KoderaVoiceRoomConnection(
    private val bridge: VoiceRoomTelecomBridge,
    private val id: String,
) : Connection() {

    private var appliedInitialRoute = false
    private var availableEndpointsApi34: List<CallEndpoint> = emptyList()
    private var lastTelecomMuted: Boolean? = null

    override fun onHold() {
        setOnHold()
        bridge.onConnectionHold(id)
    }

    override fun onUnhold() {
        setActive()
        bridge.onConnectionUnhold(id)
    }

    override fun onDisconnect() {
        bridge.onConnectionEnded(id)
    }

    override fun onAbort() {
        bridge.onConnectionEnded(id)
    }

    override fun onMuteStateChanged(isMuted: Boolean) {
        val previous = lastTelecomMuted
        lastTelecomMuted = isMuted
        // Ignore an initial unmuted baseline (previous == null && !isMuted) so Telecom
        // attach never unmutes a user who muted during JOINING; forward any explicit mute
        // or subsequent state transition.
        if ((previous == null && isMuted) || (previous != null && previous != isMuted)) {
            bridge.onConnectionMuted(id, isMuted)
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Android API 34 in favour of onCallEndpointChanged")
    override fun onCallAudioStateChanged(state: CallAudioState) {
        // P0 #1: Never forward state.isMuted from route-change callbacks (would unmute a muted user).
        if (Build.VERSION.SDK_INT < 34) {
            val available = routesFromLegacyMask(state.supportedRouteMask)
            val current = routeFromLegacyInt(state.route)
            if (!appliedInitialRoute) {
                appliedInitialRoute = true
                val preferred = VoiceCallSession.defaultPreferredRoute(available)
                if (preferred != current) {
                    applyRoute(preferred, Executor { it.run() })
                }
            }
            bridge.onConnectionRouteChanged(id, current, available)
        }
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        if (Build.VERSION.SDK_INT >= 34) {
            availableEndpointsApi34 = availableEndpoints
            val available = availableEndpoints.mapNotNull(::routeFromEndpointType).toSet()
                .ifEmpty { setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE) }
            val current = currentCallEndpoint.let(::routeFromEndpointType) ?: VoiceAudioRoute.SPEAKER
            if (!appliedInitialRoute) {
                appliedInitialRoute = true
                val preferred = VoiceCallSession.defaultPreferredRoute(available)
                if (preferred != current) {
                    applyRoute(preferred, Executor { it.run() })
                }
            }
            bridge.onConnectionRouteChanged(id, current, available)
        }
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        if (Build.VERSION.SDK_INT >= 34) {
            val current = routeFromEndpointType(callEndpoint) ?: VoiceAudioRoute.SPEAKER
            val available = availableEndpointsApi34.mapNotNull(::routeFromEndpointType).toSet()
                .ifEmpty { setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE) }
            bridge.onConnectionRouteChanged(id, current, available)
        }
    }

    internal fun applyVideoActive(videoActive: Boolean) {
        setVideoState(
            if (videoActive) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
        )
    }

    internal fun applyRoute(route: VoiceAudioRoute, executor: Executor) {
        if (Build.VERSION.SDK_INT >= 34) {
            val targetType = endpointTypeForRoute(route)
            val endpoint = availableEndpointsApi34.firstOrNull { it.endpointType == targetType } ?: return
            requestCallEndpointChange(
                endpoint,
                executor,
                object : OutcomeReceiver<Void, CallEndpointException> {
                    override fun onResult(result: Void?) = Unit
                    override fun onError(error: CallEndpointException) = Unit
                },
            )
        } else {
            @Suppress("DEPRECATION")
            setAudioRoute(legacyRouteFor(route))
        }
    }

    companion object {
        internal fun routesFromLegacyMask(mask: Int): Set<VoiceAudioRoute> {
            val routes = LinkedHashSet<VoiceAudioRoute>()
            if ((mask and CallAudioState.ROUTE_BLUETOOTH) != 0) routes += VoiceAudioRoute.BLUETOOTH
            if ((mask and CallAudioState.ROUTE_WIRED_HEADSET) != 0) routes += VoiceAudioRoute.WIRED_HEADSET
            if ((mask and CallAudioState.ROUTE_SPEAKER) != 0) routes += VoiceAudioRoute.SPEAKER
            if ((mask and CallAudioState.ROUTE_EARPIECE) != 0) routes += VoiceAudioRoute.EARPIECE
            if (routes.isEmpty()) {
                routes += VoiceAudioRoute.SPEAKER
                routes += VoiceAudioRoute.EARPIECE
            }
            return routes
        }

        internal fun routeFromLegacyInt(route: Int): VoiceAudioRoute = when (route) {
            CallAudioState.ROUTE_BLUETOOTH -> VoiceAudioRoute.BLUETOOTH
            CallAudioState.ROUTE_WIRED_HEADSET -> VoiceAudioRoute.WIRED_HEADSET
            CallAudioState.ROUTE_EARPIECE -> VoiceAudioRoute.EARPIECE
            else -> VoiceAudioRoute.SPEAKER
        }

        internal fun legacyRouteFor(route: VoiceAudioRoute): Int = when (route) {
            VoiceAudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            VoiceAudioRoute.WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            VoiceAudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
            VoiceAudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
        }

        internal fun routeFromEndpointType(endpoint: CallEndpoint): VoiceAudioRoute? {
            if (Build.VERSION.SDK_INT < 34) return null
            return when (endpoint.endpointType) {
                CallEndpoint.TYPE_BLUETOOTH -> VoiceAudioRoute.BLUETOOTH
                CallEndpoint.TYPE_WIRED_HEADSET -> VoiceAudioRoute.WIRED_HEADSET
                CallEndpoint.TYPE_EARPIECE -> VoiceAudioRoute.EARPIECE
                CallEndpoint.TYPE_SPEAKER -> VoiceAudioRoute.SPEAKER
                else -> null
            }
        }

        internal fun endpointTypeForRoute(route: VoiceAudioRoute): Int = if (Build.VERSION.SDK_INT >= 34) {
            when (route) {
                VoiceAudioRoute.BLUETOOTH -> CallEndpoint.TYPE_BLUETOOTH
                VoiceAudioRoute.WIRED_HEADSET -> CallEndpoint.TYPE_WIRED_HEADSET
                VoiceAudioRoute.EARPIECE -> CallEndpoint.TYPE_EARPIECE
                VoiceAudioRoute.SPEAKER -> CallEndpoint.TYPE_SPEAKER
            }
        } else {
            0
        }
    }
}
