package io.kodera.android.calls

import android.content.Context
import io.kodera.android.BuildConfig
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.VoiceMediaCallbacks
import io.kodera.android.client.VoiceMediaConnectResult
import io.kodera.android.client.VoiceMediaDisconnectReason
import io.kodera.android.client.VoiceMediaEngine
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.matrixUserOf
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
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.util.LoggingLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Audio-only Voice V1 media adapter over `io.livekit:livekit-android:2.31.x`.
 *
 * Security & privacy invariants:
 * - Isolated strictly inside `:app` (`:domain` and `:client` carry zero LiveKit dependency).
 * - Release builds set `LiveKit.loggingLevel = LoggingLevel.OFF` (zero URL/Matrix ID leakage).
 * - Audio-only V1: `ConnectOptions(autoSubscribe = false, video = false)` — camera is never enabled
 *   and only remote `Track.Kind.AUDIO` publications are selectively subscribed.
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
    ) {
        val released = AtomicBoolean(false)
        @Volatile var remoteAudioPaused = false
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeHandle: ConnectionHandle? = null

    init {
        LiveKit.loggingLevel = if (BuildConfig.DEBUG) LoggingLevel.WARN else LoggingLevel.OFF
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
                adaptiveStream = false,
                dynacast = false,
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
        handle = ConnectionHandle(created, collector)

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
                subscribeExistingAudioOnly(created)
            }
            emitParticipants(created, callbacks)
            // Never capture microphone inside connect(); VoiceCallSession reconciles desired
            // mute/hold/listen-only state on the serial media executor right after connect().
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
        runCatching { handle.room.disconnect() }
        runCatching { handle.room.release() }
    }

    /** Voice V1 selective subscription: subscribe only to remote audio tracks, never video/screen share. */
    private fun subscribeExistingAudioOnly(room: Room) {
        for (remote in room.remoteParticipants.values) {
            for ((publication, _) in remote.audioTrackPublications) {
                if (publication is RemoteTrackPublication && publication.kind == Track.Kind.AUDIO) {
                    runCatching { publication.setSubscribed(true) }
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
                if (publication is RemoteTrackPublication && publication.kind == Track.Kind.AUDIO) {
                    runCatching { publication.setSubscribed(true) }
                }
            }

            is RoomEvent.ParticipantConnected,
            is RoomEvent.ParticipantDisconnected,
            is RoomEvent.TrackMuted,
            is RoomEvent.TrackUnmuted,
            is RoomEvent.TrackUnsubscribed,
            -> emitParticipants(current, callbacks)

            is RoomEvent.TrackSubscribed -> {
                val track = event.track
                if (track is RemoteAudioTrack && handle.remoteAudioPaused) {
                    runCatching { track.setVolume(0.0) }
                }
                emitParticipants(current, callbacks)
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
                subscribeExistingAudioOnly(current)
                applyRemoteAudioVolume(current, handle.remoteAudioPaused)
                callbacks.onReconnected()
                emitParticipants(current, callbacks)
            }

            is RoomEvent.Disconnected -> {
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

    companion object {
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
