package io.kodera.android.calls

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class LiveKitVideoBinding(
    val room: Room,
    val track: VideoTrack,
)

/**
 * Voice + Camera V1 media adapter over `io.livekit:livekit-android:2.31.x`.
 *
 * Security & privacy invariants:
 * - Isolated strictly inside `:app` (`:domain` and `:client` carry zero LiveKit dependency).
 * - Release builds set `LiveKit.loggingLevel = LoggingLevel.OFF` (zero URL/Matrix ID leakage).
 * - Camera ALWAYS starts OFF (`ConnectOptions(autoSubscribe = false, audio = false, video = false)`).
 * - Screen share is strictly receive-only in V1 (local screen-share publishing is never invoked).
 * - Selectively subscribes to remote audio and remote video (camera + screen share), pausing
 *   remote video subscriptions when backgrounded without PiP or when Data Saver is active.
 * - Uses [NoAudioHandler] so Telecom's managed `Connection` owns audio focus and routing cleanly.
 * - Every connection is bound to an isolated [ConnectionHandle] so delayed teardown of Call A
 *   can never disconnect or disturb a newer Call B.
 * - Refuses to connect if [RoomGrant.e2eeRequired] is true (defense in depth for D-G5 / R2).
 */
class LiveKitMediaEngine(
    context: Context,
) : VoiceMediaEngine {

    private class ConnectionHandle(
        val room: Room,
        val eventJob: Job,
        val callbacks: VoiceMediaCallbacks,
    ) {
        val released = AtomicBoolean(false)
        @Volatile var remoteAudioPaused = false
        @Volatile var videoSubscriptionsPaused = false
        val videoBindings = ConcurrentHashMap<String, LiveKitVideoBinding>()
    }

    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeHandle: ConnectionHandle? = null

    init {
        LiveKit.loggingLevel = if (BuildConfig.DEBUG) LoggingLevel.WARN else LoggingLevel.OFF
    }

    /** Resolves the active LiveKit room and video track for [feedKey] for Compose rendering. */
    internal fun resolveVideoBinding(feedKey: String): LiveKitVideoBinding? {
        val handle = synchronized(lock) { activeHandle } ?: return null
        if (handle.released.get()) return null
        return handle.videoBindings[feedKey]
    }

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

        lateinit var handle: ConnectionHandle
        val collector = scope.launch {
            created.events.collect { event ->
                if (!handle.released.get()) {
                    handleRoomEvent(handle, event, callbacks)
                }
            }
        }
        handle = ConnectionHandle(created, collector, callbacks)

        val previousHandle = synchronized(lock) {
            activeHandle.also { activeHandle = handle }
        }
        if (previousHandle != null) {
            releaseHandle(previousHandle)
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
        val typed = handle as? ConnectionHandle ?: return false
        if (typed.released.get()) return false
        if (!enabled) {
            return runCatching {
                runBlocking(Dispatchers.IO) {
                    if (typed.released.get()) return@runBlocking true
                    stopAndUnpublishLocalCamera(typed.room)
                    emitVideoFeeds(typed, typed.callbacks)
                    true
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
                    if (activeTrack != null && activeTrack.options.position != targetPosition) {
                        runCatching { activeTrack.switchCamera(position = targetPosition) }
                    }
                }
                emitVideoFeeds(typed, typed.callbacks)
                published
            }
        } catch (failure: Throwable) {
            throw classifyCameraError(failure)
        }
    }

    override fun flipCamera(handle: Any): Boolean {
        val typed = handle as? ConnectionHandle ?: return false
        if (typed.released.get()) return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                if (typed.released.get()) return@runBlocking false
                val local = typed.room.localParticipant
                val track = local.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
                    ?: return@runBlocking false
                val nextPosition = if (track.options.position == CameraPosition.BACK) {
                    CameraPosition.FRONT
                } else {
                    CameraPosition.BACK
                }
                track.switchCamera(position = nextPosition)
                local.videoTrackCaptureDefaults = local.videoTrackCaptureDefaults.copy(position = nextPosition)
                emitVideoFeeds(typed, typed.callbacks)
                true
            }
        }.getOrDefault(false)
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
        if (!handle.released.compareAndSet(false, true)) return
        handle.eventJob.cancel()
        handle.videoBindings.clear()
        runCatching {
            runBlocking(Dispatchers.IO) {
                stopAndUnpublishLocalCamera(handle.room)
            }
        }
        runCatching { handle.room.disconnect() }
        runCatching { handle.room.release() }
    }

    private suspend fun stopAndUnpublishLocalCamera(room: Room) {
        val local = room.localParticipant
        runCatching { local.setCameraEnabled(false) }
        val track = local.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
        if (track != null) {
            runCatching { track.stopCapture() }
            runCatching { local.unpublishTrack(track, stopOnUnpublish = true) }
        }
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
                handle.videoBindings.clear()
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
        val nextBindings = HashMap<String, LiveKitVideoBinding>()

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
                val key = publication.sid.takeIf { it.isNotBlank() }
                    ?: "${if (isLocal) "local" else userId}:${source.name}"
                val isMirrored = isLocal &&
                    source == VoiceVideoSource.CAMERA &&
                    ((videoTrack as? LocalVideoTrack)?.options?.position ?: CameraPosition.FRONT) == CameraPosition.FRONT
                feeds += VoiceVideoFeed(
                    key = key,
                    userId = userId,
                    source = source,
                    isLocal = isLocal,
                    isMirrored = isMirrored,
                )
                nextBindings[key] = LiveKitVideoBinding(room = current, track = videoTrack)
            }
        }

        collectParticipantVideos(current.localParticipant, isLocal = true)
        if (!handle.videoSubscriptionsPaused && !isDataSaverActive()) {
            for (remote in current.remoteParticipants.values) {
                collectParticipantVideos(remote, isLocal = false)
            }
        }

        handle.videoBindings.clear()
        handle.videoBindings.putAll(nextBindings)
        callbacks.onVideoFeedsChanged(sortVoiceVideoFeeds(feeds))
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

    companion object {
        internal val CELLULAR_CAPTURE_540P_24FPS = VideoCaptureParameter(width = 960, height = 540, maxFps = 24)

        internal fun isSupportedVideoSource(source: Track.Source): Boolean =
            source == Track.Source.CAMERA || source == Track.Source.SCREEN_SHARE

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
