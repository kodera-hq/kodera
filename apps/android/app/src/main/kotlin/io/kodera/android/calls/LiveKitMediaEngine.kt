package io.kodera.android.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import io.kodera.android.BuildConfig
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.VoiceCameraException
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceMediaCallbacks
import io.kodera.android.client.VoiceMediaConnectResult
import io.kodera.android.client.VoiceMediaDisconnectReason
import io.kodera.android.client.VoiceMediaEngine
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.VoiceVideoFeed
import io.kodera.android.client.VoiceVideoProblem
import io.kodera.android.client.VoiceVideoSource
import io.kodera.android.client.matrixUserOf
import io.kodera.android.client.sortVoiceVideoFeeds
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.VideoTrackPublishDefaults
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoPreset169
import io.livekit.android.room.track.VideoTrack
import io.livekit.android.util.LoggingLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class LiveKitVideoBinding(
    val connectionId: Long,
    val room: Room,
    val track: VideoTrack,
    val bindingId: Long,
)

internal data class VideoBindingSnapshot(
    val connectionId: Long = 0L,
    val generation: Long = 0L,
    val tracksByKey: Map<String, LiveKitVideoBinding> = emptyMap(),
)

/**
 * Voice + Camera V1 media adapter over `io.livekit:livekit-android:2.31.x`.
 *
 * Security & privacy invariants:
 * - Isolated strictly inside `:app` (`:domain` and `:client` carry zero LiveKit dependency).
 * - Release builds set `LiveKit.loggingLevel = LoggingLevel.OFF` (zero URL/Matrix ID leakage).
 * - Camera ALWAYS starts OFF (`ConnectOptions(autoSubscribe = false, audio = false, video = false)`).
 * - Retains an explicit handle to any published local [LocalVideoTrack] and verifies hardware
 *   capture shutdown (`stopCapture` + `unpublishTrack`), returning `false` on any shutdown failure
 *   so [io.kodera.android.client.VoiceCallSession] can fail closed.
 * - Screen share is strictly receive-only in V1 (local screen-share publishing is never invoked).
 * - Selectively subscribes to remote audio and remote video (camera + screen share), monitoring
 *   live Data Saver / metering changes and pausing remote video subscriptions when backgrounded
 *   without PiP or when Data Saver is active.
 * - Publishes immutable atomic [VideoBindingSnapshot] updates via [videoBindings] so renderers
 *   never observe a cleared mid-update window or stale same-SID track instance.
 * - Uses [NoAudioHandler] so Telecom's managed `Connection` owns audio focus and routing cleanly.
 * - Every connection is bound to an isolated [ConnectionHandle] so delayed teardown of Call A
 *   can never disconnect or disturb a newer Call B.
 * - Refuses to connect if [RoomGrant.e2eeRequired] is true (defense in depth for D-G5 / R2).
 */
class LiveKitMediaEngine(
    context: Context,
) : VoiceMediaEngine {

    private class ConnectionHandle(
        val connectionId: Long,
        val room: Room,
        val callbacks: VoiceMediaCallbacks,
    ) {
        val released = AtomicBoolean(false)
        @Volatile var releaseFailure: Throwable? = null
        @Volatile var eventJob: Job? = null
        @Volatile var policyMonitor: AutoCloseable? = null
        @Volatile var remoteAudioPaused = false
        @Volatile var videoSubscriptionsPaused = false
        @Volatile var retainedLocalCameraTrack: LocalVideoTrack? = null
        val trackBindingIds = IdentityHashMap<VideoTrack, Long>()
    }

    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val cameraManager = appContext.getSystemService(CameraManager::class.java)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextConnectionId = AtomicLong(0L)
    private val nextTrackBindingId = AtomicLong(0L)
    private val bindingGeneration = AtomicLong(0L)
    private val _videoBindings = MutableStateFlow(VideoBindingSnapshot())
    internal val videoBindings: StateFlow<VideoBindingSnapshot> = _videoBindings.asStateFlow()
    private var activeHandle: ConnectionHandle? = null

    init {
        LiveKit.loggingLevel = if (BuildConfig.DEBUG) LoggingLevel.WARN else LoggingLevel.OFF
    }

    /** Resolves the active LiveKit room and video track for [feedKey] from the latest atomic snapshot. */
    internal fun resolveVideoBinding(feedKey: String): LiveKitVideoBinding? =
        _videoBindings.value.tracksByKey[feedKey]

    override fun connect(
        grant: RoomGrant,
        publishMicrophone: Boolean,
        callbacks: VoiceMediaCallbacks,
    ): VoiceMediaConnectResult {
        check(!grant.e2eeRequired) { "Confidential E2EE voice rooms are refused in Voice V1" }

        val created = LiveKit.create(
            appContext = appContext,
            options = RoomOptions(
                adaptiveStream = true,
                dynacast = true,
                videoTrackCaptureDefaults = LocalVideoTrackOptions(
                    position = CameraPosition.FRONT,
                    captureParams = selectCaptureParams(),
                ),
                videoTrackPublishDefaults = VideoTrackPublishDefaults(
                    simulcast = true,
                ),
            ),
            overrides = LiveKitOverrides(
                audioOptions = AudioOptions(
                    audioHandler = NoAudioHandler(),
                ),
            ),
        )

        val connectionId = nextConnectionId.incrementAndGet()
        val handle = ConnectionHandle(connectionId, created, callbacks)

        val previousHandle = synchronized(lock) {
            activeHandle.also { activeHandle = handle }
        }
        if (previousHandle != null) {
            runCatching { releaseHandle(previousHandle) }
        }

        // Attach event collector & network policy monitor AFTER handle is fully initialized (no lateinit race).
        val eventJob = scope.launch {
            created.events.collect { event ->
                if (!handle.released.get()) {
                    handleRoomEvent(handle, event, callbacks)
                }
            }
        }
        handle.eventJob = eventJob
        if (handle.released.get()) {
            eventJob.cancel()
        }
        val policyMonitor = registerNetworkPolicyMonitor(appContext, connectivity) {
            if (!handle.released.get()) {
                callbacks.onVideoSubscriptionPolicyChanged()
            }
        }
        handle.policyMonitor = policyMonitor
        if (handle.released.get()) {
            runCatching { policyMonitor.close() }
        }

        return try {
            runBlocking(Dispatchers.IO) {
                created.connect(
                    url = grant.url,
                    token = grant.token,
                    options = ConnectOptions(
                        autoSubscribe = false,
                        audio = false,
                        video = false,
                    ),
                )
                reconcileRemoteSubscriptions(handle)
            }
            emitParticipants(created, callbacks)
            emitVideoFeeds(handle, callbacks)
            // Never capture microphone or camera inside connect(); VoiceCallSession reconciles
            // desired mute/hold/camera/listen-only state on the serial media executor right after.
            VoiceMediaConnectResult(handle = handle, microphonePublished = false)
        } catch (failure: Exception) {
            disconnect(handle)
            throw failure
        }
    }

    override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean {
        val typed = handle as? ConnectionHandle ?: return false
        if (typed.released.get()) return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                if (typed.released.get()) false
                else typed.room.localParticipant.setMicrophoneEnabled(enabled)
            }
        }.getOrDefault(false)
    }

    override fun setRemoteAudioPaused(handle: Any, paused: Boolean) {
        val typed = handle as? ConnectionHandle ?: return
        if (typed.released.get()) return
        typed.remoteAudioPaused = paused
        applyRemoteAudioVolume(typed.room, paused)
    }

    override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean {
        val typed = handle as? ConnectionHandle ?: return !enabled
        if (typed.released.get()) return !enabled && typed.releaseFailure == null
        if (!enabled) {
            return runCatching {
                runBlocking(Dispatchers.IO) {
                    if (typed.released.get()) return@runBlocking typed.releaseFailure == null
                    val verifiedOff = stopAndUnpublishLocalCamera(typed)
                    emitVideoFeeds(typed, typed.callbacks)
                    verifiedOff
                }
            }.getOrDefault(false)
        }
        val targetPosition = facing.toLiveKit()
        val captureOptions = LocalVideoTrackOptions(
            position = targetPosition,
            captureParams = selectCaptureParams(),
        )
        return try {
            runBlocking(Dispatchers.IO) {
                if (typed.released.get()) return@runBlocking false
                val local = typed.room.localParticipant
                local.videoTrackCaptureDefaults = captureOptions
                val published = local.setCameraEnabled(true)
                if (published) {
                    val activeTrack = local.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
                    if (activeTrack == null) {
                        stopAndUnpublishLocalCamera(typed)
                        emitVideoFeeds(typed, typed.callbacks)
                        return@runBlocking false
                    }
                    typed.retainedLocalCameraTrack = activeTrack
                    val facingConfirmed = confirmInitialCameraPosition(
                        actualPosition = activeTrack.options.position,
                        targetPosition = targetPosition,
                        hasTargetLens = hasLensForPosition(targetPosition),
                        switchAndAwait = {
                            runCatching { activeTrack.switchCamera(position = targetPosition) }
                            awaitCameraPosition(typed, activeTrack, targetPosition)
                        },
                    )
                    if (!facingConfirmed) {
                        stopAndUnpublishLocalCamera(typed)
                        emitVideoFeeds(typed, typed.callbacks)
                        return@runBlocking false
                    }
                }
                emitVideoFeeds(typed, typed.callbacks)
                published
            }
        } catch (failure: Throwable) {
            throw classifyCameraError(failure)
        }
    }

    override fun flipCamera(handle: Any): VoiceCameraFacing? {
        val typed = handle as? ConnectionHandle ?: return null
        if (typed.released.get()) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                if (typed.released.get()) return@runBlocking null
                val local = typed.room.localParticipant
                val track = (local.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack)
                    ?: typed.retainedLocalCameraTrack
                    ?: return@runBlocking null
                val currentPosition = track.options.position ?: CameraPosition.FRONT
                val nextPosition = if (currentPosition == CameraPosition.BACK) {
                    CameraPosition.FRONT
                } else {
                    CameraPosition.BACK
                }
                if (!hasLensForPosition(nextPosition)) {
                    return@runBlocking null
                }
                track.switchCamera(position = nextPosition)
                // LiveKit's camera switch completes asynchronously on the capturer thread;
                // await bounded confirmation of the actual track position before reporting success.
                val confirmedPosition = awaitCameraPosition(typed, track, nextPosition)
                if (confirmedPosition != nextPosition) {
                    return@runBlocking null
                }
                local.videoTrackCaptureDefaults = local.videoTrackCaptureDefaults.copy(position = confirmedPosition)
                emitVideoFeeds(typed, typed.callbacks)
                confirmedPosition.toVoiceFacing()
            }
        }.getOrNull()
    }

    private suspend fun awaitCameraPosition(
        typed: ConnectionHandle,
        track: LocalVideoTrack,
        expectedPosition: CameraPosition,
    ): CameraPosition? {
        var confirmedPosition = track.options.position
        var waitedMs = 0L
        while (confirmedPosition != expectedPosition && waitedMs < CAMERA_SWITCH_CONFIRM_TIMEOUT_MS) {
            delay(CAMERA_SWITCH_POLL_INTERVAL_MS)
            waitedMs += CAMERA_SWITCH_POLL_INTERVAL_MS
            if (typed.released.get()) return null
            confirmedPosition = track.options.position
        }
        return confirmedPosition
    }

    override fun setVideoSubscriptionsPaused(handle: Any, paused: Boolean) {
        val typed = handle as? ConnectionHandle ?: return
        if (typed.released.get()) return
        typed.videoSubscriptionsPaused = paused
        reconcileRemoteSubscriptions(typed)
        emitVideoFeeds(typed, typed.callbacks)
    }

    override fun disconnect(handle: Any) {
        val typed = handle as? ConnectionHandle ?: return
        synchronized(lock) {
            if (activeHandle === typed) {
                activeHandle = null
            }
        }
        releaseHandle(typed)
    }

    private fun releaseHandle(handle: ConnectionHandle) {
        if (!handle.released.compareAndSet(false, true)) {
            handle.releaseFailure?.let { throw it }
            return
        }
        val policyMonitor = handle.policyMonitor
        handle.policyMonitor = null
        val eventJob = handle.eventJob
        handle.eventJob = null
        try {
            teardownRoomConnection(
                closePolicy = { policyMonitor?.close() },
                cancelEvents = { eventJob?.cancel() },
                clearBindings = { clearBindingsIfOwned(handle) },
                stopCamera = {
                    runBlocking(Dispatchers.IO) {
                        stopAndUnpublishLocalCamera(handle)
                    }
                },
                disconnectRoom = { handle.room.disconnect() },
                releaseRoom = { handle.room.release() },
            )
        } catch (failure: Throwable) {
            handle.releaseFailure = failure
            throw failure
        }
    }

    private fun clearBindingsIfOwned(handle: ConnectionHandle) {
        synchronized(lock) {
            handle.trackBindingIds.clear()
            if (_videoBindings.value.connectionId == handle.connectionId) {
                _videoBindings.value = VideoBindingSnapshot(
                    connectionId = 0L,
                    generation = bindingGeneration.incrementAndGet(),
                    tracksByKey = emptyMap(),
                )
            }
        }
    }

    private suspend fun stopAndUnpublishLocalCamera(handle: ConnectionHandle): Boolean {
        val local = handle.room.localParticipant
        val publishedTrack = local.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
        val retainedTrack = handle.retainedLocalCameraTrack
        val distinctTracks = IdentityHashMap<LocalVideoTrack, Unit>()
        if (publishedTrack != null) distinctTracks[publishedTrack] = Unit
        if (retainedTrack != null) distinctTracks[retainedTrack] = Unit

        val verified = verifyLocalCameraShutdown(
            disableCamera = { local.setCameraEnabled(false) },
            tracks = distinctTracks.keys.map { track ->
                LocalCameraTrackShutdown(
                    stopCapture = { track.stopCapture() },
                    unpublish = { local.unpublishTrack(track, stopOnUnpublish = true) },
                )
            },
            isCameraStillActive = {
                local.isCameraEnabled || local.getTrackPublication(Track.Source.CAMERA)?.track != null
            },
        )
        if (verified) {
            handle.retainedLocalCameraTrack = null
        }
        return verified
    }

    private fun hasLensForPosition(position: CameraPosition): Boolean {
        val mgr = cameraManager ?: return false
        val wantedFacing = when (position) {
            CameraPosition.FRONT -> CameraCharacteristics.LENS_FACING_FRONT
            CameraPosition.BACK -> CameraCharacteristics.LENS_FACING_BACK
        }
        return runCatching {
            mgr.cameraIdList.any { id ->
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wantedFacing
            }
        }.getOrDefault(false)
    }

    /**
     * Adaptive capture quality policy:
     * - Power Save mode -> 360p
     * - Wi-Fi / Ethernet -> 720p@30fps
     * - Cellular / metered -> 540p@24fps
     */
    internal fun selectCaptureParams(): VideoCaptureParameter {
        val lowPower = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
        if (lowPower) {
            return VideoPreset169.H360.capture
        }
        val onWifiOrEthernet = runCatching {
            val active = connectivity?.activeNetwork ?: return@runCatching false
            val caps = connectivity.getNetworkCapabilities(active) ?: return@runCatching false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(false)
        return if (onWifiOrEthernet) {
            VideoPreset169.H720.capture
        } else {
            CELLULAR_CAPTURE_540P_24FPS
        }
    }

    private fun isDataSaverActive(): Boolean = runCatching {
        connectivity?.isActiveNetworkMetered == true &&
            connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
    }.getOrDefault(false)

    /**
     * Selective subscription: always subscribe to remote audio tracks, and subscribe to remote
     * camera + screen-share video tracks unless video subscriptions are paused or Data Saver is on.
     */
    private fun reconcileRemoteSubscriptions(handle: ConnectionHandle) {
        val allowVideo = !handle.videoSubscriptionsPaused && !isDataSaverActive()
        for (remote in handle.room.remoteParticipants.values) {
            for ((publication, _) in remote.audioTrackPublications) {
                if (publication is RemoteTrackPublication && publication.kind == Track.Kind.AUDIO) {
                    runCatching { publication.setSubscribed(true) }
                }
            }
            for ((publication, _) in remote.videoTrackPublications) {
                if (publication is RemoteTrackPublication && publication.kind == Track.Kind.VIDEO &&
                    isSupportedVideoSource(publication.source)
                ) {
                    runCatching { publication.setSubscribed(allowVideo) }
                }
            }
        }
    }

    private fun handleRoomEvent(
        handle: ConnectionHandle,
        event: RoomEvent,
        callbacks: VoiceMediaCallbacks,
    ) {
        val current = handle.room
        when (event) {
            is RoomEvent.TrackPublished -> {
                val publication = event.publication
                if (publication is RemoteTrackPublication) {
                    if (publication.kind == Track.Kind.AUDIO) {
                        runCatching { publication.setSubscribed(true) }
                    } else if (publication.kind == Track.Kind.VIDEO && isSupportedVideoSource(publication.source)) {
                        val allowVideo = !handle.videoSubscriptionsPaused && !isDataSaverActive()
                        runCatching { publication.setSubscribed(allowVideo) }
                    }
                }
                emitVideoFeeds(handle, callbacks)
            }

            is RoomEvent.ParticipantConnected,
            is RoomEvent.ParticipantDisconnected,
            is RoomEvent.TrackMuted,
            is RoomEvent.TrackUnmuted,
            is RoomEvent.TrackUnpublished,
            is RoomEvent.TrackUnsubscribed,
            is RoomEvent.LocalTrackSubscribed,
            -> {
                emitParticipants(current, callbacks)
                emitVideoFeeds(handle, callbacks)
            }

            is RoomEvent.TrackSubscribed -> {
                val track = event.track
                if (track is RemoteAudioTrack && handle.remoteAudioPaused) {
                    runCatching { track.setVolume(0.0) }
                }
                emitParticipants(current, callbacks)
                emitVideoFeeds(handle, callbacks)
            }

            is RoomEvent.ActiveSpeakersChanged -> {
                val speakers = event.speakers
                    .mapNotNull { participant -> participant.identity?.value?.let(::matrixUserOf) }
                    .toSet()
                callbacks.onActiveSpeakersChanged(speakers)
                emitParticipants(current, callbacks)
            }

            is RoomEvent.ParticipantPermissionsChanged -> {
                if (event.participant === current.localParticipant) {
                    val canPublish = event.newPermissions?.canPublish == true
                    callbacks.onPublishPermissionChanged(canPublish)
                }
            }

            is RoomEvent.Reconnecting -> callbacks.onReconnecting()

            is RoomEvent.Reconnected -> {
                reconcileRemoteSubscriptions(handle)
                applyRemoteAudioVolume(current, handle.remoteAudioPaused)
                callbacks.onReconnected()
                emitParticipants(current, callbacks)
                emitVideoFeeds(handle, callbacks)
            }

            is RoomEvent.Disconnected -> {
                clearBindingsIfOwned(handle)
                callbacks.onDisconnected(mapDisconnectReason(event.reason))
            }

            else -> Unit
        }
    }

    private fun emitParticipants(current: Room, callbacks: VoiceMediaCallbacks) {
        val speakingIds = current.activeSpeakers
            .mapNotNull { it.identity?.value?.let(::matrixUserOf) }
            .toSet()
        val seen = LinkedHashMap<String, VoiceParticipant>()

        fun addParticipant(participant: Participant, isLocal: Boolean) {
            val rawIdentity = participant.identity?.value ?: return
            val userId = matrixUserOf(rawIdentity) ?: return
            val label = participant.name?.takeIf { it.isNotBlank() }
                ?: userId.removePrefix("@").substringBefore(':')
            val muted = !participant.isMicrophoneEnabled
            val speaking = userId in speakingIds
            val existing = seen[userId]
            if (existing == null || isLocal) {
                seen[userId] = VoiceParticipant(
                    userId = userId,
                    displayName = label,
                    isLocal = isLocal || (existing?.isLocal == true),
                    isMuted = muted,
                    isSpeaking = speaking,
                )
            }
        }

        addParticipant(current.localParticipant, isLocal = true)
        for (remote in current.remoteParticipants.values) {
            addParticipant(remote, isLocal = false)
        }
        callbacks.onParticipantsChanged(seen.values.toList())
    }

    private fun emitVideoFeeds(handle: ConnectionHandle, callbacks: VoiceMediaCallbacks) {
        if (handle.released.get()) return
        val current = handle.room
        val feeds = ArrayList<VoiceVideoFeed>()
        val nextBindings = LinkedHashMap<String, VideoTrack>()

        fun collectParticipantVideos(participant: Participant, isLocal: Boolean) {
            val rawIdentity = participant.identity?.value ?: return
            val userId = matrixUserOf(rawIdentity) ?: return
            for ((publication, track) in participant.videoTrackPublications) {
                if (publication.muted) continue
                val videoTrack = track as? VideoTrack ?: continue
                val source = when (publication.source) {
                    Track.Source.CAMERA -> VoiceVideoSource.CAMERA
                    Track.Source.SCREEN_SHARE -> VoiceVideoSource.SCREEN_SHARE
                    else -> continue
                }
                // Screen share is strictly receive-only in V1.
                if (isLocal && source == VoiceVideoSource.SCREEN_SHARE) continue
                if (isLocal && videoTrack is LocalVideoTrack) {
                    handle.retainedLocalCameraTrack = videoTrack
                }
                val key = publication.sid.takeIf { it.isNotBlank() }
                    ?: "${if (isLocal) "local" else userId}:${source.name}"
                val isMirrored = isLocal &&
                    source == VoiceVideoSource.CAMERA &&
                    (videoTrack as? LocalVideoTrack)?.options?.position == CameraPosition.FRONT
                feeds += VoiceVideoFeed(
                    key = key,
                    userId = userId,
                    source = source,
                    isLocal = isLocal,
                    isMirrored = isMirrored,
                )
                nextBindings[key] = videoTrack
            }
        }

        collectParticipantVideos(current.localParticipant, isLocal = true)
        if (!handle.videoSubscriptionsPaused && !isDataSaverActive()) {
            for (remote in current.remoteParticipants.values) {
                collectParticipantVideos(remote, isLocal = false)
            }
        }

        val sortedFeeds: List<VoiceVideoFeed>? = synchronized(lock) {
            if (activeHandle !== handle || handle.released.get()) {
                null
            } else {
                val resolvedBindings = LinkedHashMap<String, LiveKitVideoBinding>(nextBindings.size)
                val liveTracks = IdentityHashMap<VideoTrack, Unit>(nextBindings.size)
                for ((key, rawTrack) in nextBindings) {
                    liveTracks[rawTrack] = Unit
                    val bindingId = handle.trackBindingIds.getOrPut(rawTrack) {
                        nextTrackBindingId.incrementAndGet()
                    }
                    resolvedBindings[key] = LiveKitVideoBinding(
                        connectionId = handle.connectionId,
                        room = current,
                        track = rawTrack,
                        bindingId = bindingId,
                    )
                }
                val idIterator = handle.trackBindingIds.entries.iterator()
                while (idIterator.hasNext()) {
                    if (!liveTracks.containsKey(idIterator.next().key)) {
                        idIterator.remove()
                    }
                }
                _videoBindings.value = VideoBindingSnapshot(
                    connectionId = handle.connectionId,
                    generation = bindingGeneration.incrementAndGet(),
                    tracksByKey = resolvedBindings.toMap(),
                )
                sortVoiceVideoFeeds(feeds)
            }
        }
        if (sortedFeeds != null) {
            callbacks.onVideoFeedsChanged(sortedFeeds)
        }
    }

    private fun applyRemoteAudioVolume(current: Room, paused: Boolean) {
        val volume = if (paused) 0.0 else 1.0
        for (remote in current.remoteParticipants.values) {
            for ((_, track) in remote.audioTrackPublications) {
                if (track is RemoteAudioTrack) {
                    runCatching { track.setVolume(volume) }
                }
            }
        }
    }

    private fun VoiceCameraFacing.toLiveKit(): CameraPosition = when (this) {
        VoiceCameraFacing.FRONT -> CameraPosition.FRONT
        VoiceCameraFacing.BACK -> CameraPosition.BACK
    }

    private fun CameraPosition.toVoiceFacing(): VoiceCameraFacing = when (this) {
        CameraPosition.FRONT -> VoiceCameraFacing.FRONT
        CameraPosition.BACK -> VoiceCameraFacing.BACK
    }

    internal data class LocalCameraTrackShutdown(
        val stopCapture: () -> Unit,
        val unpublish: () -> Unit,
    )

    companion object {
        internal val CELLULAR_CAPTURE_540P_24FPS = VideoCaptureParameter(width = 960, height = 540, maxFps = 24)
        private const val CAMERA_SWITCH_CONFIRM_TIMEOUT_MS = 500L
        private const val CAMERA_SWITCH_POLL_INTERVAL_MS = 20L

        internal fun isSupportedVideoSource(source: Track.Source): Boolean =
            source == Track.Source.CAMERA || source == Track.Source.SCREEN_SHARE

        /**
         * Verifies local camera capture shutdown without swallowing failures.
         * Returns `true` ONLY when `disableCamera` returns `true`, every retained/published track's
         * `stopCapture` and `unpublish` succeeded, AND no camera track remains active/published.
         */
        internal inline fun verifyLocalCameraShutdown(
            disableCamera: () -> Boolean,
            tracks: List<LocalCameraTrackShutdown>,
            isCameraStillActive: () -> Boolean,
        ): Boolean {
            var verified = runCatching { disableCamera() }.getOrDefault(false)
            for (track in tracks) {
                if (runCatching { track.stopCapture() }.isFailure) verified = false
                if (runCatching { track.unpublish() }.isFailure) verified = false
            }
            val stillActive = runCatching { isCameraStillActive() }.getOrDefault(true)
            return verified && !stillActive
        }

        /**
         * Registers a lifecycle-bound listener for live Android Data Saver
         * (`ACTION_RESTRICT_BACKGROUND_CHANGED`) and network metering/capability transitions.
         */
        internal fun registerNetworkPolicyMonitor(
            context: Context,
            connectivity: ConnectivityManager?,
            onPolicyChanged: () -> Unit,
        ): AutoCloseable {
            val closed = AtomicBoolean(false)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (!closed.get() && intent.action == ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED) {
                        onPolicyChanged()
                    }
                }
            }
            val filter = IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
            val receiverRegistered = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    context.registerReceiver(receiver, filter)
                }
                true
            }.getOrDefault(false)

            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!closed.get()) onPolicyChanged()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (!closed.get()) onPolicyChanged()
                }

                override fun onLost(network: Network) {
                    if (!closed.get()) onPolicyChanged()
                }
            }
            val callbackRegistered = runCatching {
                connectivity?.registerDefaultNetworkCallback(networkCallback)
                connectivity != null
            }.getOrDefault(false)

            return AutoCloseable {
                if (!closed.compareAndSet(false, true)) return@AutoCloseable
                if (receiverRegistered) {
                    runCatching { context.unregisterReceiver(receiver) }
                }
                if (callbackRegistered) {
                    runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
                }
            }
        }

        internal inline fun confirmInitialCameraPosition(
            actualPosition: CameraPosition?,
            targetPosition: CameraPosition,
            hasTargetLens: Boolean,
            switchAndAwait: () -> CameraPosition?,
        ): Boolean {
            if (actualPosition == targetPosition) return true
            if (!hasTargetLens) return false
            return switchAndAwait() == targetPosition
        }

        internal fun classifyCameraError(failure: Throwable): VoiceCameraException {
            var cursor: Throwable? = failure
            while (cursor != null) {
                when (cursor) {
                    is VoiceCameraException -> return cursor
                    is SecurityException -> return VoiceCameraException(VoiceVideoProblem.CAMERA_DENIED, failure)
                    is CameraAccessException -> {
                        val problem = when (cursor.reason) {
                            CameraAccessException.CAMERA_IN_USE,
                            CameraAccessException.MAX_CAMERAS_IN_USE,
                            -> VoiceVideoProblem.CAMERA_IN_USE
                            else -> VoiceVideoProblem.CAMERA_UNAVAILABLE
                        }
                        return VoiceCameraException(problem, failure)
                    }
                }
                val msg = cursor.message?.lowercase().orEmpty()
                if ("permission" in msg || "denied" in msg) {
                    return VoiceCameraException(VoiceVideoProblem.CAMERA_DENIED, failure)
                }
                if ("in use" in msg || "in_use" in msg || "busy" in msg) {
                    return VoiceCameraException(VoiceVideoProblem.CAMERA_IN_USE, failure)
                }
                cursor = cursor.cause
            }
            return VoiceCameraException(VoiceVideoProblem.CAMERA_UNAVAILABLE, failure)
        }

        internal fun teardownRoomConnection(
            closePolicy: () -> Unit,
            cancelEvents: () -> Unit,
            clearBindings: () -> Unit,
            stopCamera: () -> Boolean,
            disconnectRoom: () -> Unit,
            releaseRoom: () -> Unit,
        ) {
            var firstFailure: Throwable? = null
            fun recordFailure(error: Throwable) {
                if (firstFailure == null) firstFailure = error
            }
            runCatching { closePolicy() }.onFailure(::recordFailure)
            runCatching { cancelEvents() }.onFailure(::recordFailure)
            runCatching { clearBindings() }.onFailure(::recordFailure)
            val cameraStopped = runCatching { stopCamera() }.onFailure(::recordFailure).getOrDefault(false)
            if (!cameraStopped && firstFailure == null) {
                recordFailure(IllegalStateException("local camera shutdown unverified"))
            }
            runCatching { disconnectRoom() }.onFailure(::recordFailure)
            runCatching { releaseRoom() }.onFailure(::recordFailure)
            firstFailure?.let { throw it }
        }

        internal fun mapDisconnectReason(reason: DisconnectReason): VoiceMediaDisconnectReason = when (reason) {
            DisconnectReason.CLIENT_INITIATED -> VoiceMediaDisconnectReason.CLIENT_INITIATED
            DisconnectReason.PARTICIPANT_REMOVED -> VoiceMediaDisconnectReason.PARTICIPANT_REMOVED
            DisconnectReason.ROOM_DELETED,
            DisconnectReason.ROOM_CLOSED,
            -> VoiceMediaDisconnectReason.ROOM_CLOSED
            DisconnectReason.DUPLICATE_IDENTITY -> VoiceMediaDisconnectReason.DUPLICATE_IDENTITY
            else -> VoiceMediaDisconnectReason.CONNECTION_LOST
        }
    }
}
