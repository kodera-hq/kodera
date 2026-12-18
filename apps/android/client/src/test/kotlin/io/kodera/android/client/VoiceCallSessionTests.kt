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

    @Test
    fun cameraStartsOffAndIsNeverCarriedAcrossRooms() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget(id = "ch-1", name = "Room 1"))
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceCameraFacing.FRONT, session.snapshot().cameraFacing)
        assertFalse(media.cameraEnabled)

        // Camera enabled on Room 1 -> flip to BACK -> switch to Room 2 resets OFF & FRONT
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
        assertTrue(media.cameraEnabled)
        assertEquals(listOf(true), bridge.videoActiveUpdates)

        // Flip to back camera
        session.flipCamera()
        assertEquals(VoiceCameraFacing.BACK, session.snapshot().cameraFacing)
        assertEquals(VoiceCameraFacing.BACK, media.cameraFacing)

        // Switch to Room 2: camera MUST reset to OFF and front lens, and old handle camera stopped!
        session.join(ordinaryTarget(id = "ch-2", name = "Room 2"))
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceCameraFacing.FRONT, session.snapshot().cameraFacing)
        assertFalse("Camera must NEVER carry across rooms", media.cameraEnabled)
        assertTrue("Old room camera capture must stop on room switch", media.cameraDisableCalls >= 1)
        assertFalse(bridge.videoActiveUpdates.last())

        // Leave also stops camera cleanly
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
        session.leave()
        assertEquals(VoiceSessionPhase.IDLE, session.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertFalse(media.cameraEnabled)
        session.close()
    }

    @Test
    fun listenOnlyRefusesCameraAndRevokingPublishPermissionStopsActiveCamera() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        var listenOnly = true
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = listenOnly)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        // Listen-only grant refuses camera enable fail-closed
        session.join(ordinaryTarget(id = "ch-ro", name = "Town Hall"))
        assertTrue(session.snapshot().isListenOnly)
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertFalse(media.cameraEnabled)

        // Join writable room, enable camera, then server revokes canPublish mid-call
        listenOnly = false
        session.join(ordinaryTarget(id = "ch-rw", name = "Team"))
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
        assertTrue(media.cameraEnabled)

        media.callbacks?.onPublishPermissionChanged(canPublish = false)
        assertTrue(session.snapshot().isListenOnly)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertFalse("Revoking publish rights must stop camera capture immediately", media.cameraEnabled)
        assertFalse(bridge.videoActiveUpdates.last())
        session.close()
    }

    @Test
    fun videoFeedSortingSpotlightAndPinningMatchWebContract() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
        val localCam = VoiceVideoFeed("k-local", "@alice:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = true, isMirrored = true)
        val remoteCamB = VoiceVideoFeed("k-bob", "@bob:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = false, isMirrored = false)
        val remoteCamC = VoiceVideoFeed("k-carol", "@carol:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = false, isMirrored = false)
        val remoteScreen = VoiceVideoFeed("k-screen", "@bob:team.kodera.io", VoiceVideoSource.SCREEN_SHARE, isLocal = false, isMirrored = false)

        // Feed sort order: shared screens first -> remote cameras -> local camera last
        media.callbacks?.onVideoFeedsChanged(listOf(localCam, remoteCamC, remoteScreen, remoteCamB))
        assertEquals(
            listOf("k-screen", "k-bob", "k-carol", "k-local"),
            session.snapshot().videos.map { it.key },
        )
        assertTrue(session.snapshot().hasActiveRemoteVideo)
        // Spotlight defaults to first shared screen when nothing is pinned
        assertEquals("k-screen", session.snapshot().spotlightFeed?.key)

        // Pinning another feed overrides spotlight
        session.setPinnedVideo("k-carol")
        assertEquals("k-carol", session.snapshot().spotlightFeed?.key)

        // Removing pinned feed clears pinnedVideoKey and falls back to shared screen
        media.callbacks?.onVideoFeedsChanged(listOf(localCam, remoteScreen, remoteCamB))
        assertNull(session.snapshot().pinnedVideoKey)
        assertEquals("k-screen", session.snapshot().spotlightFeed?.key)

        // Removing shared screen returns to grid mode (spotlight == null)
        media.callbacks?.onVideoFeedsChanged(listOf(localCam, remoteCamB))
        assertNull(session.snapshot().spotlightFeed)
        session.close()
    }

    @Test
    fun cameraErrorsAndVideoSubscriptionPauseAreHandledCleanly() {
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

        // Permission denied surfaces CAMERA_DENIED banner without crashing
        session.reportCameraPermissionDenied()
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceVideoProblem.CAMERA_DENIED, session.snapshot().videoProblem)

        // Hardware CAMERA_IN_USE reverts camera to OFF and downgrades Telecom video state
        media.cameraException = VoiceCameraException(VoiceVideoProblem.CAMERA_IN_USE)
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceVideoProblem.CAMERA_IN_USE, session.snapshot().videoProblem)
        assertFalse(bridge.videoActiveUpdates.last())

        // Video subscription pause/resume forwards to media engine
        session.setVideoSubscriptionsPaused(true)
        assertTrue(media.videoSubscriptionsPaused)
        session.setVideoSubscriptionsPaused(false)
        assertFalse(media.videoSubscriptionsPaused)
        session.close()
    }

    @Test
    fun connectionLostRejoinResetsCameraOffAndDowngradesFgs() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        var scheduledAction: (() -> Unit)? = null
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            scheduleDelay = { _, action ->
                scheduledAction = action
                AutoCloseable { scheduledAction = null }
            },
        )

        session.join(ordinaryTarget())
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
        assertEquals(1, media.cameraEnableCalls)
        assertEquals(listOf(true), bridge.videoActiveUpdates)

        // Simulate actual media disconnect (CONNECTION_LOST)
        media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
        assertEquals(VoiceSessionPhase.RECONNECTING, session.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceCameraFacing.FRONT, session.snapshot().cameraFacing)
        assertFalse("FGS must be downgraded immediately on CONNECTION_LOST", bridge.videoActiveUpdates.last())

        // Execute scheduled reconnect -> replacement connection MUST land with camera OFF!
        val reconnect = scheduledAction
        assertTrue("Reconnect must be scheduled", reconnect != null)
        reconnect!!.invoke()

        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertFalse("Camera must NEVER auto-republish on rejoin", media.cameraEnabled)
        assertEquals("0 automatic camera starts allowed on rejoin", 1, media.cameraEnableCalls)
        session.close()
    }

    @Test
    fun failedCameraDisableFailsClosedByDisconnectingHandle() {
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
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)

        // Engine fails to verify camera hardware shutdown
        media.failDisableCamera = true
        session.setCameraEnabled(false)

        assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)
        assertEquals(VoiceCallProblem.UNAVAILABLE, session.snapshot().problem)
        assertEquals(VoiceVideoProblem.CAMERA_UNAVAILABLE, session.snapshot().videoProblem)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals("Handle must be disconnected immediately on unverified camera shutdown", 1, media.disconnectCalls)
        assertFalse(bridge.videoActiveUpdates.last())
        session.close()
    }

    @Test
    fun leaveAndHoldMidReconciliationAbortCameraStart() {
        // Case 1: leave() arrives mid-reconciliation (during microphone sync) -> 0 camera starts
        val mediaLeave = FakeVoiceMediaEngine()
        lateinit var sessionLeave: VoiceCallSession
        sessionLeave = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = mediaLeave,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )
        sessionLeave.join(ordinaryTarget())
        mediaLeave.onSetMicCall = {
            mediaLeave.onSetMicCall = null
            sessionLeave.leave()
        }
        sessionLeave.setCameraEnabled(true)
        assertEquals(VoiceSessionPhase.IDLE, sessionLeave.snapshot().phase)
        assertEquals("leave() mid-reconciliation must prevent camera start", 0, mediaLeave.cameraEnableCalls)
        sessionLeave.close()

        // Case 2: GSM onHold() arrives mid-reconciliation (during microphone sync) -> 0 camera starts
        val mediaHold = FakeVoiceMediaEngine()
        lateinit var sessionHold: VoiceCallSession
        sessionHold = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = mediaHold,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )
        sessionHold.join(ordinaryTarget())
        mediaHold.onSetMicCall = {
            mediaHold.onSetMicCall = null
            sessionHold.onHold()
        }
        sessionHold.setCameraEnabled(true)
        assertEquals(VoiceSessionPhase.HELD, sessionHold.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, sessionHold.snapshot().cameraState)
        assertEquals("GSM hold mid-reconciliation must prevent camera start", 0, mediaHold.cameraEnableCalls)
        sessionHold.close()
    }

    @Test
    fun permissionRevocationDuringConnectIsNotOverwrittenByWritableGrant() {
        val media = FakeVoiceMediaEngine()
        media.onBeforeConnectReturn = {
            // Live SDK revokes publish permission synchronously before connect() returns!
            media.callbacks?.onPublishPermissionChanged(canPublish = false)
        }
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue("SDK revocation during connect must not be overwritten by writable grant", session.snapshot().isListenOnly)
        assertTrue(session.snapshot().isMuted)
        assertFalse(media.micEnabled)

        // Subsequent camera enable must be rejected with 0 captures
        session.setCameraEnabled(true)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(0, media.cameraEnableCalls)
        session.close()
    }

    @Test
    fun rejectedFgsCameraPromotionPreventsHardwareCapture() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge().apply { nextVideoActiveResult = VoiceFgsCameraResult.DENIED }
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        session.setCameraEnabled(true)

        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(VoiceVideoProblem.CAMERA_DENIED, session.snapshot().videoProblem)
        assertEquals("Hardware camera must NEVER start when FGS promotion is denied", 0, media.cameraEnableCalls)
        session.close()
    }

    @Test
    fun stalePipActionsAndCameraPermissionTokensCannotAffectNewCall() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        var seq = 0
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            callIdGenerator = { "call-${++seq}" },
        )

        session.join(ordinaryTarget(id = "ch-1", name = "Room 1"))
        val call1Id = session.snapshot().callId!!
        val call1Gen = session.snapshot().callGeneration
        val call1Epoch = session.snapshot().connectionEpoch

        // Switch to Room 2 (call-2)
        session.join(ordinaryTarget(id = "ch-2", name = "Room 2"))
        val call2Id = session.snapshot().callId!!
        assertTrue(call1Id != call2Id)

        // Stale PiP mute & leave for call-1 must NOT touch call-2
        session.toggleMuteForCall(call1Id)
        assertFalse("Stale PiP mute for call-1 must not mute call-2", session.snapshot().isMuted)
        session.leaveCall(call1Id)
        assertEquals("Stale PiP leave for call-1 must not end call-2", VoiceSessionPhase.CONNECTED, session.snapshot().phase)

        // Stale camera permission grant & denial from call-1 must NOT touch call-2
        session.setCameraEnabledForCall(call1Id, call1Gen, call1Epoch, true)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertEquals(0, media.cameraEnableCalls)

        session.reportCameraPermissionDeniedForCall(call1Id, call1Gen, call1Epoch)
        assertNull("Stale camera denial from call-1 must not show banner on call-2", session.snapshot().videoProblem)

        // Valid call-2 PiP mute & leave work cleanly
        session.toggleMuteForCall(call2Id)
        assertTrue(session.snapshot().isMuted)
        session.leaveCall(call2Id)
        assertEquals(VoiceSessionPhase.IDLE, session.snapshot().phase)
        session.close()
    }

    @Test
    fun midMuteReconciliationInvalidationStopsAlreadyRunningCameraAndNormalMuteDoesNotRepromote() {
        fun verifyMidMuteInvalidation(trigger: (VoiceCallSession, FakeVoiceMediaEngine) -> Unit) {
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
            session.setCameraEnabled(true)
            assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
            assertTrue(media.cameraEnabled)
            val enableCallsBeforeMute = media.cameraEnableCalls
            val fgsUpdatesBeforeMute = bridge.videoActiveUpdates.size

            // Normal unrelated mute reconciliation must NOT re-call setCameraEnabled(true) or re-promote FGS!
            session.setMuted(true)
            assertEquals("Mute toggle must not re-enable already active camera", enableCallsBeforeMute, media.cameraEnableCalls)
            assertEquals("Mute toggle must not re-promote already active FGS", fgsUpdatesBeforeMute, bridge.videoActiveUpdates.size)
            assertEquals(VoiceCameraState.ON, session.snapshot().cameraState)
            assertTrue(media.cameraEnabled)

            // Now deliver the invalidation trigger mid-reconciliation (during microphone sync) while camera is ALREADY ON!
            val disablesBefore = media.cameraDisableCalls
            media.onSetMicCall = {
                media.onSetMicCall = null
                trigger(session, media)
            }
            session.setMuted(false)
            assertTrue("Already-running camera MUST invoke disableCamera when invalidated mid-reconciliation", media.cameraDisableCalls > disablesBefore)
            assertFalse("Engine camera must be OFF after mid-reconciliation invalidation", media.cameraEnabled)
            assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
            assertFalse("FGS must be downgraded after mid-reconciliation invalidation", bridge.videoActiveUpdates.last())
            session.close()
        }

        // 1. GSM hold arrives mid-mute-reconciliation while camera is ON
        verifyMidMuteInvalidation { session, _ -> session.onHold() }
        // 2. Explicit camera OFF arrives mid-mute-reconciliation while camera is ON
        verifyMidMuteInvalidation { session, _ -> session.setCameraEnabled(false) }
        // 3. Server publish revocation arrives mid-mute-reconciliation while camera is ON
        verifyMidMuteInvalidation { _, media -> media.callbacks?.onPublishPermissionChanged(canPublish = false) }
        // 4. Camera permission denial arrives mid-mute-reconciliation while camera is ON
        verifyMidMuteInvalidation { session, _ -> session.reportCameraPermissionDenied() }
    }

    @Test
    fun cameraPermissionTokenIsInvalidatedAcrossConnectionLostAndRejoin() {
        val media = FakeVoiceMediaEngine()
        val bridge = FakeVoiceBridge()
        var scheduledAction: (() -> Unit)? = null
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            systemBridge = bridge,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            scheduleDelay = { _, action ->
                scheduledAction = action
                AutoCloseable { scheduledAction = null }
            },
        )

        session.join(ordinaryTarget())
        // Capture permission token before CONNECTION_LOST
        val snapBeforeDisconnect = session.snapshot()
        val callId = snapBeforeDisconnect.callId!!
        val callGen = snapBeforeDisconnect.callGeneration
        val epochBeforeDisconnect = snapBeforeDisconnect.connectionEpoch

        // Simulate CONNECTION_LOST
        media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
        assertEquals(VoiceSessionPhase.RECONNECTING, session.snapshot().phase)
        assertTrue(session.snapshot().connectionEpoch > epochBeforeDisconnect)

        // Deliver original pre-disconnect camera permission grant while reconnecting
        session.setCameraEnabledForCall(callId, callGen, epochBeforeDisconnect, true)

        // Complete rejoin -> MUST land with camera OFF and 0 engine camera starts!
        scheduledAction!!.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertEquals(VoiceCameraState.OFF, session.snapshot().cameraState)
        assertFalse(media.cameraEnabled)
        assertEquals("Pre-disconnect camera permission token must produce 0 camera starts", 0, media.cameraEnableCalls)
        session.close()
    }

    @Test
    fun lateVideoFeedsFromOldConnectionHandleCannotInjectLocalFeedAndOffResetsFacing() {
        val media = FakeVoiceMediaEngine()
        var scheduledAction: (() -> Unit)? = null
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
            scheduleDelay = { _, action ->
                scheduledAction = action
                AutoCloseable { scheduledAction = null }
            },
        )

        session.join(ordinaryTarget())
        val oldCallbacks = media.callbacks!!
        session.setCameraEnabled(true)
        session.flipCamera()
        assertEquals(VoiceCameraFacing.BACK, session.snapshot().cameraFacing)

        // Turning camera OFF resets cameraFacing back to FRONT
        session.setCameraEnabled(false)
        assertEquals(VoiceCameraFacing.FRONT, session.snapshot().cameraFacing)

        // Reconnect onto replacement handle (camera OFF)
        media.callbacks?.onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
        scheduledAction!!.invoke()
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        assertTrue(session.snapshot().videos.isEmpty())

        // Late onVideoFeedsChanged from old connection handle MUST NOT inject any feed!
        val staleLocalFeed = VoiceVideoFeed("stale-cam", "@alice:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = true, isMirrored = true)
        oldCallbacks.onVideoFeedsChanged(listOf(staleLocalFeed))
        assertTrue("Stale handle video callback must be fenced", session.snapshot().videos.isEmpty())
        session.close()
    }

    @Test
    fun toggleMuteForCallIsIgnoredDuringGsmHold() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        val callId = session.snapshot().callId!!
        session.setMuted(true)
        assertTrue(session.snapshot().isMuted)

        // GSM hold -> PiP mute toggle while HELD must NOT flip localMuted back to false!
        session.onHold()
        assertEquals(VoiceSessionPhase.HELD, session.snapshot().phase)
        session.toggleMuteForCall(callId)
        session.onUnhold()
        assertTrue("PiP mute toggle during GSM hold must not unmute a muted user", session.snapshot().isMuted)
        assertFalse(media.micEnabled)
        session.close()
    }

    @Test
    fun liveDataSaverPolicyChangeReconcilesSubscriptionsAndFlipRequiresHardwareConfirmation() {
        val media = FakeVoiceMediaEngine()
        val session = VoiceCallSession(
            grantProvider = { RoomAccessOutcome.Granted(RoomGrant("wss://team.kodera.io", "jwt", listenOnly = false)) },
            mediaEngine = media,
            workerExecutor = directExecutor,
            mediaExecutor = directExecutor,
        )

        session.join(ordinaryTarget())
        val initialSubCalls = media.videoSubscriptionCalls

        // Live Data Saver change triggers serialized subscription refresh even when paused flag is unchanged
        media.callbacks?.onVideoSubscriptionPolicyChanged()
        assertEquals(initialSubCalls + 1, media.videoSubscriptionCalls)

        // Flip camera when hardware cannot confirm switch -> facing stays FRONT
        session.setCameraEnabled(true)
        media.confirmFlip = false
        session.flipCamera()
        assertEquals(VoiceCameraFacing.FRONT, session.snapshot().cameraFacing)

        // Flip camera when hardware confirms BACK -> facing updates to BACK
        media.confirmFlip = true
        session.flipCamera()
        assertEquals(VoiceCameraFacing.BACK, session.snapshot().cameraFacing)
        session.close()
    }

    private class FakeVoiceMediaEngine : VoiceMediaEngine {
        var connectCalls = 0
        var disconnectCalls = 0
        var micEnabled = false
        var pausedRemoteAudio = false
        var cameraEnabled = false
        var cameraFacing = VoiceCameraFacing.FRONT
        var cameraEnableCalls = 0
        var cameraDisableCalls = 0
        var failDisableCamera = false
        var confirmFlip = true
        var videoSubscriptionsPaused = false
        var videoSubscriptionCalls = 0
        var cameraException: VoiceCameraException? = null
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
            cameraEnabled = false
            cameraFacing = VoiceCameraFacing.FRONT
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

        override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean {
            if (!activeHandles.contains(handle)) return !enabled
            if (!enabled) {
                cameraDisableCalls++
                if (failDisableCamera) return false
                cameraEnabled = false
                return true
            }
            cameraEnableCalls++
            cameraException?.let { throw it }
            cameraFacing = facing
            cameraEnabled = true
            return true
        }

        override fun flipCamera(handle: Any): VoiceCameraFacing? {
            if (!activeHandles.contains(handle) || !cameraEnabled || !confirmFlip) return null
            cameraFacing = if (cameraFacing == VoiceCameraFacing.FRONT) VoiceCameraFacing.BACK else VoiceCameraFacing.FRONT
            return cameraFacing
        }

        override fun setVideoSubscriptionsPaused(handle: Any, paused: Boolean) {
            if (!activeHandles.contains(handle)) return
            videoSubscriptionCalls++
            videoSubscriptionsPaused = paused
        }

        override fun disconnect(handle: Any) {
            if (!activeHandles.remove(handle)) return
            disconnectCalls++
            if (lastHandle === handle) {
                micEnabled = false
                pausedRemoteAudio = false
                cameraEnabled = false
            }
        }
    }

    private class FakeVoiceBridge : VoiceSystemCallBridge {
        val startedCalls = mutableListOf<String>()
        val activeCalls = mutableListOf<String>()
        val endedCalls = mutableListOf<String>()
        val requestedRoutes = mutableListOf<VoiceAudioRoute>()
        val videoActiveUpdates = mutableListOf<Boolean>()
        var nextVideoActiveResult = VoiceFgsCameraResult.GRANTED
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

        override fun setVoiceRoomVideoActive(callId: String, videoActive: Boolean): VoiceFgsCameraResult {
            videoActiveUpdates += videoActive
            return if (videoActive) nextVideoActiveResult else VoiceFgsCameraResult.GRANTED
        }

        override fun endVoiceRoomCall(callId: String) {
            endedCalls += callId
        }
    }

    @Test
    fun leaveAndSessionEndDuringInFlightConnectPropagateStaleDisconnectFailure() {
        for (mode in listOf("EXPLICIT_LEAVE", "PIP_LEAVE_CALL", "SESSION_END")) {
            val connectEntered = java.util.concurrent.CountDownLatch(1)
            val releaseConnect = java.util.concurrent.CountDownLatch(1)
            val disconnectAttempted = java.util.concurrent.atomic.AtomicInteger(0)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    connectEntered.countDown()
                    assertTrue(releaseConnect.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectAttempted.incrementAndGet()
                    throw IllegalStateException("stale connect disconnect boom")
                }
            }
            val bridge = FakeVoiceBridge()
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = bridge,
                workerExecutor = java.util.concurrent.Executor { it.run() },
                callIdGenerator = { "call-in-flight-$mode" },
            )
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertTrue("connect() entered on media thread", connectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val outcomeLatch = java.util.concurrent.CountDownLatch(1)
                val outcome = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                when (mode) {
                    "EXPLICIT_LEAVE" -> assertTrue(session.leaveAsync { ok -> outcome.set(ok); outcomeLatch.countDown() })
                    "PIP_LEAVE_CALL" -> assertTrue(
                        session.leaveCallAsync("call-in-flight-$mode") { ok -> outcome.set(ok); outcomeLatch.countDown() }
                    )
                    "SESSION_END" -> session.disconnectForSessionEndAsync { ok -> outcome.set(ok); outcomeLatch.countDown() }
                }
                // Callback MUST NOT fire before in-flight connect() finishes and attempts disconnect!
                assertEquals(1L, outcomeLatch.count)
                releaseConnect.countDown()
                assertTrue("Teardown callback fires after stale connect cleanup", outcomeLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(1, disconnectAttempted.get())
                assertEquals(
                    "Mode $mode MUST report false (fail closed) when stale connect disconnect throws",
                    false,
                    outcome.get(),
                )
            } finally {
                releaseConnect.countDown()
                session.close()
            }
        }
    }

    @Test
    fun terminalRemovalDuringInFlightConnectNotifiesTeardownAndPropagatesFailure() {
        for (shouldThrow in listOf(true, false)) {
            val connectEntered = java.util.concurrent.CountDownLatch(1)
            val releaseConnect = java.util.concurrent.CountDownLatch(1)
            val callbacksRef = java.util.concurrent.atomic.AtomicReference<VoiceMediaCallbacks?>(null)
            val disconnectAttempted = java.util.concurrent.atomic.AtomicInteger(0)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    callbacksRef.set(callbacks)
                    connectEntered.countDown()
                    assertTrue(releaseConnect.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectAttempted.incrementAndGet()
                    if (shouldThrow) throw IllegalStateException("terminal removal disconnect boom")
                }
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                callIdGenerator = { "call-term-remove-$shouldThrow" },
            )
            val teardownFutureRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Boolean>?>(null)
            session.onTeardownStarted = { f -> teardownFutureRef.set(f) }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertTrue(connectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                checkNotNull(callbacksRef.get()).onDisconnected(VoiceMediaDisconnectReason.PARTICIPANT_REMOVED)
                val future = teardownFutureRef.get()
                assertTrue("onTeardownStarted MUST fire on terminal removal during in-flight connect", future != null)
                assertFalse("Teardown future MUST remain incomplete until connect() exits", future!!.isDone)
                assertEquals(VoiceSessionPhase.ENDED, session.snapshot().phase)

                releaseConnect.countDown()
                val result = future.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, disconnectAttempted.get())
                assertEquals("shouldThrow=$shouldThrow", !shouldThrow, result)
            } finally {
                releaseConnect.countDown()
                session.close()
            }
        }
    }

    @Test
    fun confidentialityBoundaryDuringInFlightConnectNotifiesTeardownAndPropagatesFailure() {
        for (shouldThrow in listOf(true, false)) {
            val connectEntered = java.util.concurrent.CountDownLatch(1)
            val releaseConnect = java.util.concurrent.CountDownLatch(1)
            val disconnectAttempted = java.util.concurrent.atomic.AtomicInteger(0)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    connectEntered.countDown()
                    assertTrue(releaseConnect.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectAttempted.incrementAndGet()
                    if (shouldThrow) throw IllegalStateException("confidential disconnect boom")
                }
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                callIdGenerator = { "call-conf-$shouldThrow" },
            )
            val teardownFutureRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Boolean>?>(null)
            session.onTeardownStarted = { f -> teardownFutureRef.set(f) }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertTrue(connectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                session.disconnectForConfidentialBoundary("11111111-1111-4111-8111-111111111111", "vc-1")
                val future = teardownFutureRef.get()
                assertTrue("onTeardownStarted MUST fire on confidentiality boundary during in-flight connect", future != null)
                assertFalse("Teardown future MUST remain incomplete until connect() exits", future!!.isDone)
                assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, session.snapshot().problem)

                releaseConnect.countDown()
                val result = future.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, disconnectAttempted.get())
                assertEquals("shouldThrow=$shouldThrow", !shouldThrow, result)
            } finally {
                releaseConnect.countDown()
                session.close()
            }
        }
    }

    @Test
    fun hangUpDuringReconnectCleanupTracksBlockedAndThrowingDisconnect() {
        // Sub-case A: Reconnect cleanup is STILL BLOCKED when hang-up occurs, then throws!
        // Sub-case B: Reconnect cleanup ALREADY THREW before hang-up occurs!
        for (throwBeforeHangUp in listOf(false, true)) {
            val connectedLatch = java.util.concurrent.CountDownLatch(1)
            val disconnectEntered = java.util.concurrent.CountDownLatch(1)
            val releaseDisconnect = java.util.concurrent.CountDownLatch(1)
            val disconnectFinished = java.util.concurrent.CountDownLatch(1)
            val callbacksRef = java.util.concurrent.atomic.AtomicReference<VoiceMediaCallbacks?>(null)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    callbacksRef.set(callbacks)
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectEntered.countDown()
                    if (!throwBeforeHangUp) {
                        assertTrue(releaseDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    try {
                        throw IllegalStateException("reconnect cleanup disconnect boom")
                    } finally {
                        disconnectFinished.countDown()
                    }
                }
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                scheduleDelay = { _, _ -> AutoCloseable {} },
                callIdGenerator = { "call-reconn-$throwBeforeHangUp" },
            )
            val observer = session.observe { snap ->
                if (snap.phase == VoiceSessionPhase.CONNECTED) connectedLatch.countDown()
            }
            val teardownFutureRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Boolean>?>(null)
            session.onTeardownStarted = { f -> teardownFutureRef.set(f) }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertTrue(connectedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // Trigger non-terminal CONNECTION_LOST -> reconnect cleanup queues disconnect(handle1)
                checkNotNull(callbacksRef.get()).onDisconnected(VoiceMediaDisconnectReason.CONNECTION_LOST)
                assertTrue(disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                if (throwBeforeHangUp) {
                    assertTrue(disconnectFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                // User hangs up during reconnect cleanup!
                val leaveOutcome = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                val leaveLatch = java.util.concurrent.CountDownLatch(1)
                assertTrue(session.leaveAsync { ok -> leaveOutcome.set(ok); leaveLatch.countDown() })
                val teardownFuture = teardownFutureRef.get()
                assertTrue("onTeardownStarted MUST fire on hang-up during reconnect cleanup", teardownFuture != null)
                if (!throwBeforeHangUp) {
                    assertFalse("Teardown future MUST wait while reconnect cleanup disconnect is blocked", teardownFuture!!.isDone)
                    assertEquals(1L, leaveLatch.count)
                    releaseDisconnect.countDown()
                }
                assertTrue(leaveLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(false, teardownFuture!!.get(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(false, leaveOutcome.get())
            } finally {
                observer.close()
                releaseDisconnect.countDown()
                session.close()
            }
        }
    }

    @Test
    fun onTeardownStartedRunsSynchronouslyBeforeInactiveSnapshotPublicationAndMediaExecution() {
        for (trigger in listOf("REMOTE_REMOVED", "CONFIDENTIAL", "EXPLICIT_LEAVE")) {
            val mediaQueue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val pauseMedia = java.util.concurrent.atomic.AtomicBoolean(false)
            val callbacksRef = java.util.concurrent.atomic.AtomicReference<VoiceMediaCallbacks?>(null)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    callbacksRef.set(callbacks)
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) = Unit
            }
            val controlledMediaExecutor = java.util.concurrent.Executor { task ->
                if (pauseMedia.get()) {
                    mediaQueue.add(task)
                } else {
                    task.run()
                }
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                mediaExecutor = controlledMediaExecutor,
                callIdGenerator = { "call-order-$trigger" },
            )
            val registeredFuture = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Boolean>?>(null)
            val sawInactiveAfterTeardownRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
            val sawInactiveBeforeTeardownRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
            val futureWasPendingAtInactivePublish = java.util.concurrent.atomic.AtomicBoolean(false)
            var wasConnected = false
            session.onTeardownStarted = { f -> registeredFuture.set(f) }
            val obs = session.observe { snap ->
                if (snap.phase == VoiceSessionPhase.CONNECTED) {
                    wasConnected = true
                } else if (wasConnected && !snap.isActive) {
                    val f = registeredFuture.get()
                    if (f != null) {
                        sawInactiveAfterTeardownRegistered.set(true)
                        futureWasPendingAtInactivePublish.set(!f.isDone)
                    } else {
                        sawInactiveBeforeTeardownRegistered.set(true)
                    }
                }
            }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
                // Pause mediaExecutor so we observe the exact window between snapshot publication
                // and media-executor teardown execution!
                pauseMedia.set(true)
                when (trigger) {
                    "REMOTE_REMOVED" -> checkNotNull(callbacksRef.get()).onDisconnected(VoiceMediaDisconnectReason.PARTICIPANT_REMOVED)
                    "CONFIDENTIAL" -> session.disconnectForConfidentialBoundary("11111111-1111-4111-8111-111111111111", "vc-1")
                    "EXPLICIT_LEAVE" -> session.leave()
                }
                assertFalse("Trigger $trigger published inactive snapshot BEFORE onTeardownStarted!", sawInactiveBeforeTeardownRegistered.get())
                assertTrue("Trigger $trigger must register teardown BEFORE publishing inactive snapshot", sawInactiveAfterTeardownRegistered.get())
                assertTrue("Trigger $trigger teardown future must still be pending before mediaExecutor runs", futureWasPendingAtInactivePublish.get())
                val future = checkNotNull(registeredFuture.get())
                assertFalse("Future stays pending while mediaExecutor is paused", future.isDone)

                // Drain paused mediaExecutor tasks -> teardown completes cleanly!
                while (true) {
                    (mediaQueue.poll() ?: break).run()
                }
                assertTrue("Teardown settles true after mediaExecutor drains", future.get(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                obs.close()
                session.close()
            }
        }
    }

    @Test
    fun mediaDisableFailurePropagatesFirstDisconnectThrowEvenWhenSecondDisconnectSucceeds() {
        for (mode in listOf("MIC_DISABLE_FAIL", "CAMERA_DISABLE_FAIL")) {
            val connectedLatch = java.util.concurrent.CountDownLatch(1)
            val disconnectCalls = java.util.concurrent.atomic.AtomicInteger(0)
            var failMicOff = false
            var failCameraOff = false
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean =
                    if (!enabled && failMicOff) false else true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean =
                    if (!enabled && failCameraOff) false else true
                override fun disconnect(handle: Any) {
                    // Throw ONLY on the 1st disconnect; any 2nd call silently returns normally!
                    if (disconnectCalls.incrementAndGet() == 1) {
                        throw IllegalStateException("first disconnect boom ($mode)")
                    }
                }
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                callIdGenerator = { "call-disable-fail-$mode" },
            )
            val teardownFutureRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Boolean>?>(null)
            val teardownStartedLatch = java.util.concurrent.CountDownLatch(1)
            session.onTeardownStarted = { f ->
                teardownFutureRef.set(f)
                teardownStartedLatch.countDown()
            }
            val obs = session.observe { snap ->
                if (snap.phase == VoiceSessionPhase.CONNECTED) connectedLatch.countDown()
            }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertTrue(connectedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                if (mode == "CAMERA_DISABLE_FAIL") {
                    val camOnLatch = java.util.concurrent.CountDownLatch(1)
                    val camObs = session.observe { snap ->
                        if (snap.cameraState == VoiceCameraState.ON) camOnLatch.countDown()
                    }
                    try {
                        session.setCameraEnabled(true)
                        assertTrue(camOnLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    } finally {
                        camObs.close()
                    }
                    failCameraOff = true
                    session.setCameraEnabled(false)
                } else {
                    failMicOff = true
                    session.setMuted(true)
                }
                assertTrue("$mode: onTeardownStarted must fire", teardownStartedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val future = checkNotNull(teardownFutureRef.get())
                assertEquals(
                    "$mode: teardown barrier MUST report false (first disconnect throw never swallowed)",
                    false,
                    future.get(5, java.util.concurrent.TimeUnit.SECONDS),
                )
                assertEquals("$mode: disconnect invoked exactly once by centralized teardown", 1, disconnectCalls.get())
            } finally {
                obs.close()
                session.close()
            }
        }
    }

    @Test
    fun overlappingDisconnectForSessionEndComposesWithInFlightRemoteTeardown() {
        for (shouldThrow in listOf(true, false)) {
            val mediaQueue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val pauseMedia = java.util.concurrent.atomic.AtomicBoolean(false)
            val callbacksRef = java.util.concurrent.atomic.AtomicReference<VoiceMediaCallbacks?>(null)
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                    callbacksRef.set(callbacks)
                    return VoiceMediaConnectResult(handle = Any(), microphonePublished = false)
                }
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    if (shouldThrow) throw IllegalStateException("first remote teardown boom")
                }
            }
            val controlledMediaExecutor = java.util.concurrent.Executor { task ->
                if (pauseMedia.get()) mediaQueue.add(task) else task.run()
            }
            val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
            val session = VoiceCallSession(
                grantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                mediaEngine = mediaEngine,
                systemBridge = FakeVoiceBridge(),
                workerExecutor = java.util.concurrent.Executor { it.run() },
                mediaExecutor = controlledMediaExecutor,
                callIdGenerator = { "call-overlap-$shouldThrow" },
            )
            val teardownFutures = java.util.concurrent.CopyOnWriteArrayList<java.util.concurrent.CompletableFuture<Boolean>>()
            session.onTeardownStarted = { f -> teardownFutures += f }
            try {
                session.join(
                    VoiceCallTarget(
                        organisationId = "11111111-1111-4111-8111-111111111111",
                        channelId = "vc-1",
                        channelName = "Voice Room",
                        matrixRoomId = "!room:kodera.test",
                        isConfidential = false,
                    )
                )
                assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)

                // Pause mediaExecutor so remote termination's teardown stays in-flight!
                pauseMedia.set(true)
                checkNotNull(callbacksRef.get()).onDisconnected(VoiceMediaDisconnectReason.PARTICIPANT_REMOVED)
                assertEquals(1, teardownFutures.size)
                assertFalse("First teardown future is pending", teardownFutures[0].isDone)

                // Overlapping disconnectForSessionEndAsync while first terminal teardown is still queued!
                val secondOutcome = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                session.disconnectForSessionEndAsync { ok -> secondOutcome.set(ok) }
                assertNull(
                    "Overlapping disconnectForSessionEndAsync MUST NOT complete early before first teardown settles",
                    secondOutcome.get(),
                )
                assertEquals(2, teardownFutures.size)
                assertFalse("Second composed teardown future is pending", teardownFutures[1].isDone)

                // Drain paused mediaExecutor -> both barriers settle with the true outcome!
                while (true) {
                    (mediaQueue.poll() ?: break).run()
                }
                assertEquals(!shouldThrow, teardownFutures[0].get(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(!shouldThrow, teardownFutures[1].get(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(!shouldThrow, secondOutcome.get())
            } finally {
                session.close()
            }
        }
    }
}
