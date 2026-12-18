package io.kodera.android.client

import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToLong

enum class VoiceSessionPhase {
    IDLE,
    JOINING,
    CONNECTED,
    RECONNECTING,
    HELD,
    ENDED,
}

enum class VoiceAudioRoute {
    SPEAKER,
    EARPIECE,
    BLUETOOTH,
    WIRED_HEADSET,
}

data class VoiceParticipant(
    val userId: String,
    val displayName: String,
    val isLocal: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeaking: Boolean = false,
)

enum class VoiceCallProblem {
    UNAUTHENTICATED,
    FORBIDDEN,
    RATE_LIMITED,
    UNAVAILABLE,
    NETWORK,
    MALFORMED,
    CONFIDENTIAL_UNAVAILABLE,
    REMOVED,
    ROOM_CLOSED,
    ELSEWHERE,
    CONNECTION_LOST,
    MICROPHONE_DENIED,
    MICROPHONE_UNAVAILABLE,
}

data class VoiceCallTarget(
    val organisationId: String,
    val channelId: String,
    val channelName: String,
    val matrixRoomId: String,
    val isConfidential: Boolean = false,
)

enum class VoiceVideoSource {
    CAMERA,
    SCREEN_SHARE,
}

data class VoiceVideoFeed(
    val key: String,
    val userId: String,
    val source: VoiceVideoSource,
    val isLocal: Boolean,
    val isMirrored: Boolean = isLocal && source == VoiceVideoSource.CAMERA,
)

enum class VoiceCameraState {
    OFF,
    STARTING,
    ON,
}

enum class VoiceCameraFacing {
    FRONT,
    BACK,
}

enum class VoiceVideoProblem {
    CAMERA_DENIED,
    CAMERA_UNAVAILABLE,
    CAMERA_IN_USE,
}

class VoiceCameraException(
    val problem: VoiceVideoProblem,
    cause: Throwable? = null,
) : RuntimeException(problem.name, cause)

/** Acknowledged result of requesting or clearing camera foreground-service ownership. */
enum class VoiceFgsCameraResult {
    GRANTED,
    DENIED,
    UNAVAILABLE,
}

data class VoiceCallSnapshot(
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val target: VoiceCallTarget? = null,
    val callId: String? = null,
    val callGeneration: Long = 0L,
    val connectionEpoch: Long = 0L,
    val participants: List<VoiceParticipant> = emptyList(),
    val activeSpeakers: Set<String> = emptySet(),
    val isMuted: Boolean = false,
    val isListenOnly: Boolean = false,
    val audioRoute: VoiceAudioRoute = VoiceAudioRoute.SPEAKER,
    val availableRoutes: Set<VoiceAudioRoute> = setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE),
    val connectedAtEpochMs: Long? = null,
    val problem: VoiceCallProblem? = null,
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = VoiceCallSession.REJOIN_ATTEMPTS,
    val videos: List<VoiceVideoFeed> = emptyList(),
    val cameraState: VoiceCameraState = VoiceCameraState.OFF,
    val cameraFacing: VoiceCameraFacing = VoiceCameraFacing.FRONT,
    val videoProblem: VoiceVideoProblem? = null,
    val pinnedVideoKey: String? = null,
    /** Monotonic sequence assigned by [VoiceCallSession] so UI never applies stale snapshots. */
    val seq: Long = 0L,
) {
    val isActive: Boolean
        get() = phase == VoiceSessionPhase.JOINING ||
            phase == VoiceSessionPhase.CONNECTED ||
            phase == VoiceSessionPhase.RECONNECTING ||
            phase == VoiceSessionPhase.HELD

    val hasActiveRemoteVideo: Boolean
        get() = videos.any { !it.isLocal }

    val spotlightFeed: VoiceVideoFeed?
        get() = spotlightOf(videos, pinnedVideoKey)
}

/**
 * Canonical feed sort order matching Web `VideoStage.tsx`:
 * shared screens first -> remote cameras -> local camera last.
 */
fun sortVoiceVideoFeeds(feeds: List<VoiceVideoFeed>): List<VoiceVideoFeed> =
    feeds.sortedWith(
        compareBy<VoiceVideoFeed>(
            { feed ->
                when {
                    feed.source == VoiceVideoSource.SCREEN_SHARE && !feed.isLocal -> 0
                    feed.source == VoiceVideoSource.SCREEN_SHARE && feed.isLocal -> 1
                    feed.source == VoiceVideoSource.CAMERA && !feed.isLocal -> 2
                    else -> 3
                }
            },
            { it.key },
        )
    )

/**
 * Spotlight rule matching Web `VideoStage.tsx`:
 * pinned feed if still active, else first shared screen if any, else null (grid mode).
 */
fun spotlightOf(feeds: List<VoiceVideoFeed>, pinnedKey: String?): VoiceVideoFeed? {
    if (pinnedKey != null) {
        feeds.firstOrNull { it.key == pinnedKey }?.let { return it }
    }
    return feeds.firstOrNull { it.source == VoiceVideoSource.SCREEN_SHARE }
}

enum class VoiceMediaDisconnectReason {
    CLIENT_INITIATED,
    PARTICIPANT_REMOVED,
    ROOM_CLOSED,
    DUPLICATE_IDENTITY,
    CONNECTION_LOST,
}

/** Opaque per-connection result returned by [VoiceMediaEngine.connect]. */
data class VoiceMediaConnectResult(
    val handle: Any,
    val microphonePublished: Boolean,
)

interface VoiceMediaCallbacks {
    fun onParticipantsChanged(participants: List<VoiceParticipant>)
    fun onActiveSpeakersChanged(speakerUserIds: Set<String>)
    fun onPublishPermissionChanged(canPublish: Boolean)
    fun onVideoFeedsChanged(feeds: List<VoiceVideoFeed>) {}
    fun onVideoSubscriptionPolicyChanged() {}
    fun onReconnecting()
    fun onReconnected()
    fun onDisconnected(reason: VoiceMediaDisconnectReason)
}

/** Pure-Kotlin media engine contract implemented in `:app` over the LiveKit Android SDK. */
interface VoiceMediaEngine {
    /**
     * Connects to the validated [grant] with camera OFF and returns a connection handle plus whether
     * microphone publication succeeded. Must never persist or log [grant.token].
     */
    fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult

    /** Enables or disables microphone capture/publishing on [handle]. Returns true if the requested state succeeded. */
    fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean

    /** Pauses or resumes remote audio playback on [handle] (e.g. while held for an incoming GSM call). */
    fun setRemoteAudioPaused(handle: Any, paused: Boolean)

    /**
     * Enables or disables local camera capture/publishing on [handle].
     * Turning camera off MUST stop hardware capture immediately and return `true` ONLY when shutdown is verified.
     * May throw [VoiceCameraException] to report a specific [VoiceVideoProblem].
     */
    fun setCameraEnabled(
        handle: Any,
        enabled: Boolean,
        facing: VoiceCameraFacing = VoiceCameraFacing.FRONT,
    ): Boolean = !enabled

    /**
     * Switches the active local camera between front and back lenses on [handle].
     * Returns the confirmed active [VoiceCameraFacing] if switching succeeded, or `null` otherwise.
     */
    fun flipCamera(handle: Any): VoiceCameraFacing? = null

    /** Pauses or resumes remote video track subscriptions on [handle] (e.g. background without PiP). */
    fun setVideoSubscriptionsPaused(handle: Any, paused: Boolean) {}

    /**
     * Cleanly disconnects and releases only the specific connection identified by [handle].
     * A delayed disconnect for an older call must never affect a newer call's handle.
     */
    fun disconnect(handle: Any)
}

/** Supplies fresh short-lived room grants for each join and reconnect attempt. */
fun interface VoiceCallGrantProvider {
    fun fetchGrant(target: VoiceCallTarget): RoomAccessOutcome
}

/** Platform Telecom / audio routing bridge implemented in `:app`. */
interface VoiceSystemCallBridge {
    fun startOutgoingVoiceRoomCall(
        callId: String,
        channelName: String,
        onHeld: () -> Unit,
        onUnhold: () -> Unit,
        onMuteFromSystem: (Boolean) -> Unit,
        onRouteChanged: (VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit,
        onEndedFromSystem: () -> Unit,
        onFailedFromSystem: () -> Unit = onEndedFromSystem,
    )

    fun markVoiceRoomCallActive(callId: String)
    fun setVoiceRoomAudioRoute(callId: String, route: VoiceAudioRoute)
    fun setVoiceRoomVideoActive(callId: String, videoActive: Boolean): VoiceFgsCameraResult =
        VoiceFgsCameraResult.GRANTED
    fun endVoiceRoomCall(callId: String)

    companion object {
        val NoOp: VoiceSystemCallBridge = object : VoiceSystemCallBridge {
            override fun startOutgoingVoiceRoomCall(
                callId: String,
                channelName: String,
                onHeld: () -> Unit,
                onUnhold: () -> Unit,
                onMuteFromSystem: (Boolean) -> Unit,
                onRouteChanged: (VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit,
                onEndedFromSystem: () -> Unit,
                onFailedFromSystem: () -> Unit,
            ) = Unit

            override fun markVoiceRoomCallActive(callId: String) = Unit
            override fun setVoiceRoomAudioRoute(callId: String, route: VoiceAudioRoute) = Unit
            override fun endVoiceRoomCall(callId: String) = Unit
        }
    }
}

/**
 * Extracts the Matrix user ID from a LiveKit participant identity (`{matrix_user_id}|{device_id}`).
 * Mirrors `apps/web/src/features/espace/audio/call.ts:matrixUserOf`.
 */
fun matrixUserOf(identity: String): String? {
    val separator = identity.indexOf('|')
    val userId = if (separator == -1) identity else identity.substring(0, separator)
    return if (userId.startsWith("@") && userId.indexOf(':') > 1) userId else null
}

/**
 * App-owned voice call session state machine.
 *
 * Security & privacy invariants:
 * - Desired [localMuted] and [held] states are tracked independently of connection phase and
 *   reconciled on the serial media executor before reporting `CONNECTED` on BOTH initial connect
 *   and SDK reconnect (no unmuted/unpaused audio leak during join or reconnect).
 * - All media operations (`connect`, `disconnect`, `setMicrophoneEnabled`, `setRemoteAudioPaused`)
 *   execute on a dedicated single-thread serial [mediaExecutor] and are bound to a per-connection
 *   handle so delayed teardown of Call A can never disconnect Call B.
 * - Fail-closed on confidential channels (UI flag, live confidentiality updates, AND server
 *   `e2ee_required == true` -> [VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE]).
 * - Never persists room tokens; every join and bounded reconnect requests a fresh token.
 * - Stops reconnecting cleanly on 401, 403, `e2ee_required`, removal, room closure, or duplicate identity.
 */
class VoiceCallSession private constructor(
    private val grantProvider: VoiceCallGrantProvider,
    private val mediaEngine: VoiceMediaEngine,
    private val systemBridge: VoiceSystemCallBridge,
    private val grantExecutor: Executor,
    private val mediaExecutor: Executor,
    private val ownedMediaExecutor: ExecutorService?,
    private val ownedScheduler: ScheduledExecutorService?,
    private val scheduleDelay: (delayMs: Long, action: () -> Unit) -> AutoCloseable,
    private val clockEpochMs: () -> Long,
    private val randomUnit: () -> Double,
    private val callIdGenerator: () -> String,
) : AutoCloseable {

    constructor(
        grantProvider: VoiceCallGrantProvider,
        mediaEngine: VoiceMediaEngine,
        systemBridge: VoiceSystemCallBridge = VoiceSystemCallBridge.NoOp,
        workerExecutor: Executor = defaultGrantExecutor(),
        mediaExecutor: Executor? = null,
        scheduleDelay: ((delayMs: Long, action: () -> Unit) -> AutoCloseable)? = null,
        clockEpochMs: () -> Long = System::currentTimeMillis,
        randomUnit: () -> Double = Math::random,
        callIdGenerator: () -> String = { UUID.randomUUID().toString() },
    ) : this(
        grantProvider = grantProvider,
        mediaEngine = mediaEngine,
        systemBridge = systemBridge,
        grantExecutor = workerExecutor,
        mediaExecutor = mediaExecutor ?: defaultMediaExecutor(),
        ownedMediaExecutor = if (mediaExecutor == null) null else null,
        ownedScheduler = if (scheduleDelay == null) defaultScheduledExecutor() else null,
        scheduleDelay = scheduleDelay ?: { _, _ -> AutoCloseable {} },
        clockEpochMs = clockEpochMs,
        randomUnit = randomUnit,
        callIdGenerator = callIdGenerator,
    )

    // Secondary factory wiring owned executors cleanly for close() shutdown.
    private val managedMediaExecutor: ExecutorService? =
        if (mediaExecutor is ExecutorService && ownedMediaExecutor == null && isInternalMediaExecutor(mediaExecutor)) {
            mediaExecutor
        } else {
            ownedMediaExecutor
        }

    private val effectiveScheduleDelay: (Long, () -> Unit) -> AutoCloseable =
        if (ownedScheduler != null) {
            { delayMs, action ->
                val future: ScheduledFuture<*> = ownedScheduler.schedule(action, delayMs, TimeUnit.MILLISECONDS)
                AutoCloseable { future.cancel(false) }
            }
        } else {
            scheduleDelay
        }

    /**
     * Optional hook invoked synchronously whenever any call teardown starts (explicit leave, PiP
     * leave, Telecom `onDisconnect`, notification Hang Up, remote disconnect, or session end) with
     * the [CompletableFuture] that settles ONLY AFTER serial media teardown completes cleanly
     * (`true`) or fails/throws/rejects (`false`).
     */
    @Volatile var onTeardownStarted: ((java.util.concurrent.CompletableFuture<Boolean>) -> Unit)? = null

    private val lock = Any()
    private val observers = LinkedHashMap<Any, (VoiceCallSnapshot) -> Unit>()

    private var closed = false
    private var generation = 0L
    private var connectionEpoch = 0L
    private var snapshotSeq = 0L
    private var activeCallId: String? = null
    private var activeMediaHandle: Any? = null
    /** Generations whose `mediaEngine.connect()` is currently running on the serial media executor. */
    private val connectInFlightGenerations = HashSet<Long>()
    /** Stale-generation connects whose post-connect disconnect/camera-off failed (fail closed). */
    private val failedStaleConnectGenerations = HashSet<Long>()
    /** Non-terminal handle cleanups (reconnect / room switch) whose outcome must feed into subsequent hang-up teardown. */
    private val pendingHandleCleanups = ArrayList<java.util.concurrent.CompletableFuture<Boolean>>()
    /** In-flight terminal teardown futures so overlapping teardowns compose with them instead of completing early. */
    private val activeTerminalTeardowns = ArrayList<java.util.concurrent.CompletableFuture<Boolean>>()
    /** Latched if any non-terminal handle cleanup failed (camera-off false, disconnect threw, or executor rejected). */
    private var backgroundCleanupFailed = false

    private data class DepartingCall(
        val callId: String?,
        val handle: Any?,
        val trackedGenerations: Set<Long>,
        val hadInFlightConnect: Boolean,
        val priorCleanups: List<java.util.concurrent.CompletableFuture<Boolean>>,
        val priorBackgroundFailed: Boolean,
        val priorFailedStaleConnects: Boolean,
    ) {
        val needsMediaTeardown: Boolean
            get() = handle != null || hadInFlightConnect || priorCleanups.isNotEmpty() ||
                priorBackgroundFailed || priorFailedStaleConnects
    }

    /** Desired user mute choice, tracked independently of connection phase. */
    private var localMuted = false

    /** GSM/Telecom hold state, tracked independently of connection phase. */
    private var held = false

    /** Desired camera state; ALWAYS starts OFF in every call and is never carried across rooms. */
    private var desiredCameraOn = false
    private var desiredCameraFacing = VoiceCameraFacing.FRONT
    private var lastAppliedCameraOn = false
    private var cameraIntentGeneration = 0L

    /** Authoritative publish restriction for the active connection (grant baseline superseded by live SDK updates). */
    private var authoritativeListenOnly = false

    /** Whether remote video subscriptions are paused (e.g. backgrounded without PiP). */
    private var videoSubscriptionsPaused = false

    private var pendingReconnect: AutoCloseable? = null
    private var snapshot = VoiceCallSnapshot()

    fun snapshot(): VoiceCallSnapshot = synchronized(lock) { snapshot }

    fun observe(observer: (VoiceCallSnapshot) -> Unit): AutoCloseable {
        val key = Any()
        val current = synchronized(lock) {
            observers[key] = observer
            snapshot
        }
        runCatching { observer(current) }
        return AutoCloseable { synchronized(lock) { observers.remove(key) } }
    }

    /**
     * Joins [target]. If already active on the same channel, does nothing.
     * If active on another channel, cleanly leaves the previous channel first while preserving
     * [localMuted]. Refuses confidential channels fail-closed without requesting a token or connecting.
     *
     * Pass [initialMuted] = `true` and [initialProblem] = [VoiceCallProblem.MICROPHONE_DENIED]
     * when the member declined microphone permission (listen-only degraded join).
     */
    fun join(
        target: VoiceCallTarget,
        initialMuted: Boolean? = null,
        initialProblem: VoiceCallProblem? = null,
    ) {
        val prevCallId: String?
        val prevHandle: Any?
        val prevCleanup: java.util.concurrent.CompletableFuture<Boolean>?
        val newGen: Long
        val newCallId: String
        val startingMuted: Boolean
        synchronized(lock) {
            if (closed) return
            if (target.isConfidential) {
                if (snapshot.isActive) {
                    // Do not tear down an active ordinary call just because the user tapped a confidential channel.
                    return
                }
                publishLocked(
                    VoiceCallSnapshot(
                        phase = VoiceSessionPhase.ENDED,
                        target = target,
                        problem = VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE,
                    )
                )
                return
            }
            if (snapshot.isActive &&
                snapshot.target?.organisationId == target.organisationId &&
                snapshot.target?.channelId == target.channelId
            ) {
                return
            }
            cancelPendingReconnectLocked()
            prevCallId = activeCallId
            prevHandle = activeMediaHandle
            activeMediaHandle = null
            prevCleanup = if (prevHandle != null) registerPendingHandleCleanupLocked() else null
            generation += 1
            connectionEpoch += 1
            newGen = generation
            val newEpoch = connectionEpoch
            newCallId = callIdGenerator()
            activeCallId = newCallId
            held = false
            desiredCameraOn = false
            desiredCameraFacing = VoiceCameraFacing.FRONT
            lastAppliedCameraOn = false
            cameraIntentGeneration += 1
            authoritativeListenOnly = false
            if (initialMuted == true) {
                localMuted = true
            }
            startingMuted = localMuted
            publishLocked(
                VoiceCallSnapshot(
                    phase = VoiceSessionPhase.JOINING,
                    target = target,
                    callId = newCallId,
                    callGeneration = newGen,
                    connectionEpoch = newEpoch,
                    isMuted = startingMuted,
                    isListenOnly = false,
                    audioRoute = defaultPreferredRoute(snapshot.availableRoutes),
                    availableRoutes = snapshot.availableRoutes,
                    problem = initialProblem,
                    reconnectAttempt = 0,
                    videos = emptyList(),
                    cameraState = VoiceCameraState.OFF,
                    cameraFacing = VoiceCameraFacing.FRONT,
                    videoProblem = null,
                    pinnedVideoKey = null,
                )
            )
        }

        if (prevCallId != null) {
            runCatching { systemBridge.setVoiceRoomVideoActive(prevCallId, false) }
            runCatching { systemBridge.endVoiceRoomCall(prevCallId) }
        }
        if (prevHandle != null && prevCleanup != null) {
            runTrackedHandleCleanup(prevHandle, prevCleanup)
        }
        startSystemBridgeCall(newGen, newCallId, target)
        grantExecutor.execute {
            performGrantAndConnect(newGen, newCallId, target, isReconnect = false)
        }
    }

    fun setMuted(muted: Boolean) {
        val gen: Long
        val callId: String?
        val target: VoiceCallTarget?
        val handle: Any?
        val shouldApplyMedia: Boolean
        synchronized(lock) {
            if (closed || !snapshot.isActive) return
            if (snapshot.isListenOnly && !muted) return
            localMuted = muted
            gen = generation
            callId = activeCallId
            target = snapshot.target
            handle = activeMediaHandle
            shouldApplyMedia = handle != null && !held &&
                (snapshot.phase == VoiceSessionPhase.CONNECTED || snapshot.phase == VoiceSessionPhase.RECONNECTING)
            val effectiveMuted = snapshot.isListenOnly || held || localMuted
            publishLocked(snapshot.copy(isMuted = effectiveMuted))
        }
        if (shouldApplyMedia && handle != null && callId != null && target != null) {
            enqueueMedia {
                reconcileMediaState(
                    gen = gen,
                    callId = callId,
                    target = target,
                    handle = handle,
                    markTelecomActive = false,
                    promoteToConnected = false,
                )
            }
        }
    }

    fun toggleMute() {
        val currentlyMuted = synchronized(lock) { localMuted || snapshot.isMuted }
        setMuted(!currentlyMuted)
    }

    /** Call-scoped mute toggle used by Picture-in-Picture actions to fence stale intents and GSM hold. */
    fun toggleMuteForCall(callId: String) {
        val nextMuted = synchronized(lock) {
            if (closed || !snapshot.isActive || activeCallId != callId) return
            if (held || snapshot.phase == VoiceSessionPhase.HELD || authoritativeListenOnly || snapshot.isListenOnly) return
            !localMuted
        }
        setMuted(nextMuted)
    }

    /** Call-scoped leave used by Picture-in-Picture actions so stale intents cannot end a newer call. */
    fun leaveCall(callId: String) {
        leaveCallAsync(callId, onComplete = null)
    }

    /**
     * Call-scoped leave with completion callback matching [leaveAsync]. Returns `true` when [callId]
     * matched the active call and teardown was started (callback will be invoked); `false` when no
     * matching active call existed.
     */
    fun leaveCallAsync(callId: String, onComplete: ((Boolean) -> Unit)?): Boolean {
        val departing: DepartingCall
        val completion: java.util.concurrent.CompletableFuture<Boolean>?
        synchronized(lock) {
            if (closed || activeCallId != callId || (!snapshot.isActive && snapshot.phase != VoiceSessionPhase.ENDED)) {
                return false
            }
            departing = captureDepartingCallLocked(resetLocalMuted = true)
            completion = prepareTeardownAndPublishLocked(
                departing = departing,
                nextSnapshot = VoiceCallSnapshot(),
                publishSnapshot = true,
                onComplete = onComplete,
            )
        }
        executeTeardownAsync(departing, completion)
        return true
    }

    /**
     * Enables or disables local camera publishing for the current call.
     * Refuses fail-closed when [VoiceCallSnapshot.isListenOnly] is true or while held.
     * Turning camera off stops hardware capture immediately.
     */
    fun setCameraEnabled(enabled: Boolean) {
        setCameraEnabledInternal(
            enabled = enabled,
            expectedCallId = null,
            expectedGeneration = null,
            expectedEpoch = null,
        )
    }

    /** Call-generation and connection-epoch fenced camera toggle for async permission & lifecycle callbacks. */
    fun setCameraEnabledForCall(
        callId: String,
        callGeneration: Long,
        connectionEpoch: Long,
        enabled: Boolean,
    ) {
        setCameraEnabledInternal(
            enabled = enabled,
            expectedCallId = callId,
            expectedGeneration = callGeneration,
            expectedEpoch = connectionEpoch,
        )
    }

    private fun setCameraEnabledInternal(
        enabled: Boolean,
        expectedCallId: String?,
        expectedGeneration: Long?,
        expectedEpoch: Long?,
    ) {
        val gen: Long
        val callId: String?
        val target: VoiceCallTarget?
        val handle: Any?
        val shouldApplyMedia: Boolean
        synchronized(lock) {
            if (closed || !snapshot.isActive) return
            if (expectedCallId != null && activeCallId != expectedCallId) return
            if (expectedGeneration != null && generation != expectedGeneration) return
            if (expectedEpoch != null && this.connectionEpoch != expectedEpoch) return
            if (enabled && (authoritativeListenOnly || snapshot.isListenOnly || held)) return
            desiredCameraOn = enabled
            if (!enabled) {
                desiredCameraFacing = VoiceCameraFacing.FRONT
            }
            cameraIntentGeneration += 1
            gen = generation
            callId = activeCallId
            target = snapshot.target
            handle = activeMediaHandle
            val nextState = when {
                !enabled -> VoiceCameraState.OFF
                snapshot.cameraState == VoiceCameraState.ON -> VoiceCameraState.ON
                else -> VoiceCameraState.STARTING
            }
            val nextVideos = if (!enabled) {
                snapshot.videos.filterNot { it.isLocal && it.source == VoiceVideoSource.CAMERA }
            } else {
                snapshot.videos
            }
            val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> nextVideos.any { it.key == key } }
            publishLocked(
                snapshot.copy(
                    cameraState = nextState,
                    cameraFacing = if (!enabled) VoiceCameraFacing.FRONT else snapshot.cameraFacing,
                    videoProblem = null,
                    videos = nextVideos,
                    pinnedVideoKey = nextPinned,
                )
            )
            shouldApplyMedia = handle != null &&
                (snapshot.phase == VoiceSessionPhase.CONNECTED || snapshot.phase == VoiceSessionPhase.RECONNECTING)
        }
        if (shouldApplyMedia && handle != null && callId != null && target != null) {
            enqueueMedia {
                reconcileMediaState(
                    gen = gen,
                    callId = callId,
                    target = target,
                    handle = handle,
                    markTelecomActive = false,
                    promoteToConnected = false,
                )
            }
        }
    }

    fun toggleCamera() {
        val turnOn = synchronized(lock) { !desiredCameraOn && snapshot.cameraState == VoiceCameraState.OFF }
        setCameraEnabled(turnOn)
    }

    /** Surfaces a camera permission refusal banner and verifies hardware/FGS shutdown. */
    fun reportCameraPermissionDenied() {
        reportCameraPermissionDeniedInternal(
            expectedCallId = null,
            expectedGeneration = null,
            expectedEpoch = null,
        )
    }

    /** Call-generation and connection-epoch fenced permission refusal: ignores stale callbacks and verifies OFF state. */
    fun reportCameraPermissionDeniedForCall(
        callId: String,
        callGeneration: Long,
        connectionEpoch: Long,
    ) {
        reportCameraPermissionDeniedInternal(
            expectedCallId = callId,
            expectedGeneration = callGeneration,
            expectedEpoch = connectionEpoch,
        )
    }

    private fun reportCameraPermissionDeniedInternal(
        expectedCallId: String?,
        expectedGeneration: Long?,
        expectedEpoch: Long?,
    ) {
        val gen: Long
        val callId: String
        val target: VoiceCallTarget?
        val handle: Any?
        val needsMediaShutdown: Boolean
        synchronized(lock) {
            if (closed || !snapshot.isActive) return
            val currentCallId = activeCallId ?: return
            if (expectedCallId != null && currentCallId != expectedCallId) return
            if (expectedGeneration != null && generation != expectedGeneration) return
            if (expectedEpoch != null && this.connectionEpoch != expectedEpoch) return
            gen = generation
            callId = currentCallId
            desiredCameraOn = false
            desiredCameraFacing = VoiceCameraFacing.FRONT
            cameraIntentGeneration += 1
            target = snapshot.target
            handle = activeMediaHandle
            needsMediaShutdown = handle != null && (lastAppliedCameraOn || snapshot.cameraState != VoiceCameraState.OFF)
            val nextVideos = snapshot.videos.filterNot { it.isLocal && it.source == VoiceVideoSource.CAMERA }
            val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> nextVideos.any { it.key == key } }
            publishLocked(
                snapshot.copy(
                    cameraState = VoiceCameraState.OFF,
                    cameraFacing = VoiceCameraFacing.FRONT,
                    videoProblem = VoiceVideoProblem.CAMERA_DENIED,
                    videos = nextVideos,
                    pinnedVideoKey = nextPinned,
                )
            )
        }
        if (needsMediaShutdown && handle != null && target != null) {
            enqueueMedia {
                reconcileMediaState(
                    gen = gen,
                    callId = callId,
                    target = target,
                    handle = handle,
                    markTelecomActive = false,
                    promoteToConnected = false,
                )
            }
        } else {
            runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
        }
    }

    /**
     * Flips the active local camera between front and back lenses, updating facing and mirroring
     * ONLY after the media engine confirms the lens switch succeeded.
     */
    fun flipCamera() {
        val gen: Long
        val handle: Any?
        synchronized(lock) {
            if (closed || !snapshot.isActive || authoritativeListenOnly || snapshot.isListenOnly || held) return
            if (!desiredCameraOn || snapshot.cameraState != VoiceCameraState.ON) return
            gen = generation
            handle = activeMediaHandle
        }
        if (handle != null) {
            enqueueMedia {
                if (!isHandleStillActive(gen, handle)) return@enqueueMedia
                val confirmedFacing = runCatching { mediaEngine.flipCamera(handle) }.getOrNull() ?: return@enqueueMedia
                synchronized(lock) {
                    if (!closed && generation == gen && activeMediaHandle === handle &&
                        snapshot.isActive && desiredCameraOn && !held && !authoritativeListenOnly
                    ) {
                        desiredCameraFacing = confirmedFacing
                        val updatedVideos = snapshot.videos.map { feed ->
                            if (feed.isLocal && feed.source == VoiceVideoSource.CAMERA) {
                                feed.copy(isMirrored = confirmedFacing == VoiceCameraFacing.FRONT)
                            } else {
                                feed
                            }
                        }
                        publishLocked(snapshot.copy(cameraFacing = confirmedFacing, videos = updatedVideos))
                    }
                }
            }
        }
    }

    /** Pins or unpins a video feed in the spotlight stage. */
    fun setPinnedVideo(feedKey: String?) {
        synchronized(lock) {
            if (closed || !snapshot.isActive) return
            if (feedKey != null && snapshot.videos.none { it.key == feedKey }) return
            publishLocked(snapshot.copy(pinnedVideoKey = feedKey))
        }
    }

    /** Pauses or resumes remote video subscriptions (e.g. backgrounded without PiP or Data Saver change). */
    fun setVideoSubscriptionsPaused(paused: Boolean) {
        val gen: Long
        val handle: Any?
        synchronized(lock) {
            if (closed) return
            videoSubscriptionsPaused = paused
            gen = generation
            handle = activeMediaHandle
        }
        if (handle != null) {
            enqueueMedia {
                if (!isHandleStillActive(gen, handle)) return@enqueueMedia
                runCatching { mediaEngine.setVideoSubscriptionsPaused(handle, paused) }
            }
        }
    }

    /** Re-evaluates remote video subscriptions on the serial media executor (e.g. live Data Saver change). */
    fun refreshVideoSubscriptions() {
        val paused = synchronized(lock) {
            if (closed) return
            videoSubscriptionsPaused
        }
        setVideoSubscriptionsPaused(paused)
    }

    fun setAudioRoute(route: VoiceAudioRoute) {
        val callId = synchronized(lock) {
            if (closed || !snapshot.isActive) return
            activeCallId
        }
        if (callId != null) {
            // Do not optimistically overwrite snapshot.audioRoute before Telecom accepts;
            // onRouteChanged updates the displayed route once applied/accepted.
            runCatching { systemBridge.setVoiceRoomAudioRoute(callId, route) }
        }
    }

    /**
     * Transitions an active call (`JOINING`, `CONNECTED`, or `RECONNECTING`) into GSM
     * [VoiceSessionPhase.HELD] without disconnecting LiveKit.
     * If fired during `JOINING`, latches [held] so connect lands in `HELD` with mic off and
     * remote audio paused.
     */
    fun onHold() {
        val gen: Long
        val callId: String?
        val target: VoiceCallTarget?
        val handle: Any?
        synchronized(lock) {
            if (closed || !snapshot.isActive) return
            if (held && snapshot.phase == VoiceSessionPhase.HELD) return
            held = true
            desiredCameraOn = false
            desiredCameraFacing = VoiceCameraFacing.FRONT
            cameraIntentGeneration += 1
            gen = generation
            callId = activeCallId
            target = snapshot.target
            handle = activeMediaHandle
            val remainingVideos = snapshot.videos.filterNot { it.isLocal && it.source == VoiceVideoSource.CAMERA }
            val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> remainingVideos.any { it.key == key } }
            publishLocked(
                snapshot.copy(
                    phase = VoiceSessionPhase.HELD,
                    isMuted = true,
                    cameraState = VoiceCameraState.OFF,
                    cameraFacing = VoiceCameraFacing.FRONT,
                    videos = remainingVideos,
                    pinnedVideoKey = nextPinned,
                )
            )
        }
        if (handle != null && callId != null && target != null) {
            enqueueMedia {
                reconcileMediaState(
                    gen = gen,
                    callId = callId,
                    target = target,
                    handle = handle,
                    markTelecomActive = false,
                    promoteToConnected = false,
                )
            }
        }
    }

    /** Resumes a GSM-held call after the phone call ends. */
    fun onUnhold() {
        val gen: Long
        val callId: String?
        val target: VoiceCallTarget?
        val handle: Any?
        synchronized(lock) {
            if (closed || !held) return
            held = false
            gen = generation
            callId = activeCallId
            target = snapshot.target
            handle = activeMediaHandle
            if (!snapshot.isActive) return
            if (handle == null) {
                // Still connecting/reconnecting: return to JOINING/RECONNECTING so connect finishes unheld.
                val nextPhase = if (snapshot.reconnectAttempt > 0) VoiceSessionPhase.RECONNECTING else VoiceSessionPhase.JOINING
                publishLocked(snapshot.copy(phase = nextPhase, isMuted = snapshot.isListenOnly || localMuted))
                return
            }
            val effectiveMuted = snapshot.isListenOnly || localMuted
            publishLocked(snapshot.copy(phase = VoiceSessionPhase.CONNECTED, isMuted = effectiveMuted))
        }
        if (handle != null && callId != null && target != null) {
            enqueueMedia {
                reconcileMediaState(
                    gen = gen,
                    callId = callId,
                    target = target,
                    handle = handle,
                    markTelecomActive = false,
                    promoteToConnected = false,
                )
            }
        }
    }

    /**
     * Immediately disconnects an active voice call when its channel transitions to confidential
     * or quarantined live, surfacing [VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE].
     */
    fun disconnectForConfidentialBoundary(organisationId: String, channelId: String) {
        val departing: DepartingCall
        val completion: java.util.concurrent.CompletableFuture<Boolean>?
        synchronized(lock) {
            val currentTarget = snapshot.target
            if (!snapshot.isActive || currentTarget == null) return
            if (currentTarget.organisationId != organisationId || currentTarget.channelId != channelId) return
            departing = captureDepartingCallLocked(resetLocalMuted = false)
            completion = prepareTeardownAndPublishLocked(
                departing = departing,
                nextSnapshot = VoiceCallSnapshot(
                    phase = VoiceSessionPhase.ENDED,
                    target = currentTarget.copy(isConfidential = true),
                    problem = VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE,
                ),
                publishSnapshot = true,
                onComplete = null,
            )
        }
        executeTeardownAsync(departing, completion)
    }

    /** Clears an ended/error banner back to [VoiceSessionPhase.IDLE]. */
    fun dismissEndedState() {
        synchronized(lock) {
            if (snapshot.phase == VoiceSessionPhase.ENDED) {
                publishLocked(VoiceCallSnapshot())
            }
        }
    }

    /** Explicit member leave; disconnects cleanly and forgets mute choice. */
    fun leave() {
        leaveAsync(onComplete = null)
    }

    /**
     * Explicit member leave that invokes [onComplete] ONLY AFTER Telecom/FGS end AND serial
     * [mediaExecutor] camera shutdown + room disconnect have completed.
     * Returns `true` when a live/ended call was left (and [onComplete] will fire), `false` if already IDLE.
     */
    fun leaveAsync(onComplete: ((Boolean) -> Unit)?): Boolean {
        val departing: DepartingCall
        val completion: java.util.concurrent.CompletableFuture<Boolean>?
        synchronized(lock) {
            if (!snapshot.isActive && snapshot.phase != VoiceSessionPhase.ENDED) return false
            departing = captureDepartingCallLocked(resetLocalMuted = true)
            completion = prepareTeardownAndPublishLocked(
                departing = departing,
                nextSnapshot = VoiceCallSnapshot(),
                publishSnapshot = true,
                onComplete = onComplete,
            )
        }
        executeTeardownAsync(departing, completion)
        return true
    }

    /** Called on sign-out, workspace sign-out, organisation switch, or session expiry. */
    fun disconnectForSessionEnd() {
        disconnectForSessionEndAsync(onComplete = null)
    }

    /**
     * Tears down the active voice/video session and invokes [onComplete] ONLY AFTER Telecom/FGS
     * end AND serial [mediaExecutor] camera shutdown + room disconnect (including any in-flight
     * connect cleanup!) have completed.
     * Passes `true` when media teardown completed cleanly, or `false` (fail closed) on error or rejection.
     */
    fun disconnectForSessionEndAsync(onComplete: ((Boolean) -> Unit)?) {
        val departing: DepartingCall
        val completion: java.util.concurrent.CompletableFuture<Boolean>?
        synchronized(lock) {
            departing = captureDepartingCallLocked(resetLocalMuted = true)
            completion = prepareTeardownAndPublishLocked(
                departing = departing,
                nextSnapshot = VoiceCallSnapshot(),
                publishSnapshot = snapshot.phase != VoiceSessionPhase.IDLE,
                onComplete = onComplete,
            )
        }
        executeTeardownAsync(departing, completion)
    }

    override fun close() {
        val prevCallId: String?
        val prevHandle: Any?
        synchronized(lock) {
            if (closed) return
            closed = true
            cancelPendingReconnectLocked()
            generation += 1
            localMuted = false
            held = false
            desiredCameraOn = false
            desiredCameraFacing = VoiceCameraFacing.FRONT
            lastAppliedCameraOn = false
            videoSubscriptionsPaused = false
            prevCallId = activeCallId
            prevHandle = activeMediaHandle
            activeCallId = null
            activeMediaHandle = null
            publishLocked(VoiceCallSnapshot())
            observers.clear()
        }
        if (prevCallId != null) {
            runCatching { systemBridge.setVoiceRoomVideoActive(prevCallId, false) }
            runCatching { systemBridge.endVoiceRoomCall(prevCallId) }
        }
        if (prevHandle != null) {
            runCatching {
                mediaExecutor.execute {
                    runCatching { mediaEngine.setCameraEnabled(prevHandle, false, VoiceCameraFacing.FRONT) }
                    runCatching { mediaEngine.disconnect(prevHandle) }
                }
            }.onFailure {
                runCatching { mediaEngine.setCameraEnabled(prevHandle, false, VoiceCameraFacing.FRONT) }
                runCatching { mediaEngine.disconnect(prevHandle) }
            }
        }
        ownedScheduler?.shutdownNow()
        managedMediaExecutor?.shutdown()
    }

    private fun startSystemBridgeCall(gen: Long, callId: String, target: VoiceCallTarget) {
        runCatching {
            systemBridge.startOutgoingVoiceRoomCall(
                callId = callId,
                channelName = target.channelName,
                onHeld = {
                    if (isCurrentGeneration(gen)) onHold()
                },
                onUnhold = {
                    if (isCurrentGeneration(gen)) onUnhold()
                },
                onMuteFromSystem = { muted ->
                    if (isCurrentGeneration(gen)) setMuted(muted)
                },
                onRouteChanged = { route, available ->
                    synchronized(lock) {
                        if (!closed && generation == gen && snapshot.isActive) {
                            publishLocked(snapshot.copy(audioRoute = route, availableRoutes = available))
                        }
                    }
                },
                onEndedFromSystem = {
                    if (isCurrentGeneration(gen)) leave()
                },
                onFailedFromSystem = {
                    if (isCurrentGeneration(gen)) {
                        endWithProblem(gen, callId, target, VoiceCallProblem.UNAVAILABLE)
                    }
                },
            )
        }
    }

    private fun performGrantAndConnect(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        isReconnect: Boolean,
    ) {
        if (!isCurrentGeneration(gen)) return

        val outcome = try {
            grantProvider.fetchGrant(target)
        } catch (_: Exception) {
            RoomAccessOutcome.Failed(RoomAccessFailure.Network)
        }
        if (!isCurrentGeneration(gen)) return

        when (outcome) {
            is RoomAccessOutcome.Failed -> {
                handleGrantFailure(gen, callId, target, outcome.failure, isReconnect)
            }
            is RoomAccessOutcome.Granted -> {
                val grant = outcome.grant
                if (grant.e2eeRequired) {
                    endWithProblem(gen, callId, target, VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE)
                    return
                }
                enqueueMedia {
                    performMediaConnectOnSerialExecutor(gen, callId, target, grant, isReconnect)
                }
            }
        }
    }

    private fun performMediaConnectOnSerialExecutor(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        grant: RoomGrant,
        isReconnect: Boolean,
    ) {
        synchronized(lock) {
            if (closed || generation != gen) return
        }

        val handleBox = arrayOfNulls<Any>(1)
        val callbacks = object : VoiceMediaCallbacks {
            override fun onParticipantsChanged(participants: List<VoiceParticipant>) {
                synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    val speakers = snapshot.activeSpeakers
                    val merged = participants.map { p ->
                        p.copy(isSpeaking = p.userId in speakers || p.isSpeaking)
                    }
                    publishLocked(snapshot.copy(participants = merged))
                }
            }

            override fun onActiveSpeakersChanged(speakerUserIds: Set<String>) {
                synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    val updated = snapshot.participants.map { p ->
                        p.copy(isSpeaking = p.userId in speakerUserIds)
                    }
                    publishLocked(snapshot.copy(activeSpeakers = speakerUserIds, participants = updated))
                }
            }

            override fun onPublishPermissionChanged(canPublish: Boolean) {
                val handle = synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    val listenOnly = !canPublish
                    authoritativeListenOnly = listenOnly
                    if (listenOnly) {
                        desiredCameraOn = false
                        desiredCameraFacing = VoiceCameraFacing.FRONT
                        cameraIntentGeneration += 1
                    }
                    val nextVideos = if (listenOnly) {
                        snapshot.videos.filterNot { it.isLocal }
                    } else {
                        snapshot.videos
                    }
                    val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> nextVideos.any { it.key == key } }
                    publishLocked(
                        snapshot.copy(
                            isListenOnly = listenOnly,
                            isMuted = if (listenOnly) true else (held || localMuted),
                            cameraState = if (listenOnly) VoiceCameraState.OFF else snapshot.cameraState,
                            cameraFacing = if (listenOnly) VoiceCameraFacing.FRONT else snapshot.cameraFacing,
                            videos = nextVideos,
                            pinnedVideoKey = nextPinned,
                        )
                    )
                    activeMediaHandle
                }
                if (!canPublish && handle != null) {
                    enqueueMedia {
                        reconcileMediaState(
                            gen = gen,
                            callId = callId,
                            target = target,
                            handle = handle,
                            markTelecomActive = false,
                            promoteToConnected = false,
                        )
                    }
                }
            }

            override fun onVideoFeedsChanged(feeds: List<VoiceVideoFeed>) {
                synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    // Fence late callbacks from a replaced/previous connection handle.
                    val ownerHandle = handleBox[0]
                    if (ownerHandle != null && activeMediaHandle !== ownerHandle) return
                    val allowLocalCamera = desiredCameraOn &&
                        (lastAppliedCameraOn || snapshot.cameraState == VoiceCameraState.STARTING) &&
                        !held && !authoritativeListenOnly && !snapshot.isListenOnly
                    val filtered = if (allowLocalCamera) {
                        feeds
                    } else {
                        feeds.filterNot { it.isLocal && it.source == VoiceVideoSource.CAMERA }
                    }
                    val sorted = sortVoiceVideoFeeds(filtered)
                    val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> sorted.any { it.key == key } }
                    publishLocked(snapshot.copy(videos = sorted, pinnedVideoKey = nextPinned))
                }
            }

            override fun onVideoSubscriptionPolicyChanged() {
                if (isCurrentGeneration(gen)) {
                    refreshVideoSubscriptions()
                }
            }

            override fun onReconnecting() {
                synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    if (!held) {
                        publishLocked(snapshot.copy(phase = VoiceSessionPhase.RECONNECTING))
                    }
                }
            }

            override fun onReconnected() {
                val handle = synchronized(lock) {
                    if (closed || generation != gen || !snapshot.isActive) return
                    activeMediaHandle ?: handleBox[0]
                } ?: return
                // P0 #1 & #2: Reconcile desired mute & hold state on serial media thread BEFORE
                // transitioning to CONNECTED so muted/held audio can never leak on reconnect!
                enqueueMedia {
                    reconcileMediaState(
                        gen = gen,
                        callId = callId,
                        target = target,
                        handle = handle,
                        markTelecomActive = false,
                        promoteToConnected = true,
                    )
                }
            }

            override fun onDisconnected(reason: VoiceMediaDisconnectReason) {
                // Keep the handle reference so handleMediaDisconnected releases engine resources
                // before clearing activeMediaHandle.
                val disconnectedHandle = handleBox[0]
                handleMediaDisconnected(gen, callId, target, reason, disconnectedHandle)
            }
        }

        // Initialize authoritative publish rights from the grant BEFORE connect() so live SDK
        // permission revocations delivered during connect() supersede the grant and are never overwritten.
        synchronized(lock) {
            if (closed || generation != gen || !snapshot.isActive) return
            connectInFlightGenerations += gen
            authoritativeListenOnly = grant.listenOnly
            if (grant.listenOnly) {
                desiredCameraOn = false
                cameraIntentGeneration += 1
            }
            if (snapshot.isListenOnly != grant.listenOnly) {
                publishLocked(
                    snapshot.copy(
                        isListenOnly = grant.listenOnly,
                        isMuted = if (grant.listenOnly) true else snapshot.isMuted,
                        cameraState = if (grant.listenOnly) VoiceCameraState.OFF else snapshot.cameraState,
                    )
                )
            }
        }

        // P0 #1 & #2: Always connect with publishMicrophone = false; never capture mic audio
        // before state reconciliation runs on the serial media executor.
        val handle = try {
            val connectResult = try {
                mediaEngine.connect(grant, publishMicrophone = false, callbacks = callbacks)
            } catch (_: Exception) {
                synchronized(lock) { connectInFlightGenerations -= gen }
                if (!isCurrentGeneration(gen)) return
                if (isReconnect) {
                    scheduleReconnectOrGiveUp(gen, callId, target, VoiceCallProblem.CONNECTION_LOST, null)
                } else {
                    endWithProblem(gen, callId, target, VoiceCallProblem.CONNECTION_LOST, null)
                }
                return
            }

            val createdHandle = connectResult.handle
            handleBox[0] = createdHandle

            // Check if user left, switched rooms, or a terminal remote disconnect (REMOVED/ROOM_CLOSED/ELSEWHERE)
            // incremented generation WHILE connect() was running!
            val accepted = synchronized(lock) {
                if (closed || generation != gen || !snapshot.isActive) {
                    false
                } else {
                    connectionEpoch += 1
                    activeMediaHandle = createdHandle
                    publishLocked(snapshot.copy(connectionEpoch = connectionEpoch))
                    true
                }
            }
            if (!accepted) {
                val disconnectedCleanly = try {
                    val cameraOffOk = try {
                        mediaEngine.setCameraEnabled(createdHandle, false, VoiceCameraFacing.FRONT)
                    } catch (_: Throwable) {
                        false
                    }
                    mediaEngine.disconnect(createdHandle)
                    cameraOffOk
                } catch (_: Throwable) {
                    false
                }
                if (!disconnectedCleanly) {
                    synchronized(lock) { failedStaleConnectGenerations += gen }
                }
                return
            }
            createdHandle
        } finally {
            synchronized(lock) { connectInFlightGenerations -= gen }
        }

        reconcileMediaState(
            gen = gen,
            callId = callId,
            target = target,
            handle = handle,
            markTelecomActive = true,
            promoteToConnected = true,
        )
    }

    /**
     * Reconciles hardware microphone, camera, and remote audio/video state on the serial media
     * executor until the applied state matches desired intent under [lock].
     *
     * Privacy invariants:
     * - Camera shutdown executes FIRST (before subscription/microphone work) and fails closed by
     *   disconnecting [handle] if capture stop cannot be verified.
     * - Before promoting FGS camera ownership AND immediately before calling `setCameraEnabled(true)`,
     *   intent, generation, hold, and listen-only state are revalidated under [lock].
     * - Camera capture starts ONLY after acknowledged FGS promotion returns [VoiceFgsCameraResult.GRANTED].
     */
    private data class DesiredMediaState(
        val held: Boolean,
        val localMuted: Boolean,
        val listenOnly: Boolean,
        val cameraOn: Boolean,
        val cameraFacing: VoiceCameraFacing,
        val cameraIntentGen: Long,
        val videoSubscriptionsPaused: Boolean,
        val currentlyAppliedCameraOn: Boolean,
        val shouldEnsureCameraOff: Boolean,
    )

    private fun isCameraStartStillValidLocked(
        gen: Long,
        handle: Any,
        expectedIntentGen: Long,
    ): Boolean = !closed &&
        generation == gen &&
        activeMediaHandle === handle &&
        snapshot.isActive &&
        !held &&
        !authoritativeListenOnly &&
        !snapshot.isListenOnly &&
        desiredCameraOn &&
        cameraIntentGeneration == expectedIntentGen

    private fun reconcileMediaState(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        handle: Any,
        markTelecomActive: Boolean,
        promoteToConnected: Boolean,
    ) {
        var iterations = 0
        while (iterations < MAX_RECONCILE_ITERATIONS) {
            iterations += 1
            val desired = synchronized(lock) {
                if (closed || generation != gen || activeMediaHandle !== handle || !snapshot.isActive) {
                    null
                } else {
                    val listenOnly = authoritativeListenOnly || snapshot.isListenOnly
                    if (listenOnly) {
                        desiredCameraOn = false
                    }
                    DesiredMediaState(
                        held = held,
                        localMuted = localMuted,
                        listenOnly = listenOnly,
                        cameraOn = desiredCameraOn,
                        cameraFacing = desiredCameraFacing,
                        cameraIntentGen = cameraIntentGeneration,
                        videoSubscriptionsPaused = videoSubscriptionsPaused,
                        currentlyAppliedCameraOn = lastAppliedCameraOn,
                        shouldEnsureCameraOff = lastAppliedCameraOn || snapshot.cameraState != VoiceCameraState.OFF,
                    )
                }
            }
            if (desired == null) {
                runCatching { mediaEngine.setCameraEnabled(handle, false, VoiceCameraFacing.FRONT) }
                runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                if (markTelecomActive) {
                    runCatching { mediaEngine.disconnect(handle) }
                }
                return
            }

            val wantHeld = desired.held
            val wantLocalMuted = desired.localMuted
            val listenOnly = desired.listenOnly
            val wantMic = !wantHeld && !wantLocalMuted && !listenOnly
            val wantCamera = !wantHeld && !listenOnly && desired.cameraOn
            val wantCameraFacing = desired.cameraFacing
            var micActuallyEnabled = false
            var micProblem: VoiceCallProblem? = null
            // P0-01 (r3): Preserve currently applied camera state until verified shutdown!
            var cameraActuallyOn = desired.currentlyAppliedCameraOn
            var cameraProblem: VoiceVideoProblem? = null
            var cameraStartAbortedMidFlight = false

            // 1. Prioritize verified camera shutdown BEFORE subscription and microphone work.
            if (!wantCamera && desired.shouldEnsureCameraOff) {
                val cameraOff = runCatching {
                    mediaEngine.setCameraEnabled(handle, false, wantCameraFacing)
                }.getOrDefault(false)
                runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                if (!cameraOff) {
                    failClosedCameraDisableFailed(gen, callId, target, handle)
                    return
                }
                cameraActuallyOn = false
                synchronized(lock) {
                    if (generation == gen && activeMediaHandle === handle) {
                        lastAppliedCameraOn = false
                        desiredCameraFacing = VoiceCameraFacing.FRONT
                    }
                }
            }

            // 2. Reconcile remote video subscriptions and microphone / remote audio state.
            runCatching { mediaEngine.setVideoSubscriptionsPaused(handle, desired.videoSubscriptionsPaused) }

            if (wantHeld) {
                val micOff = runCatching { mediaEngine.setMicrophoneEnabled(handle, false) }.getOrDefault(false)
                if (!micOff) {
                    failClosedMediaDisableFailed(gen, callId, target, handle)
                    return
                }
                runCatching { mediaEngine.setRemoteAudioPaused(handle, true) }
                micActuallyEnabled = false
            } else {
                runCatching { mediaEngine.setRemoteAudioPaused(handle, false) }
                if (!wantMic) {
                    val micOff = runCatching { mediaEngine.setMicrophoneEnabled(handle, false) }.getOrDefault(false)
                    if (!micOff) {
                        failClosedMediaDisableFailed(gen, callId, target, handle)
                        return
                    }
                    micActuallyEnabled = false
                } else {
                    val published = runCatching { mediaEngine.setMicrophoneEnabled(handle, true) }.getOrDefault(false)
                    micActuallyEnabled = published
                    if (!published) {
                        micProblem = VoiceCallProblem.MICROPHONE_UNAVAILABLE
                    }
                }
            }

            // 3. Revalidate camera intent BEFORE FGS promotion and again BEFORE hardware capture!
            if (wantCamera) {
                val stillValid = synchronized(lock) {
                    isCameraStartStillValidLocked(gen, handle, desired.cameraIntentGen)
                }
                if (cameraActuallyOn) {
                    // Camera is ALREADY active: never re-promote FGS or re-call setCameraEnabled(true)
                    // on unrelated mic/mute reconciliation; if intent became invalid mid-flight,
                    // execute verified shutdown right now!
                    if (!stillValid) {
                        val cameraOff = runCatching {
                            mediaEngine.setCameraEnabled(handle, false, wantCameraFacing)
                        }.getOrDefault(false)
                        runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                        if (!cameraOff) {
                            failClosedCameraDisableFailed(gen, callId, target, handle)
                            return
                        }
                        cameraActuallyOn = false
                        synchronized(lock) {
                            if (generation == gen && activeMediaHandle === handle) {
                                lastAppliedCameraOn = false
                                desiredCameraFacing = VoiceCameraFacing.FRONT
                            }
                        }
                        cameraStartAbortedMidFlight = true
                    }
                } else if (!stillValid) {
                    cameraStartAbortedMidFlight = true
                } else {
                    val fgsResult = runCatching {
                        systemBridge.setVoiceRoomVideoActive(callId, true)
                    }.getOrDefault(VoiceFgsCameraResult.UNAVAILABLE)
                    when (fgsResult) {
                        VoiceFgsCameraResult.DENIED -> {
                            runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                            cameraActuallyOn = false
                            cameraProblem = VoiceVideoProblem.CAMERA_DENIED
                        }
                        VoiceFgsCameraResult.UNAVAILABLE -> {
                            runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                            cameraActuallyOn = false
                            cameraProblem = VoiceVideoProblem.CAMERA_UNAVAILABLE
                        }
                        VoiceFgsCameraResult.GRANTED -> {
                            val validBeforeCapture = synchronized(lock) {
                                isCameraStartStillValidLocked(gen, handle, desired.cameraIntentGen)
                            }
                            if (!validBeforeCapture) {
                                runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                                cameraStartAbortedMidFlight = true
                            } else {
                                try {
                                    val published = mediaEngine.setCameraEnabled(handle, true, wantCameraFacing)
                                    cameraActuallyOn = published
                                    if (!published) {
                                        cameraProblem = VoiceVideoProblem.CAMERA_UNAVAILABLE
                                    }
                                } catch (cameraEx: VoiceCameraException) {
                                    cameraActuallyOn = false
                                    cameraProblem = cameraEx.problem
                                } catch (_: Exception) {
                                    cameraActuallyOn = false
                                    cameraProblem = VoiceVideoProblem.CAMERA_UNAVAILABLE
                                }
                                if (!cameraActuallyOn) {
                                    val stopped = runCatching {
                                        mediaEngine.setCameraEnabled(handle, false, wantCameraFacing)
                                    }.getOrDefault(false)
                                    runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                                    if (!stopped) {
                                        failClosedCameraDisableFailed(gen, callId, target, handle)
                                        return
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Re-check under lock whether intent changed while the engine call was executing!
            val outcome = synchronized(lock) {
                if (closed || generation != gen || activeMediaHandle !== handle || !snapshot.isActive) {
                    -1 // stale
                } else {
                    if (cameraProblem != null) {
                        desiredCameraOn = false
                        desiredCameraFacing = VoiceCameraFacing.FRONT
                        cameraIntentGeneration += 1
                    }
                    lastAppliedCameraOn = cameraActuallyOn
                    val nowListenOnly = authoritativeListenOnly || snapshot.isListenOnly
                    val nowWantMic = !held && !localMuted && !nowListenOnly
                    val nowWantCamera = !held && !nowListenOnly && desiredCameraOn
                    if (cameraStartAbortedMidFlight || held != wantHeld || nowWantMic != wantMic ||
                        (cameraProblem == null && (nowWantCamera != cameraActuallyOn || (nowWantCamera && desiredCameraFacing != wantCameraFacing)))
                    ) {
                        0 // intent changed mid-reconciliation -> loop and re-apply
                    } else {
                        val finalPhase = when {
                            wantHeld -> VoiceSessionPhase.HELD
                            promoteToConnected -> VoiceSessionPhase.CONNECTED
                            snapshot.phase == VoiceSessionPhase.RECONNECTING -> VoiceSessionPhase.RECONNECTING
                            else -> VoiceSessionPhase.CONNECTED
                        }
                        val finalMuted = wantHeld || nowListenOnly || localMuted || !micActuallyEnabled
                        val nextProblem = when {
                            micProblem != null -> micProblem
                            snapshot.problem == VoiceCallProblem.MICROPHONE_DENIED && finalMuted ->
                                VoiceCallProblem.MICROPHONE_DENIED
                            else -> null
                        }
                        val nextCameraState = if (cameraActuallyOn) VoiceCameraState.ON else VoiceCameraState.OFF
                        val nextVideoProblem = when {
                            cameraProblem != null -> cameraProblem
                            cameraActuallyOn -> null
                            snapshot.videoProblem == VoiceVideoProblem.CAMERA_DENIED -> VoiceVideoProblem.CAMERA_DENIED
                            else -> null
                        }
                        val nextVideos = if (!cameraActuallyOn) {
                            snapshot.videos.filterNot { it.isLocal && it.source == VoiceVideoSource.CAMERA }
                        } else {
                            snapshot.videos
                        }
                        val nextPinned = snapshot.pinnedVideoKey?.takeIf { key -> nextVideos.any { it.key == key } }
                        publishLocked(
                            snapshot.copy(
                                phase = finalPhase,
                                isListenOnly = nowListenOnly,
                                isMuted = finalMuted,
                                connectedAtEpochMs = snapshot.connectedAtEpochMs ?: clockEpochMs(),
                                problem = nextProblem,
                                reconnectAttempt = if (promoteToConnected) 0 else snapshot.reconnectAttempt,
                                cameraState = nextCameraState,
                                cameraFacing = if (cameraActuallyOn) desiredCameraFacing else VoiceCameraFacing.FRONT,
                                videoProblem = nextVideoProblem,
                                videos = nextVideos,
                                pinnedVideoKey = nextPinned,
                            )
                        )
                        1 // converged
                    }
                }
            }
            when (outcome) {
                1 -> {
                    if (markTelecomActive) {
                        runCatching { systemBridge.markVoiceRoomCallActive(callId) }
                    }
                    return
                }
                -1 -> {
                    if (cameraActuallyOn) {
                        runCatching { mediaEngine.setCameraEnabled(handle, false, VoiceCameraFacing.FRONT) }
                        runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
                    }
                    if (markTelecomActive) {
                        runCatching { mediaEngine.disconnect(handle) }
                    }
                    return
                }
                // 0 -> continue loop to re-apply updated intent
            }
        }
        // Bounded safety net: if intent oscillated past MAX_RECONCILE_ITERATIONS, fail closed.
        failClosedMediaDisableFailed(gen, callId, target, handle)
    }

    private fun failClosedCameraDisableFailed(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        handle: Any,
    ) {
        // Let centralized endWithProblem -> executeTeardownAsync own handle release on the serial
        // media executor so any disconnect failure propagates to the teardown barrier (never swallowed).
        runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
        endWithProblem(
            gen = gen,
            callId = callId,
            target = target,
            problem = VoiceCallProblem.UNAVAILABLE,
            videoProblem = VoiceVideoProblem.CAMERA_UNAVAILABLE,
            explicitHandle = handle,
        )
    }

    private fun failClosedMediaDisableFailed(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        handle: Any,
    ) {
        // Let centralized endWithProblem -> executeTeardownAsync own handle release on the serial
        // media executor so any disconnect failure propagates to the teardown barrier (never swallowed).
        runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
        endWithProblem(gen, callId, target, VoiceCallProblem.UNAVAILABLE, explicitHandle = handle)
    }

    private fun handleGrantFailure(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        failure: RoomAccessFailure,
        isReconnect: Boolean,
    ) {
        val problem = when (failure) {
            RoomAccessFailure.Unauthenticated -> VoiceCallProblem.UNAUTHENTICATED
            RoomAccessFailure.Forbidden -> VoiceCallProblem.FORBIDDEN
            is RoomAccessFailure.RateLimited -> VoiceCallProblem.RATE_LIMITED
            RoomAccessFailure.Unavailable -> VoiceCallProblem.UNAVAILABLE
            RoomAccessFailure.Network -> VoiceCallProblem.NETWORK
            RoomAccessFailure.Malformed -> VoiceCallProblem.MALFORMED
            RoomAccessFailure.ConfidentialVoiceUnavailable -> VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE
        }
        val retryable = isReconnect &&
            (failure == RoomAccessFailure.Network || failure == RoomAccessFailure.Unavailable)
        if (retryable) {
            scheduleReconnectOrGiveUp(gen, callId, target, problem)
        } else {
            endWithProblem(gen, callId, target, problem)
        }
    }

    private fun handleMediaDisconnected(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        reason: VoiceMediaDisconnectReason,
        disconnectedHandle: Any?,
    ) {
        if (!isCurrentGeneration(gen)) return
        when (reason) {
            VoiceMediaDisconnectReason.CLIENT_INITIATED -> return
            VoiceMediaDisconnectReason.PARTICIPANT_REMOVED ->
                endWithProblem(gen, callId, target, VoiceCallProblem.REMOVED, explicitHandle = disconnectedHandle)
            VoiceMediaDisconnectReason.ROOM_CLOSED ->
                endWithProblem(gen, callId, target, VoiceCallProblem.ROOM_CLOSED, explicitHandle = disconnectedHandle)
            VoiceMediaDisconnectReason.DUPLICATE_IDENTITY ->
                endWithProblem(gen, callId, target, VoiceCallProblem.ELSEWHERE, explicitHandle = disconnectedHandle)
            VoiceMediaDisconnectReason.CONNECTION_LOST ->
                scheduleReconnectOrGiveUp(gen, callId, target, VoiceCallProblem.CONNECTION_LOST, explicitHandle = disconnectedHandle)
        }
    }

    private fun scheduleReconnectOrGiveUp(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        fallbackProblem: VoiceCallProblem,
        explicitHandle: Any? = null,
    ) {
        var releaseHandle: Any? = null
        var releaseCleanup: java.util.concurrent.CompletableFuture<Boolean>? = null
        var departing: DepartingCall? = null
        var completion: java.util.concurrent.CompletableFuture<Boolean>? = null
        synchronized(lock) {
            if (closed || generation != gen) return
            cancelPendingReconnectLocked()
            val attemptIndex = snapshot.reconnectAttempt
            val currentHandle = activeMediaHandle
            releaseHandle = explicitHandle ?: currentHandle
            if (currentHandle != null && (explicitHandle == null || currentHandle === explicitHandle)) {
                activeMediaHandle = null
            }
            if (attemptIndex >= REJOIN_ATTEMPTS) {
                val captured = captureDepartingCallLocked(
                    resetLocalMuted = false,
                    explicitCallId = callId,
                    explicitHandle = releaseHandle,
                )
                departing = captured
                completion = prepareTeardownAndPublishLocked(
                    departing = captured,
                    nextSnapshot = snapshot.copy(
                        phase = VoiceSessionPhase.ENDED,
                        callId = null,
                        connectionEpoch = connectionEpoch,
                        problem = fallbackProblem,
                        cameraState = VoiceCameraState.OFF,
                        cameraFacing = VoiceCameraFacing.FRONT,
                        videos = emptyList(),
                        pinnedVideoKey = null,
                    ),
                    publishSnapshot = true,
                    onComplete = null,
                )
            } else {
                // P0-01 & P0-02 privacy invariants: never carry camera intent or permission tokens
                // across a disconnection or automatic rejoin; require an explicit fresh user action.
                if (releaseHandle != null) {
                    releaseCleanup = registerPendingHandleCleanupLocked()
                }
                connectionEpoch += 1
                desiredCameraOn = false
                desiredCameraFacing = VoiceCameraFacing.FRONT
                lastAppliedCameraOn = false
                cameraIntentGeneration += 1
                val nextAttempt = attemptIndex + 1
                val nextPhase = if (held) VoiceSessionPhase.HELD else VoiceSessionPhase.RECONNECTING
                publishLocked(
                    snapshot.copy(
                        phase = nextPhase,
                        connectionEpoch = connectionEpoch,
                        reconnectAttempt = nextAttempt,
                        problem = fallbackProblem,
                        cameraState = VoiceCameraState.OFF,
                        cameraFacing = VoiceCameraFacing.FRONT,
                        videos = snapshot.videos.filterNot { it.isLocal },
                        pinnedVideoKey = null,
                    )
                )
                val delayMs = rejoinDelayMs(attemptIndex, randomUnit)
                pendingReconnect = effectiveScheduleDelay(delayMs) {
                    grantExecutor.execute {
                        if (isCurrentGeneration(gen)) {
                            var staleHandle: Any? = null
                            var staleCleanup: java.util.concurrent.CompletableFuture<Boolean>? = null
                            synchronized(lock) {
                                staleHandle = activeMediaHandle.also { activeMediaHandle = null }
                                if (staleHandle != null) {
                                    staleCleanup = registerPendingHandleCleanupLocked()
                                }
                            }
                            val h = staleHandle
                            val c = staleCleanup
                            if (h != null && c != null) {
                                runTrackedHandleCleanup(h, c)
                            }
                            performGrantAndConnect(gen, callId, target, isReconnect = true)
                        }
                    }
                }
            }
        }
        val givenUp = departing
        if (givenUp != null) {
            executeTeardownAsync(givenUp, completion)
        } else {
            runCatching { systemBridge.setVoiceRoomVideoActive(callId, false) }
            val h = releaseHandle
            val c = releaseCleanup
            if (h != null && c != null) {
                runTrackedHandleCleanup(h, c)
            }
        }
    }

    private fun endWithProblem(
        gen: Long,
        callId: String,
        target: VoiceCallTarget,
        problem: VoiceCallProblem,
        videoProblem: VoiceVideoProblem? = null,
        explicitHandle: Any? = null,
    ) {
        var departing: DepartingCall? = null
        var completion: java.util.concurrent.CompletableFuture<Boolean>? = null
        synchronized(lock) {
            if (!closed && generation == gen) {
                // Increment generation via captureDepartingCallLocked so any in-flight connect()
                // or queued callback for gen can NEVER resurrect this ended call as CONNECTED!
                val captured = captureDepartingCallLocked(
                    resetLocalMuted = false,
                    explicitCallId = callId,
                    explicitHandle = explicitHandle,
                )
                departing = captured
                completion = prepareTeardownAndPublishLocked(
                    departing = captured,
                    nextSnapshot = VoiceCallSnapshot(
                        phase = VoiceSessionPhase.ENDED,
                        target = target,
                        problem = problem,
                        videoProblem = videoProblem,
                        audioRoute = snapshot.audioRoute,
                        availableRoutes = snapshot.availableRoutes,
                    ),
                    publishSnapshot = true,
                    onComplete = null,
                )
            }
        }
        val captured = departing
        if (captured != null) {
            executeTeardownAsync(captured, completion)
        }
    }

    /** Callers hold [lock]. Captures all departing call/connect/cleanup state and advances generation. */
    private fun captureDepartingCallLocked(
        resetLocalMuted: Boolean,
        explicitCallId: String? = null,
        explicitHandle: Any? = null,
    ): DepartingCall {
        cancelPendingReconnectLocked()
        val leftGen = generation
        val inFlight = connectInFlightGenerations.toSet()
        val trackedGens = LinkedHashSet<Long>(inFlight.size + 1).apply {
            addAll(inFlight)
            add(leftGen)
        }
        val hadInFlightConnect = inFlight.isNotEmpty()
        val priorCleanups = ArrayList<java.util.concurrent.CompletableFuture<Boolean>>(
            pendingHandleCleanups.size + activeTerminalTeardowns.size
        ).apply {
            addAll(pendingHandleCleanups)
            for (inFlightTeardown in activeTerminalTeardowns) {
                if (!inFlightTeardown.isDone) add(inFlightTeardown)
            }
        }
        val priorBackgroundFailed = backgroundCleanupFailed
        backgroundCleanupFailed = false
        val priorFailedStaleConnects = failedStaleConnectGenerations.isNotEmpty()
        val prevCallId = explicitCallId ?: activeCallId
        val prevHandle = explicitHandle ?: activeMediaHandle
        generation += 1
        connectionEpoch += 1
        if (resetLocalMuted) localMuted = false
        held = false
        desiredCameraOn = false
        desiredCameraFacing = VoiceCameraFacing.FRONT
        lastAppliedCameraOn = false
        cameraIntentGeneration += 1
        activeCallId = null
        activeMediaHandle = null
        return DepartingCall(
            callId = prevCallId,
            handle = prevHandle,
            trackedGenerations = trackedGens,
            hadInFlightConnect = hadInFlightConnect,
            priorCleanups = priorCleanups,
            priorBackgroundFailed = priorBackgroundFailed,
            priorFailedStaleConnects = priorFailedStaleConnects,
        )
    }

    /**
     * Callers hold [lock]. Allocates the teardown completion future and notifies [onTeardownStarted]
     * SYNCHRONOUSLY BEFORE publishing the inactive [nextSnapshot], eliminating any cross-thread
     * window where observers see `IDLE`/`ENDED` before the teardown barrier is registered!
     */
    private fun prepareTeardownAndPublishLocked(
        departing: DepartingCall,
        nextSnapshot: VoiceCallSnapshot,
        publishSnapshot: Boolean,
        onComplete: ((Boolean) -> Unit)?,
    ): java.util.concurrent.CompletableFuture<Boolean>? {
        val listener = if (departing.needsMediaTeardown) onTeardownStarted else null
        val completion = if (departing.needsMediaTeardown || onComplete != null) {
            java.util.concurrent.CompletableFuture<Boolean>().also { future ->
                if (departing.needsMediaTeardown) {
                    activeTerminalTeardowns += future
                }
                if (onComplete != null) {
                    future.whenComplete { ok, _ ->
                        runCatching { onComplete(ok == true) }
                    }
                }
                if (listener != null) {
                    runCatching { listener(future) }
                }
            }
        } else null
        if (publishSnapshot) {
            publishLocked(nextSnapshot)
        }
        return completion
    }

    /** Callers hold [lock]. Registers a non-terminal handle cleanup future before releasing [lock]. */
    private fun registerPendingHandleCleanupLocked(): java.util.concurrent.CompletableFuture<Boolean> {
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        pendingHandleCleanups += future
        return future
    }

    /** Runs a tracked non-terminal handle cleanup on [mediaExecutor] without swallowing failures. */
    private fun runTrackedHandleCleanup(
        handle: Any,
        cleanup: java.util.concurrent.CompletableFuture<Boolean>,
    ) {
        val submitted = runCatching {
            mediaExecutor.execute {
                var ok = true
                try {
                    val cameraOffOk = try {
                        mediaEngine.setCameraEnabled(handle, false, VoiceCameraFacing.FRONT)
                    } catch (_: Throwable) {
                        false
                    }
                    if (!cameraOffOk) ok = false
                    try {
                        mediaEngine.disconnect(handle)
                    } catch (_: Throwable) {
                        ok = false
                    }
                } finally {
                    synchronized(lock) {
                        pendingHandleCleanups.remove(cleanup)
                        if (!ok) backgroundCleanupFailed = true
                    }
                    cleanup.complete(ok)
                }
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            synchronized(lock) {
                pendingHandleCleanups.remove(cleanup)
                backgroundCleanupFailed = true
            }
            cleanup.complete(false)
        }
    }

    private fun executeTeardownAsync(
        departing: DepartingCall,
        completion: java.util.concurrent.CompletableFuture<Boolean>?,
    ) {
        if (departing.callId != null) {
            runCatching { systemBridge.setVoiceRoomVideoActive(departing.callId, false) }
            runCatching { systemBridge.endVoiceRoomCall(departing.callId) }
        }
        if (completion == null) return
        fun finishCompletion(ok: Boolean) {
            synchronized(lock) { activeTerminalTeardowns.remove(completion) }
            completion.complete(ok)
        }
        if (!departing.needsMediaTeardown) {
            finishCompletion(true)
            return
        }
        val handle = departing.handle
        val priorCleanups = departing.priorCleanups
        val directOkFuture = java.util.concurrent.CompletableFuture<Boolean>()
        val submitted = runCatching {
            mediaExecutor.execute {
                var teardownSucceeded = !departing.priorBackgroundFailed && !departing.priorFailedStaleConnects
                try {
                    if (handle != null) {
                        val cameraOffOk = try {
                            mediaEngine.setCameraEnabled(handle, false, VoiceCameraFacing.FRONT)
                        } catch (_: Throwable) {
                            false
                        }
                        if (!cameraOffOk) teardownSucceeded = false
                        try {
                            mediaEngine.disconnect(handle)
                        } catch (_: Throwable) {
                            teardownSucceeded = false
                        }
                    }
                    val staleOrBackgroundFailed = synchronized(lock) {
                        var failed = false
                        for (gen in departing.trackedGenerations) {
                            if (failedStaleConnectGenerations.remove(gen)) failed = true
                        }
                        if (failedStaleConnectGenerations.isNotEmpty()) {
                            failed = true
                            failedStaleConnectGenerations.clear()
                        }
                        if (backgroundCleanupFailed) {
                            failed = true
                            backgroundCleanupFailed = false
                        }
                        failed
                    }
                    if (staleOrBackgroundFailed) teardownSucceeded = false
                } finally {
                    directOkFuture.complete(teardownSucceeded)
                }
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            // Fail closed when any live handle, in-flight connect, or prior cleanup/failure was pending.
            directOkFuture.complete(!departing.needsMediaTeardown)
        }
        if (priorCleanups.isEmpty()) {
            directOkFuture.whenComplete { ok, _ ->
                finishCompletion(ok == true)
            }
        } else {
            val allFutures = (priorCleanups + directOkFuture).toTypedArray()
            java.util.concurrent.CompletableFuture.allOf(*allFutures).whenComplete { _, err ->
                val allOk = err == null &&
                    directOkFuture.getNow(false) == true &&
                    priorCleanups.all { it.getNow(false) == true } &&
                    !departing.priorBackgroundFailed &&
                    !departing.priorFailedStaleConnects
                finishCompletion(allOk)
            }
        }
    }

    private fun enqueueMedia(task: () -> Unit) {
        runCatching { mediaExecutor.execute(task) }
    }

    private fun isCurrentGeneration(gen: Long): Boolean = synchronized(lock) { !closed && generation == gen }

    private fun isHandleStillActive(gen: Long, handle: Any): Boolean =
        synchronized(lock) { !closed && generation == gen && activeMediaHandle === handle }

    private fun cancelPendingReconnectLocked() {
        pendingReconnect?.let { runCatching { it.close() } }
        pendingReconnect = null
    }

    private fun publishLocked(next: VoiceCallSnapshot) {
        val sequenced = next.copy(seq = ++snapshotSeq)
        snapshot = sequenced
        val listeners = observers.values.toList()
        for (listener in listeners) {
            runCatching { listener(sequenced) }
        }
    }

    companion object {
        const val REJOIN_ATTEMPTS = 5
        const val REJOIN_BASE_MS = 1_000L
        const val REJOIN_MAX_MS = 30_000L
        private const val MAX_RECONCILE_ITERATIONS = 8

        /**
         * Jittered exponential backoff matching `apps/web/src/features/espace/audio/rejoin.ts`:
         * ~1, 2, 4, 8, 16 seconds (jittered in `[0.5x, 1.0x]`, capped at 30 seconds).
         */
        fun rejoinDelayMs(attempt: Int, random: () -> Double = Math::random): Long {
            val shift = attempt.coerceIn(0, 10)
            val ceiling = min(REJOIN_MAX_MS, REJOIN_BASE_MS * (1L shl shift))
            val jitter = random().coerceIn(0.0, 1.0)
            return (ceiling * (0.5 + jitter / 2.0)).roundToLong()
        }

        /** R7 default: speakerphone for voice rooms unless wired headset or Bluetooth is connected. */
        fun defaultPreferredRoute(available: Set<VoiceAudioRoute>): VoiceAudioRoute = when {
            VoiceAudioRoute.BLUETOOTH in available -> VoiceAudioRoute.BLUETOOTH
            VoiceAudioRoute.WIRED_HEADSET in available -> VoiceAudioRoute.WIRED_HEADSET
            VoiceAudioRoute.SPEAKER in available -> VoiceAudioRoute.SPEAKER
            else -> VoiceAudioRoute.EARPIECE
        }

        private class OwnedSerialMediaExecutor(
            private val delegate: ExecutorService,
        ) : ExecutorService by delegate

        private fun isInternalMediaExecutor(executor: Executor): Boolean = executor is OwnedSerialMediaExecutor

        private fun defaultGrantExecutor(): Executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "kodera-voice-grant").apply { isDaemon = true }
        }

        private fun defaultMediaExecutor(): ExecutorService = OwnedSerialMediaExecutor(
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "kodera-voice-media").apply { isDaemon = true }
            }
        )

        private fun defaultScheduledExecutor(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "kodera-voice-reconnect").apply { isDaemon = true }
            }
    }
}
