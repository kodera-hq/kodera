package io.kodera.android.calls

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import io.kodera.android.R
import io.kodera.android.client.AuthenticatedNativeCall
import io.kodera.android.client.NativeCallAudioFocus
import io.kodera.android.client.NativeCallCoordinator
import io.kodera.android.client.NativeCallPresenter
import io.kodera.android.client.NativeCallWakeData
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallSession
import io.kodera.android.client.VoiceFgsCameraResult
import io.kodera.android.client.VoiceSystemCallBridge
import io.kodera.android.domain.NativeRingPhase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Install only for a provisioned authenticated call session; never from untrusted intent extras. */
class NativeTelecomRuntime(private val context: Context, val coordinator: NativeCallCoordinator) : NativeCallPresenter {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    // Authority checks must not queue behind a blocked media connect or audio handoff.
    private val timeline = Executors.newSingleThreadScheduledExecutor()
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val account = PhoneAccountHandle(ComponentName(context, KoderaConnectionService::class.java), "native-calls")
    private var foreground: Service? = null
    private val connections = mutableMapOf<String, KoderaConnection>()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setOnAudioFocusChangeListener(::handleAudioFocusChange).build()

    internal fun handleAudioFocusChange(change: Int) {
        // Preserve native 1:1 call audio-focus revocation semantics unchanged.
        if (change == AudioManager.AUDIOFOCUS_LOSS) coordinator.revoke()
        else coordinator.audioSession(change == AudioManager.AUDIOFOCUS_GAIN)
    }
    private val audioFocus = NativeCallAudioFocus(
        request = { audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED },
        abandon = { audio.abandonAudioFocusRequest(focus) },
        communicationMode = { audio.mode = if (it) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL },
    )
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { work { coordinator.networkPathChanged() } }
    }
    private val expiry = object : Runnable {
        override fun run() { coordinator.tick(); if (current.get() === this@NativeTelecomRuntime) main.postDelayed(this, 1000) }
    }

    fun start() {
        check(context.checkSelfPermission(Manifest.permission.MANAGE_OWN_CALLS) == PackageManager.PERMISSION_GRANTED)
        check(current.compareAndSet(null, this))
        try {
            @Suppress("DEPRECATION")
            telecom.registerPhoneAccount(
                PhoneAccount.builder(account, context.getString(R.string.brand_name))
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .build()
            )
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.native_call_channel), NotificationManager.IMPORTANCE_HIGH)
            )
            coordinator.bind(this)
            connectivity.registerDefaultNetworkCallback(network)
            main.post(expiry)
            timeline.scheduleWithFixedDelay({ coordinator.pollCompanionTimeline() }, 0, 1, TimeUnit.SECONDS)
        } catch (failure: Exception) { stop(); throw failure }
    }

    fun stop() {
        if (!current.compareAndSet(this, null)) return
        coordinator.revoke()
        main.removeCallbacks(expiry)
        runCatching { connectivity.unregisterNetworkCallback(network) }
        audioFocus.release()
        telecom.unregisterPhoneAccount(account)
        worker.shutdownNow()
        timeline.shutdownNow()
    }

    /** Entry point for a provisioned messaging provider's high-priority data callback. No notification payload is accepted. */
    fun onFcmCallWake(data: Map<String, String>, highPriority: Boolean, hasNotification: Boolean = false) {
        if (current.get() !== this || !highPriority || hasNotification) return
        val wake = NativeCallWakeData.admit(data, System.currentTimeMillis() / 1000) ?: return
        // Cancellation bypasses the worker so it cannot queue behind a blocked authenticated lookup.
        if (wake.state == NativeRingPhase.RINGING) work { coordinator.receive(wake) } else coordinator.receive(wake)
    }

    override fun ringing(call: AuthenticatedNativeCall) = onMain {
        if (coordinator.phase(call.wake.callId) != NativeRingPhase.RINGING) return@onMain
        try {
            val extras = Bundle().apply { putString(CALL_ID, call.wake.callId) }
            telecom.addNewIncomingCall(account, extras)
        } catch (_: Exception) { coordinator.end(call.wake.callId) }
    }

    internal fun attach(id: String, connection: KoderaConnection): Boolean {
        if (coordinator.currentCall()?.wake?.callId != id || coordinator.phase(id) != NativeRingPhase.RINGING) return false
        connections[id] = connection
        return true
    }

    internal fun showIncoming(id: String) {
        if (coordinator.phase(id) != NativeRingPhase.RINGING) return
        notifications.notify(id.hashCode(), notification(id, incoming = true))
    }

    internal fun answer(id: String) = onMain {
        if (coordinator.currentCall()?.wake?.callId != id || coordinator.phase(id) != NativeRingPhase.RINGING) return@onMain
        try {
            context.startForegroundService(Intent(context, KoderaConnectionService::class.java).putExtra(CALL_ID, id))
        } catch (_: Exception) { coordinator.end(id) }
    }

    internal fun answerWithForeground(id: String, service: Service) {
        if (coordinator.currentCall()?.wake?.callId != id || coordinator.phase(id) != NativeRingPhase.RINGING) {
            KoderaConnectionService.releaseForegroundIfIdle(service)
            return
        }
        try {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            val notification = notification(id, incoming = false)
            if (Build.VERSION.SDK_INT >= 30) {
                service.startForeground(
                    id.hashCode(),
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                service.startForeground(id.hashCode(), notification)
            }
            foreground = service
            answerWithFocus(id)
        } catch (_: Exception) {
            coordinator.end(id)
            KoderaConnectionService.releaseForegroundIfIdle(service)
        }
    }

    private fun answerWithFocus(id: String) = work {
        val owner = coordinator.ownership(id) ?: return@work
        fun stillOwned() = current.get() === this && coordinator.ownsCall(id, owner)
        if (!stillOwned() || coordinator.phase(id) != NativeRingPhase.RINGING) return@work
        try {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            if (!audioFocus.acquire(id, ::stillOwned)) {
                if (stillOwned()) coordinator.end(id)
                return@work
            }
            if (!stillOwned()) return@work
            coordinator.answer(id, expectedOwner = owner, activateAudio = true)
        } catch (_: Exception) {
            if (stillOwned()) coordinator.end(id)
        } finally {
            if (!stillOwned()) audioFocus.release(id)
        }
    }

    internal fun hold(id: String) = work {
        if (coordinator.currentCall()?.wake?.callId == id) coordinator.audioSession(false)
    }

    internal fun unhold(id: String) = work {
        if (coordinator.currentCall()?.wake?.callId == id) coordinator.audioSession(true)
    }

    internal fun end(id: String, declined: Boolean) { coordinator.end(id, declined) }

    internal fun muted(id: String, muted: Boolean) = work {
        if (coordinator.currentCall()?.wake?.callId == id) coordinator.setMuted(muted)
    }

    @Suppress("DEPRECATION")
    fun route(id: String, route: Int) = onMain {
        if (route in setOf(CallAudioState.ROUTE_BLUETOOTH, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_EARPIECE)) {
            connections[id]?.setAudioRoute(route)
        }
    }

    override fun connected(callId: String) = onMain {
        connections[callId]?.setActive()
        notifications.notify(callId.hashCode(), notification(callId, incoming = false))
    }

    // Always enqueue: releasing focus must never take its lock while the coordinator state lock is held.
    override fun ended(callId: String, reason: NativeRingPhase) {
        main.post {
            val cause = when (reason) {
                NativeRingPhase.ANSWERED_ELSEWHERE -> DisconnectCause.ANSWERED_ELSEWHERE
                NativeRingPhase.DECLINED -> DisconnectCause.REJECTED
                NativeRingPhase.EXPIRED -> DisconnectCause.MISSED
                NativeRingPhase.REVOKED -> DisconnectCause.ERROR
                else -> DisconnectCause.REMOTE
            }
            connections.remove(callId)?.apply { setDisconnected(DisconnectCause(cause)); destroy() }
            notifications.cancel(callId.hashCode())
            audioFocus.release(callId)
            val fg = foreground
            foreground = null
            KoderaConnectionService.releaseForegroundIfIdle(fg)
        }
    }

    private fun notification(id: String, incoming: Boolean): Notification {
        val end = action(id, "end")
        val builder = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.kodera_monogram)
            .setContentTitle(context.getString(R.string.brand_name)).setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true)
        if (Build.VERSION.SDK_INT >= 31) {
            val person = Person.Builder().setName(context.getString(R.string.brand_name)).setImportant(true).build()
            builder.setStyle(
                if (incoming) Notification.CallStyle.forIncomingCall(person, end, action(id, "answer"))
                else Notification.CallStyle.forOngoingCall(person, end)
            )
        } else {
            if (incoming) builder.addAction(Notification.Action.Builder(null, context.getString(R.string.native_call_answer), action(id, "answer")).build())
            builder.addAction(Notification.Action.Builder(null, context.getString(R.string.native_call_end), end).build())
        }
        return builder.build()
    }

    private fun action(id: String, action: String): PendingIntent {
        val intent = Intent(context, NativeCallActionReceiver::class.java).setAction(action).putExtra(CALL_ID, id)
        return PendingIntent.getBroadcast(context, id.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun onMain(body: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) body() else main.post(body) }

    private fun work(body: () -> Unit) {
        if (worker.isShutdown) return
        try {
            // Operations own their failure fences; an obsolete failure cannot revoke a later call.
            worker.execute { if (current.get() === this) runCatching(body) }
        } catch (_: RejectedExecutionException) { /* Stop raced with queue submission. */ }
    }

    companion object {
        internal val current = AtomicReference<NativeTelecomRuntime?>()
        internal const val CALL_ID = "call_id"
        private const val CHANNEL = "native-calls"

        internal fun hasActiveCall(): Boolean = current.get()?.coordinator?.currentCall() != null
    }
}

/**
 * Outgoing-only Telecom + AudioFocus + R7 audio-routing bridge for Voice V1 room joins.
 *
 * Key invariants:
 * - F8 Zero Ringing: declares room joins via `TelecomManager.placeCall` -> `onCreateOutgoingConnection`
 *   (never `addNewIncomingCall`), and runs zero 1-second companion polling executors.
 * - Sole Telecom Hold Authority (P0 #2): while a Telecom connection exists, Telecom's `onHold` /
 *   `onUnhold` is the sole hold authority — `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` is ignored and
 *   audio-focus `GAIN` can never unhold a Telecom-held GSM call.
 * - Telecom Refusal (P1 #5): if `onCreateOutgoingConnectionFailed` fires, cancels/ends the voice
 *   join cleanly instead of leaving media running.
 * - R7 Audio Routing: while Telecom owns the connection, routes exclusively via Telecom
 *   (`requestCallEndpointChange` / `setAudioRoute`); falls back to `AudioManager` only when
 *   Telecom is unavailable.
 */
class VoiceRoomTelecomBridge internal constructor(
    context: Context,
    private val mainDispatcher: ((() -> Unit) -> Unit)? = null,
    private val foregroundStarter: ((Service, Int, Notification, Int) -> Unit)? = null,
    private val fgsAckTimeoutMs: Long = FGS_ACK_TIMEOUT_MS,
) : VoiceSystemCallBridge {

    constructor(context: Context) : this(context, null, null, FGS_ACK_TIMEOUT_MS)

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = java.util.concurrent.Executor { task ->
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }
    private val telecom: TelecomManager? = appContext.getSystemService(TelecomManager::class.java)
    private val audio: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val notifications: NotificationManager? = appContext.getSystemService(NotificationManager::class.java)
    private val account = PhoneAccountHandle(
        ComponentName(appContext, KoderaConnectionService::class.java),
        VOICE_ROOM_ACCOUNT_ID,
    )

    private data class ActiveVoiceCall(
        val callId: String,
        val channelName: String,
        val onHeld: () -> Unit,
        val onUnhold: () -> Unit,
        val onMuteFromSystem: (Boolean) -> Unit,
        val onRouteChanged: (VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit,
        val onEndedFromSystem: () -> Unit,
        val onFailedFromSystem: () -> Unit,
        var markedActive: Boolean = false,
        var telecomHeld: Boolean = false,
        var telecomRequested: Boolean = false,
        var videoActive: Boolean = false,
    )

    private val lock = Any()
    private var activeCall: ActiveVoiceCall? = null
    private var activeConnection: KoderaVoiceRoomConnection? = null
    private var foregroundService: Service? = null
    private var accountRegistered = false
    private val videoOpGeneration = AtomicLong(0L)
    @Volatile internal var lastForegroundServiceType: Int = 0
        private set

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setOnAudioFocusChangeListener { change -> handleVoiceFocusChange(change) }
        .build()

    /**
     * Audio focus listener:
     * - Ignores `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`.
     * - While a Telecom connection is attached (or Telecom holds the call), Telecom's `onHold` /
     *   `onUnhold` is the sole hold authority: focus `GAIN` never unholds a Telecom-held GSM call.
     */
    internal fun handleVoiceFocusChange(change: Int) {
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) return
        val active: ActiveVoiceCall
        val hasTelecomAuthority: Boolean
        val isTelecomHeld: Boolean
        synchronized(lock) {
            active = activeCall ?: return
            hasTelecomAuthority = activeConnection != null
            isTelecomHeld = active.telecomHeld
        }
        if (hasTelecomAuthority || isTelecomHeld) {
            // Telecom owns hold/unhold lifecycle when a Telecom Connection exists.
            return
        }
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> active.onHeld()
            AudioManager.AUDIOFOCUS_GAIN -> active.onUnhold()
        }
    }

    override fun startOutgoingVoiceRoomCall(
        callId: String,
        channelName: String,
        onHeld: () -> Unit,
        onUnhold: () -> Unit,
        onMuteFromSystem: (Boolean) -> Unit,
        onRouteChanged: (VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit,
        onEndedFromSystem: () -> Unit,
        onFailedFromSystem: () -> Unit,
    ) {
        current.set(this)
        val entry = ActiveVoiceCall(
            callId = callId,
            channelName = channelName,
            onHeld = onHeld,
            onUnhold = onUnhold,
            onMuteFromSystem = onMuteFromSystem,
            onRouteChanged = onRouteChanged,
            onEndedFromSystem = onEndedFromSystem,
            onFailedFromSystem = onFailedFromSystem,
        )
        videoOpGeneration.incrementAndGet()
        synchronized(lock) {
            activeCall = entry
            activeConnection = null
        }

        onMain {
            ensureNotificationChannel()
            acquireVoiceAudioFocus()

            val hasManageCalls = appContext.checkSelfPermission(Manifest.permission.MANAGE_OWN_CALLS) ==
                PackageManager.PERMISSION_GRANTED
            val telecomManager = telecom
            var placedWithTelecom = false
            if (hasManageCalls && telecomManager != null) {
                placedWithTelecom = runCatching {
                    registerPhoneAccountIfNeeded()
                    val callExtras = Bundle().apply {
                        putString(NativeTelecomRuntime.CALL_ID, callId)
                        putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
                    }
                    val placeExtras = Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
                        putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras)
                    }
                    val address = Uri.fromParts("tel", "kodera-voice", null)
                    telecomManager.placeCall(address, placeExtras)
                    true
                }.getOrDefault(false)
            }
            synchronized(lock) {
                if (activeCall?.callId == callId) {
                    activeCall?.telecomRequested = placedWithTelecom
                }
            }
            if (!placedWithTelecom) {
                // Fallback only when Telecom is unavailable: use AudioManager routing directly.
                val available = detectAvailableAudioRoutes()
                val preferred = VoiceCallSession.defaultPreferredRoute(available)
                applyAudioManagerRoute(preferred)
                onRouteChanged(preferred, available)
            }
            runCatching {
                val fgIntent = Intent(appContext, KoderaConnectionService::class.java)
                    .putExtra(NativeTelecomRuntime.CALL_ID, callId)
                    .putExtra(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
                appContext.startForegroundService(fgIntent)
            }
        }
    }

    override fun markVoiceRoomCallActive(callId: String) {
        onMain {
            val active: ActiveVoiceCall
            val connection: KoderaVoiceRoomConnection?
            synchronized(lock) {
                active = activeCall?.takeIf { it.callId == callId } ?: return@onMain
                active.markedActive = true
                connection = activeConnection
            }
            if (connection != null && !active.telecomHeld) {
                connection.setActive()
            }
            runCatching {
                notifications?.notify(callId.hashCode(), ongoingNotification(callId, active.channelName))
            }
        }
    }

    override fun setVoiceRoomAudioRoute(callId: String, route: VoiceAudioRoute) {
        onMain {
            val connection: KoderaVoiceRoomConnection?
            val telecomRequested: Boolean
            val onRouteChanged: ((VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit)
            synchronized(lock) {
                val entry = activeCall?.takeIf { it.callId == callId } ?: return@onMain
                connection = activeConnection
                telecomRequested = entry.telecomRequested
                onRouteChanged = entry.onRouteChanged
            }
            if (connection != null) {
                // Drive routing strictly through Telecom while a Telecom connection exists.
                // UI route updates only when Telecom accepts via onCallEndpointChanged/onCallAudioStateChanged.
                connection.applyRoute(route, mainExecutor)
            } else if (!telecomRequested) {
                if (applyAudioManagerRoute(route)) {
                    onRouteChanged(route, detectAvailableAudioRoutes())
                }
            }
        }
    }

    override fun setVoiceRoomVideoActive(callId: String, videoActive: Boolean): VoiceFgsCameraResult {
        val opGen = videoOpGeneration.incrementAndGet()
        val abandoned = AtomicBoolean(false)
        // Downgrades (videoActive == false) are never abandoned on timeout so camera FGS/Telecom
        // ownership can never remain stuck on after a delayed main-thread dispatch.
        return runOnMainAcknowledged(abandoned, cancellable = videoActive) {
            if (videoActive && (abandoned.get() || videoOpGeneration.get() != opGen)) {
                return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
            }
            val channelName: String
            val connection: KoderaVoiceRoomConnection?
            val service: Service?
            synchronized(lock) {
                val entry = activeCall?.takeIf { it.callId == callId }
                    ?: return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
                channelName = entry.channelName
                connection = activeConnection
                service = foregroundService
                if (!videoActive) {
                    entry.videoActive = false
                }
            }
            if (!videoActive) {
                connection?.applyVideoActive(false)
                return@runOnMainAcknowledged if (service != null) {
                    applyForegroundServiceTypes(service, callId, channelName, videoActive = false)
                } else {
                    VoiceFgsCameraResult.GRANTED
                }
            }

            val hasCamera = appContext.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasCamera) {
                return@runOnMainAcknowledged VoiceFgsCameraResult.DENIED
            }
            if (service == null) {
                return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
            }
            if (abandoned.get() || videoOpGeneration.get() != opGen) {
                return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
            }
            val result = applyForegroundServiceTypes(service, callId, channelName, videoActive = true)
            if (result != VoiceFgsCameraResult.GRANTED) {
                return@runOnMainAcknowledged result
            }
            if (abandoned.get() || videoOpGeneration.get() != opGen) {
                applyForegroundServiceTypes(service, callId, channelName, videoActive = false)
                return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
            }
            val stillActive = synchronized(lock) {
                val entry = activeCall?.takeIf { it.callId == callId } ?: return@synchronized false
                entry.videoActive = true
                true
            }
            if (!stillActive) {
                applyForegroundServiceTypes(service, callId, channelName, videoActive = false)
                return@runOnMainAcknowledged VoiceFgsCameraResult.UNAVAILABLE
            }
            connection?.applyVideoActive(true)
            VoiceFgsCameraResult.GRANTED
        }
    }

    override fun endVoiceRoomCall(callId: String) {
        videoOpGeneration.incrementAndGet()
        onMain {
            val conn: KoderaVoiceRoomConnection?
            val fg: Service?
            synchronized(lock) {
                if (activeCall?.callId != callId) return@onMain
                activeCall = null
                conn = activeConnection
                activeConnection = null
                fg = foregroundService
                foregroundService = null
            }
            lastForegroundServiceType = 0
            conn?.apply {
                setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                destroy()
            }
            runCatching { notifications?.cancel(callId.hashCode()) }
            releaseVoiceAudioFocus()
            KoderaConnectionService.releaseForegroundIfIdle(fg)
        }
    }

    internal fun isVoiceRoomVideoActive(callId: String): Boolean = synchronized(lock) {
        activeCall?.takeIf { it.callId == callId }?.videoActive == true
    }

    internal fun attachOutgoingConnection(callId: String, connection: KoderaVoiceRoomConnection): VoiceRoomAttachState {
        synchronized(lock) {
            val entry = activeCall?.takeIf { it.callId == callId } ?: return VoiceRoomAttachState.REJECTED
            activeConnection = connection
            return if (entry.markedActive) VoiceRoomAttachState.ALREADY_ACTIVE else VoiceRoomAttachState.DIALING
        }
    }

    /**
     * P1 #5: When Telecom refuses the outgoing call (`onCreateOutgoingConnectionFailed`),
     * cancel/end the voice join cleanly with an error banner instead of leaving media running.
     */
    internal fun onOutgoingConnectionFailed(callId: String) {
        val callback = synchronized(lock) {
            activeCall?.takeIf { it.callId == callId }?.onFailedFromSystem
        } ?: return
        endVoiceRoomCall(callId)
        callback.invoke()
    }

    internal fun attachForegroundService(callId: String, service: Service) {
        val active = synchronized(lock) { activeCall?.takeIf { it.callId == callId } }
        if (active == null) {
            // Ensure startForeground() was invoked before stopping to avoid ForegroundServiceDidNotStartInTimeException.
            startMinimalForeground(service, callId)
            KoderaConnectionService.releaseForegroundIfIdle(service)
            return
        }
        try {
            val attached = applyForegroundServiceTypes(service, callId, active.channelName, active.videoActive)
            if (attached == VoiceFgsCameraResult.GRANTED) {
                synchronized(lock) { foregroundService = service }
            } else {
                startMinimalForeground(service, callId)
                KoderaConnectionService.releaseForegroundIfIdle(service)
            }
        } catch (_: Exception) {
            startMinimalForeground(service, callId)
            KoderaConnectionService.releaseForegroundIfIdle(service)
        }
    }

    private fun applyForegroundServiceTypes(
        service: Service,
        callId: String,
        channelName: String,
        videoActive: Boolean,
    ): VoiceFgsCameraResult {
        ensureNotificationChannel()
        val notification = ongoingNotification(callId, channelName)
        return if (Build.VERSION.SDK_INT >= 30) {
            val hasMic = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val hasCamera = appContext.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (videoActive && !hasCamera) {
                return VoiceFgsCameraResult.DENIED
            }
            val types = computeForegroundServiceTypes(
                hasMicPermission = hasMic,
                hasCameraPermission = hasCamera,
                videoActive = videoActive,
            )
            try {
                if (foregroundStarter != null) {
                    foregroundStarter.invoke(service, callId.hashCode(), notification, types)
                } else {
                    service.startForeground(callId.hashCode(), notification, types)
                }
                lastForegroundServiceType = types
                VoiceFgsCameraResult.GRANTED
            } catch (_: SecurityException) {
                VoiceFgsCameraResult.DENIED
            } catch (_: Exception) {
                VoiceFgsCameraResult.UNAVAILABLE
            }
        } else {
            try {
                service.startForeground(callId.hashCode(), notification)
                VoiceFgsCameraResult.GRANTED
            } catch (_: SecurityException) {
                VoiceFgsCameraResult.DENIED
            } catch (_: Exception) {
                VoiceFgsCameraResult.UNAVAILABLE
            }
        }
    }

    internal fun onConnectionHold(callId: String) {
        val cb = synchronized(lock) {
            val entry = activeCall?.takeIf { it.callId == callId } ?: return
            entry.telecomHeld = true
            entry.onHeld
        }
        cb.invoke()
    }

    internal fun onConnectionUnhold(callId: String) {
        val cb = synchronized(lock) {
            val entry = activeCall?.takeIf { it.callId == callId } ?: return
            entry.telecomHeld = false
            entry.onUnhold
        }
        cb.invoke()
    }

    internal fun onConnectionMuted(callId: String, muted: Boolean) {
        synchronized(lock) { activeCall?.takeIf { it.callId == callId } }?.onMuteFromSystem?.invoke(muted)
    }

    internal fun onConnectionRouteChanged(
        callId: String,
        route: VoiceAudioRoute,
        available: Set<VoiceAudioRoute>,
    ) {
        synchronized(lock) { activeCall?.takeIf { it.callId == callId } }?.onRouteChanged?.invoke(route, available)
    }

    internal fun onConnectionEnded(callId: String) {
        val callback = synchronized(lock) { activeCall?.takeIf { it.callId == callId }?.onEndedFromSystem }
        endVoiceRoomCall(callId)
        callback?.invoke()
    }

    internal fun endFromNotification(callId: String): Boolean {
        val callback = synchronized(lock) { activeCall?.takeIf { it.callId == callId }?.onEndedFromSystem } ?: return false
        endVoiceRoomCall(callId)
        callback.invoke()
        return true
    }

    private fun registerPhoneAccountIfNeeded() {
        if (accountRegistered) return
        @Suppress("DEPRECATION")
        telecom?.registerPhoneAccount(
            PhoneAccount.builder(account, appContext.getString(R.string.brand_name))
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .build()
        )
        accountRegistered = true
    }

    private fun ensureNotificationChannel() {
        notifications?.createNotificationChannel(
            NotificationChannel(CHANNEL, appContext.getString(R.string.native_call_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun ongoingNotification(callId: String, channelName: String): Notification {
        val endIntent = Intent(appContext, NativeCallActionReceiver::class.java)
            .setAction("end")
            .putExtra(NativeTelecomRuntime.CALL_ID, callId)
        val endPending = PendingIntent.getBroadcast(
            appContext,
            callId.hashCode(),
            endIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = appContext.getString(R.string.brand_name) + " · " + channelName
        val builder = Notification.Builder(appContext, CHANNEL)
            .setSmallIcon(R.drawable.kodera_monogram)
            .setContentTitle(title)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 31) {
            val person = Person.Builder().setName(title).setImportant(true).build()
            builder.setStyle(Notification.CallStyle.forOngoingCall(person, endPending))
        } else {
            builder.addAction(
                Notification.Action.Builder(null, appContext.getString(R.string.native_call_end), endPending).build()
            )
        }
        return builder.build()
    }

    private fun acquireVoiceAudioFocus() {
        val mgr = audio ?: return
        runCatching {
            mgr.requestAudioFocus(focusRequest)
            mgr.mode = AudioManager.MODE_IN_COMMUNICATION
        }
    }

    private fun releaseVoiceAudioFocus() {
        val mgr = audio ?: return
        runCatching { mgr.abandonAudioFocusRequest(focusRequest) }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                mgr.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                mgr.isSpeakerphoneOn = false
            }
            mgr.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun detectAvailableAudioRoutes(): Set<VoiceAudioRoute> {
        val mgr = audio ?: return setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)
        val routes = LinkedHashSet<VoiceAudioRoute>()
        routes += VoiceAudioRoute.SPEAKER
        routes += VoiceAudioRoute.EARPIECE
        val devices = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { mgr.availableCommunicationDevices }.getOrDefault(emptyList())
        } else {
            runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        }
        for (device in devices) {
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
                -> routes += VoiceAudioRoute.BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                -> routes += VoiceAudioRoute.WIRED_HEADSET
            }
        }
        return routes
    }

    private fun applyAudioManagerRoute(route: VoiceAudioRoute): Boolean {
        val mgr = audio ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = mgr.availableCommunicationDevices
                val match = when (route) {
                    VoiceAudioRoute.BLUETOOTH -> devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                    VoiceAudioRoute.WIRED_HEADSET -> devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                    }
                    VoiceAudioRoute.EARPIECE -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                    VoiceAudioRoute.SPEAKER -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                }
                if (match != null) mgr.setCommunicationDevice(match) else false
            } else {
                when (route) {
                    VoiceAudioRoute.SPEAKER -> {
                        @Suppress("DEPRECATION")
                        mgr.isSpeakerphoneOn = true
                        true
                    }
                    VoiceAudioRoute.EARPIECE -> {
                        @Suppress("DEPRECATION")
                        mgr.isSpeakerphoneOn = false
                        true
                    }
                    VoiceAudioRoute.BLUETOOTH,
                    VoiceAudioRoute.WIRED_HEADSET,
                    -> false
                }
            }
        }.getOrDefault(false)
    }

    private fun onMain(body: () -> Unit) {
        if (mainDispatcher != null) {
            mainDispatcher.invoke(body)
        } else if (Looper.myLooper() == Looper.getMainLooper()) {
            body()
        } else {
            main.post(body)
        }
    }

    private fun runOnMainAcknowledged(
        abandoned: AtomicBoolean,
        cancellable: Boolean,
        body: () -> VoiceFgsCameraResult,
    ): VoiceFgsCameraResult {
        if (mainDispatcher == null && Looper.myLooper() == Looper.getMainLooper()) {
            return body()
        }
        val result = AtomicReference(VoiceFgsCameraResult.UNAVAILABLE)
        val latch = CountDownLatch(1)
        onMain {
            try {
                if (!cancellable || !abandoned.get()) {
                    result.set(body())
                }
            } finally {
                latch.countDown()
            }
        }
        val completed = runCatching { latch.await(fgsAckTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed) {
            if (cancellable) {
                abandoned.set(true)
            }
            return VoiceFgsCameraResult.UNAVAILABLE
        }
        return result.get()
    }

    companion object {
        internal val current = AtomicReference<VoiceRoomTelecomBridge?>()
        internal const val ACTION_PIP_TOGGLE_MUTE = "io.kodera.android.calls.PIP_TOGGLE_MUTE"
        internal const val ACTION_PIP_LEAVE = "io.kodera.android.calls.PIP_LEAVE"
        private const val FGS_ACK_TIMEOUT_MS = 2_000L
        private const val VOICE_ROOM_ACCOUNT_ID = "voice-rooms"
        private const val CHANNEL = "voice-room-calls"

        @Volatile internal var pipToggleMuteHandler: ((String) -> Unit)? = null
        @Volatile internal var pipLeaveHandler: ((String) -> Unit)? = null

        internal fun currentCallId(): String? = current.get()?.let { bridge ->
            synchronized(bridge.lock) { bridge.activeCall?.callId }
        }

        internal fun hasActiveCall(): Boolean = current.get()?.let { bridge ->
            synchronized(bridge.lock) { bridge.activeCall != null }
        } == true

        /**
         * Android 14+ (API 34+) FGS invariant:
         * - Initial call ownership uses `PHONE_CALL` (plus `MICROPHONE` only when `RECORD_AUDIO` is granted).
         * - `FOREGROUND_SERVICE_TYPE_CAMERA` is included ONLY when `videoActive == true` AND runtime
         *   `Manifest.permission.CAMERA` is actually granted; passing `CAMERA` without granted permission
         *   throws `SecurityException` on API 34+.
         */
        internal fun computeForegroundServiceTypes(
            hasMicPermission: Boolean,
            hasCameraPermission: Boolean,
            videoActive: Boolean,
        ): Int {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (hasMicPermission) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (videoActive && hasCameraPermission) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            return types
        }

        /**
         * Satisfies Android's `startForegroundService()` -> `startForeground()` contract even if
         * the voice call already ended before `KoderaConnectionService.onStartCommand` executed.
         */
        internal fun startMinimalForeground(service: Service, callId: String) {
            runCatching {
                val nm = service.getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, service.getString(R.string.native_call_channel), NotificationManager.IMPORTANCE_LOW)
                )
                val notification = Notification.Builder(service, CHANNEL)
                    .setSmallIcon(R.drawable.kodera_monogram)
                    .setContentTitle(service.getString(R.string.brand_name))
                    .setCategory(Notification.CATEGORY_CALL)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setOngoing(true)
                    .build()
                if (Build.VERSION.SDK_INT >= 30) {
                    service.startForeground(callId.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                } else {
                    service.startForeground(callId.hashCode(), notification)
                }
            }
        }
    }
}

/** Explicit immutable PendingIntents are the only external route to this non-exported receiver. */
class NativeCallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE -> {
                val expectedId = VoiceRoomTelecomBridge.currentCallId() ?: return
                val incomingId = intent.getStringExtra(NativeTelecomRuntime.CALL_ID) ?: return
                if (incomingId == expectedId) {
                    VoiceRoomTelecomBridge.pipToggleMuteHandler?.invoke(incomingId)
                }
                return
            }
            VoiceRoomTelecomBridge.ACTION_PIP_LEAVE -> {
                val expectedId = VoiceRoomTelecomBridge.currentCallId() ?: return
                val incomingId = intent.getStringExtra(NativeTelecomRuntime.CALL_ID) ?: return
                if (incomingId == expectedId) {
                    VoiceRoomTelecomBridge.pipLeaveHandler?.invoke(incomingId)
                }
                return
            }
        }
        val id = intent.getStringExtra(NativeTelecomRuntime.CALL_ID) ?: return
        if (intent.action == "end" && VoiceRoomTelecomBridge.current.get()?.endFromNotification(id) == true) {
            return
        }
        val runtime = NativeTelecomRuntime.current.get() ?: return
        when (intent.action) {
            "answer" -> runtime.answer(id)
            "end" -> runtime.end(id, runtime.coordinator.phase(id) == NativeRingPhase.RINGING)
        }
    }
}
