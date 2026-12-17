package io.kodera.android.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class VoiceCallSessionTests {

    private val directExecutor = Executor { it.run() }

    private fun ordinaryTarget(id: String = "ch-1", name: String = "Office Hours") = VoiceCallTarget(
        organisationId = "org-1",
        channelId = id,
        channelName = name,
        matrixRoomId = "!$id:team.kodera.io",
        isConfidential = false,
    )

    private fun confidentialTarget() = VoiceCallTarget(
        organisationId = "org-1",
        channelId = "ch-secret",
        channelName = "Secret Voice",
        matrixRoomId = "!secret:team.kodera.io",
        isConfidential = true,
    )

    @Test
    fun joinsOrdinaryChannelObservesSpeakersMuteAndLeavesCleanly() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        var grantCalls = 0
        val session = VoiceCallSession(
            grantProvider = {
                grantCalls++
                RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "lk-jwt", listenOnly = false))
            },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            clockEpochMs = { 10_000L },
        )

        session.join(ordinaryTarget())
        assertEquals(1, grantCalls)
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(10_000L, session.snapshot().connectedAtEpochMs)
        assertFalse(session.snapshot().isMuted)
        assertTrue(media.micEnabled)
        assertEquals(1, bridge.startedCalls.size)
        assertEquals(1, bridge.activeCalls.size)

        // Participants and active speakers update snapshot
        media.callbacks?.onParticipantsChanged(
            listOf(
                VoiceParticipant("@alice:team.kodera.io", "Alice", isLocal = true),
                VoiceParticipant("@bob:team.kodera.io", "Bob", isLocal = false),
            )
        )
        media.callbacks?.onActiveSpeakersChanged(setOf("@bob:team.kodera.io"))
        assertEquals(2, session.snapshot().participants.size)
        assertTrue(session.snapshot().participants.first { it.userId == "@bob:team.kodera.io" }.isSpeaking)

        // Mute / unmute toggles microphone capture
        session.setMuted(true)
        assertTrue(session.snapshot().isMuted)
        assertFalse(media.micEnabled)
        session.setMuted(false)
        assertFalse(session.snapshot().isMuted)
        assertTrue(media.micEnabled)

        // Leave disconnects media and ends Telecom call
        session.leave()
        assertEquals(VoiceSessionPhase.IDLE, session.snapshot().phase)
        assertEquals(1, media.disconnectCalls)
        assertEquals(1, bridge.endedCalls.size)
        session.close()
    }

    @Test
    fun mutingDuringJoiningKeepsMicrophoneDisabledOnConnect() {
        val media = FakeVoiceMediaEngine()
        lateinit var session: VoiceCallSession
        media.onBeforeConnectReturn = {
            // User taps Mute while connect() is still in progress (JOINING phase).
            session.setMuted(true)
        }
        session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue("Desired mute set during JOINING must survive connect", session.snapshot().isMuted)
        assertFalse("Mic hardware must be reconciled OFF before reporting CONNECTED", media.micEnabled)
        session.close()
    }

    @Test
    fun mutingDuringReconnectingKeepsMicrophoneDisabledOnReconnect() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(media.micEnabled)

        // SDK begins reconnecting -> user mutes while RECONNECTING
        media.callbacks?.onReconnecting()
        assertEquals(VoiceSessionPhase.RECONNECTING, session.snapshot().phase)
        assertTrue(media.micEnabled)
        session.setMuted(true)
        assertEquals("Muting during RECONNECTING must preserve RECONNECTING phase", VoiceSessionPhase.RECONNECTING, session.snapshot().phase)
        assertTrue(session.snapshot().isMuted)
        assertFalse("Mic hardware must be disabled IMMEDIATELY during RECONNECTING before onReconnected() fires", media.micEnabled)

        // Simulate SDK silently re-enabling mic during reconnect; session must force it OFF!
        media.micEnabled = true
        media.callbacks?.onReconnected()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(session.snapshot().isMuted)
        assertFalse("Mic must stay disabled after SDK reconnect when user muted during RECONNECTING", media.micEnabled)
        session.close()
    }

    @Test
    fun holdDuringJoiningStaysHeldWithAudioPausedOnConnect() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        lateinit var session: VoiceCallSession
        media.onBeforeConnectReturn = {
            // GSM call holds the voice room while JOINING is still in flight.
            bridge.lastOnHeld?.invoke()
        }
        session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.HELD, session.snapshot().phase)
        assertTrue(session.snapshot().isMuted)
        assertFalse("Mic must be disabled when held during JOINING", media.micEnabled)
        assertTrue("Remote audio must be paused when held during JOINING", media.pausedRemoteAudio)

        // Explicit unhold resumes audio and restores mic
        bridge.lastOnUnhold?.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertFalse(session.snapshot().isMuted)
        assertTrue(media.micEnabled)
        assertFalse(media.pausedRemoteAudio)
        session.close()
    }

    @Test
    fun sdkReconnectWhileHeldPreservesHoldAndPausedAudioUntilUnhold() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        bridge.lastOnHeld?.invoke()
        assertEquals(VoiceSessionPhase.HELD, session.snapshot().phase)
        assertFalse(media.micEnabled)
        assertTrue(media.pausedRemoteAudio)

        // Simulate SDK reconnecting during GSM hold (and potentially resetting remote audio state)
        media.callbacks?.onReconnecting()
        media.pausedRemoteAudio = false
        media.micEnabled = true
        media.callbacks?.onReconnected()

        assertEquals("Must remain HELD after SDK reconnect while GSM call holds it", VoiceSessionPhase.HELD, session.snapshot().phase)
        assertTrue(session.snapshot().isMuted)
        assertFalse("Mic must stay OFF on reconnect while HELD", media.micEnabled)
        assertTrue("Remote audio must be re-paused on reconnect while HELD", media.pausedRemoteAudio)

        // Only explicit unhold restores audio
        bridge.lastOnUnhold?.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(media.micEnabled)
        assertFalse(media.pausedRemoteAudio)
        session.close()
    }

    @Test
    fun delayedCallATeardownNeverDisconnectsNewerCallB() {
        val media = FakeVoiceMediaEngine()
        val queuedMediaOps = mutableListOf<Runnable>()
        val deferredMediaExecutor = Executor { queuedMediaOps += it }
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = deferredMediaExecutor,
        )

        // Start Call A and run its connect
        session.join(ordinaryTarget(id = "ch-a", name = "Room A"))
        while (queuedMediaOps.isNotEmpty()) queuedMediaOps.removeAt(0).run()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        val handleA = media.lastHandle!!

        // Switch immediately to Call B -> queues disconnect(handleA) and connect(B)
        session.join(ordinaryTarget(id = "ch-b", name = "Room B"))
        while (queuedMediaOps.isNotEmpty()) queuedMediaOps.removeAt(0).run()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        val handleB = media.lastHandle!!
        assertTrue(handleA !== handleB)
        assertTrue("Call B handle must still be active", media.activeHandles.contains(handleB))
        assertFalse("Call A handle must be disconnected", media.activeHandles.contains(handleA))

        // Even if a delayed disconnect(handleA) runs after Call B is connected, Call B stays connected!
        media.disconnect(handleA)
        assertTrue("Delayed teardown of Call A must NEVER disconnect Call B", media.activeHandles.contains(handleB))
        session.close()
    }

    @Test
    fun microphonePermissionDeniedJoinsMutedWithBannerAndPublishFailureReflectsMuted() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(
            target = ordinaryTarget(),
            initialMuted = true,
            initialProblem = VoiceCallProblem.MICROPHONE_DENIED,
        )
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue("Denied mic permission must join muted", session.snapshot().isMuted)
        assertFalse("Mic must not be published when permission was denied", media.micEnabled)
        assertEquals(VoiceCallProblem.MICROPHONE_DENIED, session.snapshot().problem)
        session.leave()

        // If mic hardware publish fails on initial connect, snapshot must reflect muted + MICROPHONE_UNAVAILABLE
        media.failInitialMicPublish = true
        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue("Failed initial mic publish must reflect muted state", session.snapshot().isMuted)
        assertEquals(VoiceCallProblem.MICROPHONE_UNAVAILABLE, session.snapshot().problem)
        session.close()
    }

    @Test
    fun disconnectForConfidentialBoundaryEndsMatchingActiveCallOnly() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget(id = "ch-1"))
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)

        // Non-matching channel does not affect active call
        session.disconnectForConfidentialBoundary("org-1", "ch-other")
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(0, media.disconnectCalls)

        // Matching channel becoming confidential disconnects immediately
        session.disconnectForConfidentialBoundary("org-1", "ch-1")
        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, session.snapshot().problem)
        assertEquals(1, media.disconnectCalls)
        session.close()
    }

    @Test
    fun refusesConfidentialChannelFailClosedAndServerE2eeRequired() {
        val media = FakeVoiceMediaEngine()
        var grantCalls = 0
        val session = VoiceCallSession(
            grantProvider = {
                grantCalls++
                RoomAccessOutcome.Failed(RoomAccessFailure.ConfidentialVoiceUnavailable)
            },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        // UI confidential flag stops before grant request
        session.join(confidentialTarget())
        assertEquals(0, grantCalls)
        assertEquals(0, media.connectCalls)
        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, session.snapshot().problem)

        // Server e2ee_required == true stops before connecting
        session.join(ordinaryTarget())
        assertEquals(1, grantCalls)
        assertEquals(0, media.connectCalls)
        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, session.snapshot().problem)
        session.close()
    }

    @Test
    fun gsmHoldPausesAudioWithoutDisconnectingAndUnholdRestoresMic() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(media.micEnabled)
        assertFalse(media.pausedRemoteAudio)

        // Simulate GSM call holding the voice room call
        bridge.lastOnHeld?.invoke()
        assertEquals(VoiceSessionPhase.HELD, session.snapshot().phase)
        assertTrue(session.snapshot().isMuted)
        assertFalse(media.micEnabled)
        assertTrue(media.pausedRemoteAudio)
        assertEquals("GSM hold must not disconnect LiveKit", 0, media.disconnectCalls)

        // GSM call ends -> unhold resumes audio & restores mic
        bridge.lastOnUnhold?.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertFalse(session.snapshot().isMuted)
        assertTrue(media.micEnabled)
        assertFalse(media.pausedRemoteAudio)
        session.close()
    }

    @Test
    fun boundedReconnectRequestsFreshTokenAndStopsOnAuthFailure() {
        val media = FakeVoiceMediaEngine()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var tokenIndex = 0
        var nextFailure: RoomAccessFailure? = null
        val seenTokens = mutableListOf<String>()

        val session = VoiceCallSession(
            grantProvider = {
                val fail = nextFailure
                if (fail != null) {
                    RoomAccessOutcome.Failed(fail)
                } else {
                    val tok = "fresh-jwt-${++tokenIndex}"
                    seenTokens += tok
                    RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", tok, listenOnly = false))
                }
            },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            scheduleDelay = { delayMs, action ->
                scheduled += delayMs to action
                AutoCloseable { }
            },
            randomUnit = { 1.0 },
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(listOf("fresh-jwt-1"), seenTokens)

        // Unexpected connection loss schedules attempt 1 and requests a fresh token
        media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
        assertEquals(VoiceSessionPhase.RECONNECTING, session.snapshot().phase)
        assertEquals(1, session.snapshot().reconnectAttempt)
        assertEquals(1, scheduled.size)
        assertEquals(1_000L, scheduled.last().first)

        // Execute scheduled reconnect -> connects with fresh token #2
        scheduled.removeAt(0).second.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(listOf("fresh-jwt-1", "fresh-jwt-2"), seenTokens)
        assertEquals(0, session.snapshot().reconnectAttempt)

        // Next disconnect encounters 403 -> stops reconnecting immediately!
        nextFailure = RoomAccessFailure.Forbidden
        media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).second.invoke()
        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.FORBIDDEN, session.snapshot().problem)
        assertTrue("Must not schedule another reconnect after 403", scheduled.isEmpty())
        session.close()
    }

    @Test
    fun listenOnlySkipsMicPublishAndIgnoresUnmute() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = true)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(session.snapshot().isListenOnly)
        assertTrue(session.snapshot().isMuted)
        assertFalse(media.micEnabled)

        session.setMuted(false)
        assertTrue(session.snapshot().isMuted)
        assertFalse(media.micEnabled)
        session.close()
    }

    @Test
    fun matrixUserOfExtractsUserIdFromDeviceIdentity() {
        assertEquals("@alice:team.kodera.io", matrixUserOf("@alice:team.kodera.io|DEV123"))
        assertEquals("@bob:team.kodera.io", matrixUserOf("@bob:team.kodera.io"))
        assertNull(matrixUserOf("invalid-identity"))
        assertNull(matrixUserOf("@:missing"))
    }

    @Test
    fun defaultPreferredRouteFollowsR7Policy() {
        assertEquals(
            VoiceAudioRoute.SPEAKER,
            VoiceCallSession.defaultPreferredRoute(setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)),
        )
        assertEquals(
            VoiceAudioRoute.WIRED_HEADSET,
            VoiceCallSession.defaultPreferredRoute(setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.WIRED_HEADSET)),
        )
        assertEquals(
            VoiceAudioRoute.BLUETOOTH,
            VoiceCallSession.defaultPreferredRoute(
                setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.WIRED_HEADSET, VoiceAudioRoute.BLUETOOTH),
            ),
        )
    }

    @Test
    fun muteArrivingMidReconnectReconciliationForcesMicOffBeforeConnected() {
        val media = FakeVoiceMediaEngine()
        lateinit var session: VoiceCallSession
        session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(media.micEnabled)
        assertFalse("connect() must never receive publishMicrophone = true", media.everReceivedPublishMicTrueInConnect)

        // SDK reconnects; user taps Mute WHILE setMicrophoneEnabled(true) is executing during reconciliation!
        media.callbacks?.onReconnecting()
        var triggeredMuteMidReconcile = false
        media.onSetMicCall = { enabled ->
            if (enabled && !triggeredMuteMidReconcile) {
                triggeredMuteMidReconcile = true
                session.setMuted(true)
            }
        }
        media.callbacks?.onReconnected()

        assertTrue("Expected mute hook to fire mid-reconciliation", triggeredMuteMidReconcile)
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue("Snapshot must reflect muted after mid-reconcile mute", session.snapshot().isMuted)
        assertFalse("Reconciliation loop must force mic hardware OFF before reporting CONNECTED", media.micEnabled)
        session.close()
    }

    @Test
    fun failedMicDisableOnMuteOrHoldFailsClosedByDisconnectingMedia() {
        // (a) Mute fails to disable mic -> must disconnect media and end with UNAVAILABLE (never claim muted!)
        val mediaMute = FakeVoiceMediaEngine()
        val sessionMute = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = mediaMute,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )
        sessionMute.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, sessionMute.snapshot().phase)

        mediaMute.failDisableMic = true
        sessionMute.setMuted(true)
        assertEquals(VoiceSessionPhase.ENDED, sessionMute.snapshot().phase)
        assertEquals(VoiceCallProblem.UNAVAILABLE, sessionMute.snapshot().problem)
        assertTrue("Media handle must be disconnected fail-closed when mic disable fails on mute", mediaMute.activeHandles.isEmpty())
        assertTrue(mediaMute.disconnectCalls >= 1)
        sessionMute.close()

        // (b) Hold fails to disable mic -> must disconnect media and end with UNAVAILABLE (never stay HELD with live mic!)
        val mediaHold = FakeVoiceMediaEngine()
        val bridgeHold = FakeVoiceBridge()
        val sessionHold = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = mediaHold,
            systemBridge = bridgeHold,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )
        sessionHold.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, sessionHold.snapshot().phase)

        mediaHold.failDisableMic = true
        bridgeHold.lastOnHeld?.invoke()
        assertEquals(VoiceSessionPhase.ENDED, sessionHold.snapshot().phase)
        assertEquals(VoiceCallProblem.UNAVAILABLE, sessionHold.snapshot().problem)
        assertTrue("Media handle must be disconnected fail-closed when mic disable fails on hold", mediaHold.activeHandles.isEmpty())
        assertTrue(mediaHold.disconnectCalls >= 1)
        sessionHold.close()
    }

    @Test
    fun terminalDisconnectDuringConnectCannotResurrectCallAsConnected() {
        val media = FakeVoiceMediaEngine()
        media.onBeforeConnectReturn = {
            // Remote server removes participant BEFORE connect() returns!
            media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.PARTICIPANT_REMOVED)
        }
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(
            "Terminal disconnect during connect() must NOT be resurrected as CONNECTED",
            VoiceSessionPhase.ENDED,
            session.snapshot().phase,
        )
        assertEquals(VoiceCallProblem.REMOVED, session.snapshot().problem)
        assertTrue("Handle returned from connect() must be disconnected immediately", media.activeHandles.isEmpty())
        assertTrue(media.disconnectCalls >= 1)
        session.close()
    }

    @Test
    fun audioRouteWaitsForSystemAcceptanceAndOutgoingFailureShowsUnavailableBanner() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        val initialRoute = session.snapshot().audioRoute
        assertEquals(VoiceAudioRoute.SPEAKER, initialRoute)

        // Requesting Bluetooth route must NOT optimistically overwrite audioRoute before system accepts it!
        session.setAudioRoute(VoiceAudioRoute.BLUETOOTH)
        assertEquals(listOf(VoiceAudioRoute.BLUETOOTH), bridge.requestedRoutes)
        assertEquals(
            "Displayed audio route must remain unchanged until system callback accepts it",
            VoiceAudioRoute.SPEAKER,
            session.snapshot().audioRoute,
        )

        // Once Telecom/system accepts via onRouteChanged, snapshot reflects the accepted route.
        bridge.lastOnRouteChanged?.invoke(
            VoiceAudioRoute.BLUETOOTH,
            setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE, VoiceAudioRoute.BLUETOOTH),
        )
        assertEquals(VoiceAudioRoute.BLUETOOTH, session.snapshot().audioRoute)

        // Telecom outgoing refusal fires onFailedFromSystem -> shows UNAVAILABLE ended banner!
        bridge.lastOnFailedFromSystem?.invoke()
        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.UNAVAILABLE, session.snapshot().problem)
        session.close()
    }

    private class FakeVoiceMediaEngine : VoiceMediaEngine {
        var connectCalls = 0
        var disconnectCalls = 0
        var micEnabled = false
        var pausedRemoteAudio = false
        var callbacks: VoiceMediaCallbacks? = null
        var lastHandle: Any? = null
        val activeHandles = LinkedHashSet<Any>()
        var onBeforeConnectReturn: (() -> Unit)? = null
        var onSetMicCall: ((Boolean) -> Unit)? = null
        var failInitialMicPublish = false
        var failDisableMic = false
        var everReceivedPublishMicTrueInConnect = false

        override fun connect(
            grant: RoomGrant,
            publishMicrophone: Boolean,
            callbacks: VoiceMediaCallbacks,
        ): VoiceMediaConnectResult {
            connectCalls++
            if (publishMicrophone) everReceivedPublishMicTrueInConnect = true
            val handle = Any()
            lastHandle = handle
            activeHandles += handle
            micEnabled = false
            pausedRemoteAudio = false
            this.callbacks = callbacks
            onBeforeConnectReturn?.invoke()
            return VoiceMediaConnectResult(handle = handle, microphonePublished = false)
        }

        override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean {
            if (!activeHandles.contains(handle)) return false
            onSetMicCall?.invoke(enabled)
            if (enabled && failInitialMicPublish) return false
            if (!enabled && failDisableMic) return false
            micEnabled = enabled
            return true
        }

        override fun setRemoteAudioPaused(handle: Any, paused: Boolean) {
            if (!activeHandles.contains(handle)) return
            pausedRemoteAudio = paused
        }

        override fun disconnect(handle: Any) {
            if (!activeHandles.remove(handle)) return
            disconnectCalls++
            if (lastHandle === handle) {
                micEnabled = false
                pausedRemoteAudio = false
            }
        }
    }

    private class FakeVoiceBridge : VoiceSystemCallBridge {
        val startedCalls = mutableListOf<String>()
        val activeCalls = mutableListOf<String>()
        val endedCalls = mutableListOf<String>()
        val requestedRoutes = mutableListOf<VoiceAudioRoute>()
        var lastOnHeld: (() -> Unit)? = null
        var lastOnUnhold: (() -> Unit)? = null
        var lastOnRouteChanged: ((VoiceAudioRoute, Set<VoiceAudioRoute>) -> Unit)? = null
        var lastOnFailedFromSystem: (() -> Unit)? = null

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
            startedCalls += callId
            lastOnHeld = onHeld
            lastOnUnhold = onUnhold
            lastOnRouteChanged = onRouteChanged
            lastOnFailedFromSystem = onFailedFromSystem
        }

        override fun markVoiceRoomCallActive(callId: String) {
            activeCalls += callId
        }

        override fun setVoiceRoomAudioRoute(callId: String, route: VoiceAudioRoute) {
            requestedRoutes += route
        }

        override fun endVoiceRoomCall(callId: String) {
            endedCalls += callId
        }
    }
}
