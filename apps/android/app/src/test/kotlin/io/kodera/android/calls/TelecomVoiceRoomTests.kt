package io.kodera.android.calls

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import io.kodera.android.client.AuthenticatedNativeCall
import io.kodera.android.client.LiveKitWebRTCSession
import io.kodera.android.client.NativeCallCoordinator
import io.kodera.android.client.NativeCallResolver
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceFgsCameraResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import io.kodera.android.domain.NativeCallWake
import io.kodera.android.domain.NativeRingPhase
import io.kodera.android.session.ConversationCallTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelecomVoiceRoomTests {

    @Test
    fun outgoingVoiceRoomConnectionNeverRingsAndSupportsGsmHold() {
        val context = RuntimeEnvironment.getApplication()
        val bridge = VoiceRoomTelecomBridge(context)
        var heldCount = 0
        var unholdCount = 0
        var endedCount = 0
        val systemMuteEvents = mutableListOf<Boolean>()

        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-1",
            channelName = "Office Hours",
            onHeld = { heldCount++ },
            onUnhold = { unholdCount++ },
            onMuteFromSystem = { systemMuteEvents += it },
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = { endedCount++ },
        )

        val service = Robolectric.setupService(KoderaConnectionService::class.java)
        val account = PhoneAccountHandle(ComponentName(context, KoderaConnectionService::class.java), "voice-rooms")
        val extras = Bundle().apply {
            putString(NativeTelecomRuntime.CALL_ID, "voice-call-1")
            putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        }
        val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)

        val connection = service.onCreateOutgoingConnection(account, request) as KoderaVoiceRoomConnection
        assertEquals(Connection.PROPERTY_SELF_MANAGED, connection.connectionProperties and Connection.PROPERTY_SELF_MANAGED)
        assertTrue((connection.connectionCapabilities and Connection.CAPABILITY_HOLD) != 0)
        assertTrue((connection.connectionCapabilities and Connection.CAPABILITY_SUPPORT_HOLD) != 0)
        assertTrue(connection.audioModeIsVoip)
        // F8 Zero Ringing: outgoing voice room call starts dialing, never ringing.
        assertEquals(Connection.STATE_DIALING, connection.state)
        assertNotEquals(Connection.STATE_RINGING, connection.state)

        bridge.markVoiceRoomCallActive("voice-call-1")
        assertEquals(Connection.STATE_ACTIVE, connection.state)

        // P0 #1: Route changes in onCallAudioStateChanged and initial unmuted baseline must NEVER unmute a muted user.
        @Suppress("DEPRECATION")
        connection.onCallAudioStateChanged(
            CallAudioState(false, CallAudioState.ROUTE_BLUETOOTH, CallAudioState.ROUTE_SPEAKER or CallAudioState.ROUTE_BLUETOOTH)
        )
        connection.onMuteStateChanged(false)
        assertTrue("Route change and initial unmuted baseline must never unmute", systemMuteEvents.isEmpty())

        // onMuteStateChanged forwards only actual transitions (deduplicates repeated same-value callbacks).
        connection.onMuteStateChanged(true)
        connection.onMuteStateChanged(true)
        connection.onMuteStateChanged(false)
        assertEquals(listOf(true, false), systemMuteEvents)

        // P0 #2: CAN_DUCK is ignored; GSM hold transitions to STATE_HOLDING and triggers onHeld without ending.
        bridge.handleVoiceFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0, heldCount)

        connection.onHold()
        assertEquals(Connection.STATE_HOLDING, connection.state)
        assertEquals(1, heldCount)
        assertEquals(0, endedCount)

        // P0 #2: AudioFocus GAIN must NEVER unhold a Telecom-held GSM call!
        bridge.handleVoiceFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(Connection.STATE_HOLDING, connection.state)
        assertEquals("Focus GAIN must not override Telecom GSM hold", 0, unholdCount)

        // GSM unhold resumes STATE_ACTIVE and triggers onUnhold.
        connection.onUnhold()
        assertEquals(Connection.STATE_ACTIVE, connection.state)
        assertEquals(1, unholdCount)
        assertEquals(0, endedCount)

        bridge.endVoiceRoomCall("voice-call-1")
        assertFalse(VoiceRoomTelecomBridge.hasActiveCall())
    }

    @Test
    fun outgoingConnectionFailedCancelsVoiceRoomJoin() {
        val context = RuntimeEnvironment.getApplication()
        val bridge = VoiceRoomTelecomBridge(context)
        var endedCount = 0
        var failedCount = 0

        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-refused",
            channelName = "Office Hours",
            onHeld = {},
            onUnhold = {},
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = { endedCount++ },
            onFailedFromSystem = { failedCount++ },
        )

        val service = Robolectric.setupService(KoderaConnectionService::class.java)
        val account = PhoneAccountHandle(ComponentName(context, KoderaConnectionService::class.java), "voice-rooms")
        val extras = Bundle().apply {
            putString(NativeTelecomRuntime.CALL_ID, "voice-call-refused")
            putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        }
        val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)

        service.onCreateOutgoingConnectionFailed(account, request)
        assertEquals("Telecom refusal must invoke onFailedFromSystem to surface banner", 1, failedCount)
        assertEquals(0, endedCount)
        assertFalse(VoiceRoomTelecomBridge.hasActiveCall())
    }

    @Test
    fun onStartCommandAlwaysStartsForegroundEvenWhenVoiceCallAlreadyEnded() {
        val context = RuntimeEnvironment.getApplication()
        val bridge = VoiceRoomTelecomBridge(context)

        // Scenario 1: Voice call starts and ends BEFORE KoderaConnectionService.onStartCommand executes.
        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-already-ended",
            channelName = "Office Hours",
            onHeld = {},
            onUnhold = {},
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = {},
            onFailedFromSystem = {},
        )
        bridge.endVoiceRoomCall("voice-call-already-ended")
        assertFalse(VoiceRoomTelecomBridge.hasActiveCall())

        val service1 = Robolectric.setupService(KoderaConnectionService::class.java)
        val intent1 = Intent(context, KoderaConnectionService::class.java)
            .putExtra(NativeTelecomRuntime.CALL_ID, "voice-call-already-ended")
            .putExtra(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        service1.onStartCommand(intent1, 0, 1)

        val shadow1 = Shadows.shadowOf(service1)
        assertEquals(
            "startForeground() must be called with callId notification ID before stopping",
            "voice-call-already-ended".hashCode(),
            shadow1.lastForegroundNotificationId,
        )
        assertTrue("stopForeground() must follow startForeground() when idle", shadow1.isForegroundStopped)
        assertTrue("Idle service must stop itself after fulfilling startForeground contract", shadow1.isStoppedBySelf)

        // Scenario 2: Bridge singleton is null when onStartCommand arrives.
        VoiceRoomTelecomBridge.current.set(null)
        val service2 = Robolectric.setupService(KoderaConnectionService::class.java)
        service2.onStartCommand(intent1, 0, 2)
        val shadow2 = Shadows.shadowOf(service2)
        assertEquals(
            "startForeground() must be called even when VoiceRoomTelecomBridge.current is null",
            "voice-call-already-ended".hashCode(),
            shadow2.lastForegroundNotificationId,
        )
        assertTrue(shadow2.isForegroundStopped)
        assertTrue(shadow2.isStoppedBySelf)
    }

    @Test
    fun activeBeforeTelecomAttachTransitionsConnectionToActiveImmediately() {
        val context = RuntimeEnvironment.getApplication()
        val bridge = VoiceRoomTelecomBridge(context)

        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-fast-connect",
            channelName = "Office Hours",
            onHeld = {},
            onUnhold = {},
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = {},
        )
        // Media connects before Telecom invokes onCreateOutgoingConnection:
        bridge.markVoiceRoomCallActive("voice-call-fast-connect")

        val service = Robolectric.setupService(KoderaConnectionService::class.java)
        val account = PhoneAccountHandle(ComponentName(context, KoderaConnectionService::class.java), "voice-rooms")
        val extras = Bundle().apply {
            putString(NativeTelecomRuntime.CALL_ID, "voice-call-fast-connect")
            putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        }
        val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)

        val connection = service.onCreateOutgoingConnection(account, request)
        assertEquals(
            "Connection must transition to STATE_ACTIVE immediately if media connected before attach",
            Connection.STATE_ACTIVE,
            connection.state,
        )
        bridge.endVoiceRoomCall("voice-call-fast-connect")
    }

    @Test
    fun voiceBridgeFocusFallbackHoldsWithoutTelecomAndNativeCallKeepsOriginalRevokeBehavior() {
        val context = RuntimeEnvironment.getApplication()
        // 1. Voice room fallback focus handling (when Telecom connection is not attached)
        val bridge = VoiceRoomTelecomBridge(context)
        var held = 0
        var unheld = 0
        var ended = 0
        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-fallback",
            channelName = "Fallback",
            onHeld = { held++ },
            onUnhold = { unheld++ },
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = { ended++ },
        )
        bridge.handleVoiceFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0, held)
        bridge.handleVoiceFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, held)
        assertEquals(0, ended)
        bridge.handleVoiceFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, unheld)
        bridge.endVoiceRoomCall("voice-call-fallback")

        // 2. Original native 1:1 call AUDIOFOCUS_LOSS revoke behavior remains untouched
        val transport = ConversationCallTransport()
        val audioEvents = mutableListOf<Boolean>()
        var disconnects = 0
        val media = object : LiveKitWebRTCSession {
            override fun connect(call: AuthenticatedNativeCall) = Unit
            override fun microphone(enabled: Boolean) = Unit
            override fun audioSession(active: Boolean) { audioEvents += active }
            override fun networkPathChanged() = Unit
            override fun disconnect() { disconnects++ }
        }
        val coordinator = NativeCallCoordinator(
            organisationId = "11111111-1111-4111-8111-111111111111",
            localPartyId = "local",
            resolver = NativeCallResolver { AuthenticatedNativeCall(it, "!audio:example.org", "Member") },
            media = media,
            conversation = transport,
            now = { 100L },
        )
        coordinator.receive(
            NativeCallWake(
                callId = "33333333-3333-4333-8333-333333333333",
                organisationId = "11111111-1111-4111-8111-111111111111",
                channelId = "22222222-2222-4222-8222-222222222222",
                epoch = 1,
                state = NativeRingPhase.RINGING,
                expiresAt = 130L,
            )
        )
        coordinator.answer("33333333-3333-4333-8333-333333333333", activateAudio = true)
        assertNotNull(coordinator.currentCall())

        val runtime = NativeTelecomRuntime(context, coordinator)
        runtime.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertNotNull(coordinator.currentCall())
        assertFalse(audioEvents.last())
        runtime.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(audioEvents.last())
        runtime.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, disconnects)
    }

    @Test
    fun legacyAudioRouteMappingCoversAllR7Routes() {
        val all = KoderaVoiceRoomConnection.routesFromLegacyMask(
            CallAudioState.ROUTE_SPEAKER or CallAudioState.ROUTE_EARPIECE or
                CallAudioState.ROUTE_WIRED_HEADSET or CallAudioState.ROUTE_BLUETOOTH
        )
        assertEquals(
            setOf(
                VoiceAudioRoute.BLUETOOTH,
                VoiceAudioRoute.WIRED_HEADSET,
                VoiceAudioRoute.SPEAKER,
                VoiceAudioRoute.EARPIECE,
            ),
            all,
        )
        assertEquals(VoiceAudioRoute.SPEAKER, KoderaVoiceRoomConnection.routeFromLegacyInt(CallAudioState.ROUTE_SPEAKER))
        assertEquals(VoiceAudioRoute.EARPIECE, KoderaVoiceRoomConnection.routeFromLegacyInt(CallAudioState.ROUTE_EARPIECE))
        assertEquals(VoiceAudioRoute.BLUETOOTH, KoderaVoiceRoomConnection.routeFromLegacyInt(CallAudioState.ROUTE_BLUETOOTH))
        assertEquals(VoiceAudioRoute.WIRED_HEADSET, KoderaVoiceRoomConnection.routeFromLegacyInt(CallAudioState.ROUTE_WIRED_HEADSET))
    }

    @Test
    fun android14CameraFgsGatingRequiresGrantedPermissionAndUpdatesConnectionVideoState() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowApp.denyPermissions(Manifest.permission.CAMERA)

        // Pure FGS bitmask truth table for API 34+
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            VoiceRoomTelecomBridge.computeForegroundServiceTypes(
                hasMicPermission = true,
                hasCameraPermission = false,
                videoActive = true,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            VoiceRoomTelecomBridge.computeForegroundServiceTypes(
                hasMicPermission = true,
                hasCameraPermission = true,
                videoActive = true,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            VoiceRoomTelecomBridge.computeForegroundServiceTypes(
                hasMicPermission = true,
                hasCameraPermission = true,
                videoActive = false,
            ),
        )

        val bridge = VoiceRoomTelecomBridge(app)
        bridge.startOutgoingVoiceRoomCall(
            callId = "voice-call-camera-fgs",
            channelName = "Video Standup",
            onHeld = {},
            onUnhold = {},
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = {},
        )

        val service = Robolectric.setupService(KoderaConnectionService::class.java)
        val account = PhoneAccountHandle(ComponentName(app, KoderaConnectionService::class.java), "voice-rooms")
        val extras = Bundle().apply {
            putString(NativeTelecomRuntime.CALL_ID, "voice-call-camera-fgs")
            putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        }
        val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)
        val connection = service.onCreateOutgoingConnection(account, request) as KoderaVoiceRoomConnection
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, connection.videoState)

        // Initial FGS starts with PHONE_CALL | MICROPHONE ONLY (never CAMERA)
        val startIntent = Intent(app, KoderaConnectionService::class.java)
            .putExtra(NativeTelecomRuntime.CALL_ID, "voice-call-camera-fgs")
            .putExtra(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        service.onStartCommand(startIntent, 0, 1)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            bridge.lastForegroundServiceType,
        )

        // Ungranted CAMERA permission: turning video active MUST return DENIED, keep audio-only,
        // and NEVER add FOREGROUND_SERVICE_TYPE_CAMERA!
        assertEquals(
            VoiceFgsCameraResult.DENIED,
            bridge.setVoiceRoomVideoActive("voice-call-camera-fgs", true),
        )
        assertEquals(
            "Telecom must stay STATE_AUDIO_ONLY when CAMERA permission is not granted",
            VideoProfile.STATE_AUDIO_ONLY,
            connection.videoState,
        )
        assertEquals(
            "API 34+ must never pass FOREGROUND_SERVICE_TYPE_CAMERA when CAMERA permission is not granted",
            0,
            bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
        )

        // Granted CAMERA permission: turning video active returns GRANTED, promotes FGS + Telecom video state
        shadowApp.grantPermissions(Manifest.permission.CAMERA)
        assertEquals(
            VoiceFgsCameraResult.GRANTED,
            bridge.setVoiceRoomVideoActive("voice-call-camera-fgs", true),
        )
        assertEquals(VideoProfile.STATE_BIDIRECTIONAL, connection.videoState)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            bridge.lastForegroundServiceType,
        )

        // Turning video off reverts FGS back to PHONE_CALL | MICROPHONE and Telecom back to STATE_AUDIO_ONLY
        assertEquals(
            VoiceFgsCameraResult.GRANTED,
            bridge.setVoiceRoomVideoActive("voice-call-camera-fgs", false),
        )
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, connection.videoState)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            bridge.lastForegroundServiceType,
        )

        bridge.endVoiceRoomCall("voice-call-camera-fgs")
    }

    @Test
    fun acknowledgedFgsPromotionAwaitsDelayedDispatcherAndRejectsSecurityException() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

        val delayedExecutor = Executors.newSingleThreadExecutor()
        val throwSecurity = AtomicBoolean(true)
        val fgsAttempted = AtomicBoolean(false)
        try {
            val bridge = VoiceRoomTelecomBridge(
                context = app,
                mainDispatcher = { task ->
                    delayedExecutor.execute {
                        Thread.sleep(25)
                        task()
                    }
                },
                foregroundStarter = { service, id, notification, types ->
                    fgsAttempted.set(true)
                    if (throwSecurity.get() && (types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) {
                        throw SecurityException("simulated API 34 mid-promotion revocation")
                    }
                    service.startForeground(id, notification, types)
                },
            )

            bridge.startOutgoingVoiceRoomCall(
                callId = "delayed-fgs-call",
                channelName = "Delayed FGS",
                onHeld = {},
                onUnhold = {},
                onMuteFromSystem = {},
                onRouteChanged = { _, _ -> },
                onEndedFromSystem = {},
            )

            val service = Robolectric.setupService(KoderaConnectionService::class.java)
            val account = PhoneAccountHandle(ComponentName(app, KoderaConnectionService::class.java), "voice-rooms")
            val extras = Bundle().apply {
                putString(NativeTelecomRuntime.CALL_ID, "delayed-fgs-call")
                putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
            }
            val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)
            val connection = service.onCreateOutgoingConnection(account, request) as KoderaVoiceRoomConnection
            val startIntent = Intent(app, KoderaConnectionService::class.java)
                .putExtra(NativeTelecomRuntime.CALL_ID, "delayed-fgs-call")
                .putExtra(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
            service.onStartCommand(startIntent, 0, 1)

            // SecurityException during camera FGS promotion returns DENIED synchronously after delayed main hop
            // and leaves Telecom audio-only!
            fgsAttempted.set(false)
            val denied = bridge.setVoiceRoomVideoActive("delayed-fgs-call", true)
            assertTrue("Caller must wait for delayed main-thread FGS attempt before returning", fgsAttempted.get())
            assertEquals(VoiceFgsCameraResult.DENIED, denied)
            assertEquals(VideoProfile.STATE_AUDIO_ONLY, connection.videoState)
            assertEquals(0, bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

            // Once startForeground succeeds, acknowledged call returns GRANTED and sets STATE_BIDIRECTIONAL
            throwSecurity.set(false)
            val granted = bridge.setVoiceRoomVideoActive("delayed-fgs-call", true)
            assertEquals(VoiceFgsCameraResult.GRANTED, granted)
            assertEquals(VideoProfile.STATE_BIDIRECTIONAL, connection.videoState)
            assertNotEquals(0, bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

            bridge.endVoiceRoomCall("delayed-fgs-call")
        } finally {
            delayedExecutor.shutdownNow()
        }
    }

    @Test
    fun pipBroadcastActionsValidateActiveCallIdAndRejectWhenNoCallActive() {
        val app = RuntimeEnvironment.getApplication()
        val bridge = VoiceRoomTelecomBridge(app)
        val mutedCallIds = mutableListOf<String>()
        val leftCallIds = mutableListOf<String>()
        VoiceRoomTelecomBridge.pipToggleMuteHandler = { mutedCallIds += it }
        VoiceRoomTelecomBridge.pipLeaveHandler = { leftCallIds += it }
        try {
            val receiver = NativeCallActionReceiver()

            // When no call is active (expectedId == null), PiP broadcasts MUST be rejected!
            VoiceRoomTelecomBridge.current.set(null)
            receiver.onReceive(
                app,
                Intent(app, NativeCallActionReceiver::class.java)
                    .setAction(VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE)
                    .putExtra(NativeTelecomRuntime.CALL_ID, "orphan-call"),
            )
            receiver.onReceive(
                app,
                Intent(app, NativeCallActionReceiver::class.java)
                    .setAction(VoiceRoomTelecomBridge.ACTION_PIP_LEAVE)
                    .putExtra(NativeTelecomRuntime.CALL_ID, "orphan-call"),
            )
            assertTrue("PiP broadcasts must be rejected when no active call exists", mutedCallIds.isEmpty() && leftCallIds.isEmpty())

            bridge.startOutgoingVoiceRoomCall(
                callId = "pip-call-1",
                channelName = "Demo",
                onHeld = {},
                onUnhold = {},
                onMuteFromSystem = {},
                onRouteChanged = { _, _ -> },
                onEndedFromSystem = {},
            )

            // Mismatched call ID is ignored
            receiver.onReceive(
                app,
                Intent(app, NativeCallActionReceiver::class.java)
                    .setAction(VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE)
                    .putExtra(NativeTelecomRuntime.CALL_ID, "stale-call-id"),
            )
            assertTrue(mutedCallIds.isEmpty())

            // Matching call ID invokes Mute and Leave handlers with exact callId
            receiver.onReceive(
                app,
                Intent(app, NativeCallActionReceiver::class.java)
                    .setAction(VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE)
                    .putExtra(NativeTelecomRuntime.CALL_ID, "pip-call-1"),
            )
            receiver.onReceive(
                app,
                Intent(app, NativeCallActionReceiver::class.java)
                    .setAction(VoiceRoomTelecomBridge.ACTION_PIP_LEAVE)
                    .putExtra(NativeTelecomRuntime.CALL_ID, "pip-call-1"),
            )
            assertEquals(listOf("pip-call-1"), mutedCallIds)
            assertEquals(listOf("pip-call-1"), leftCallIds)
            bridge.endVoiceRoomCall("pip-call-1")
        } finally {
            VoiceRoomTelecomBridge.pipToggleMuteHandler = null
            VoiceRoomTelecomBridge.pipLeaveHandler = null
        }
    }

    @Test
    fun localCameraShutdownVerifierAndLiveDataSaverMonitorEnforceInvariants() {
        // P0-02 & P1-4: Any shutdown failure (including returning false!) or lingering published state returns false
        assertFalse(
            LiveKitMediaEngine.verifyLocalCameraShutdown(
                disableCamera = { false },
                tracks = emptyList(),
                isCameraStillActive = { false },
            )
        )
        assertFalse(
            LiveKitMediaEngine.verifyLocalCameraShutdown(
                disableCamera = { throw IllegalStateException("stop failed") },
                tracks = emptyList(),
                isCameraStillActive = { false },
            )
        )
        assertFalse(
            LiveKitMediaEngine.verifyLocalCameraShutdown(
                disableCamera = { true },
                tracks = listOf(LiveKitMediaEngine.LocalCameraTrackShutdown(stopCapture = { error("hardware stuck") }, unpublish = {})),
                isCameraStillActive = { false },
            )
        )
        assertFalse(
            LiveKitMediaEngine.verifyLocalCameraShutdown(
                disableCamera = { true },
                tracks = listOf(LiveKitMediaEngine.LocalCameraTrackShutdown(stopCapture = {}, unpublish = {})),
                isCameraStillActive = { true },
            )
        )
        assertTrue(
            LiveKitMediaEngine.verifyLocalCameraShutdown(
                disableCamera = { true },
                tracks = listOf(LiveKitMediaEngine.LocalCameraTrackShutdown(stopCapture = {}, unpublish = {})),
                isCameraStillActive = { false },
            )
        )

        // P2-01: Live Data Saver broadcast triggers policy callback while active and stops after close()
        val app = RuntimeEnvironment.getApplication()
        val policyChanges = AtomicInteger(0)
        val monitor = LiveKitMediaEngine.registerNetworkPolicyMonitor(app, null) {
            policyChanges.incrementAndGet()
        }
        app.sendBroadcast(Intent(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED))
        Shadows.shadowOf(app.mainLooper).idle()
        assertEquals(1, policyChanges.get())

        monitor.close()
        app.sendBroadcast(Intent(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED))
        Shadows.shadowOf(app.mainLooper).idle()
        assertEquals("Closed monitor must not fire after teardown", 1, policyChanges.get())
    }

    @Test
    fun timedOutFgsPromotionAbandonsLateRunnerAndDowngradePropagatesFailure() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

        val queuedMainTasks = java.util.ArrayDeque<() -> Unit>()
        var dispatchImmediately = true
        val cameraStartForegroundCalls = AtomicInteger(0)
        val failDowngrade = AtomicBoolean(false)

        val bridge = VoiceRoomTelecomBridge(
            context = app,
            mainDispatcher = { task ->
                if (dispatchImmediately) {
                    task()
                } else {
                    synchronized(queuedMainTasks) { queuedMainTasks.addLast(task) }
                }
            },
            foregroundStarter = { service, id, notification, types ->
                if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) {
                    cameraStartForegroundCalls.incrementAndGet()
                } else if (failDowngrade.get()) {
                    throw IllegalStateException("simulated downgrade failure")
                }
                service.startForeground(id, notification, types)
            },
            fgsAckTimeoutMs = 30L,
        )

        bridge.startOutgoingVoiceRoomCall(
            callId = "timeout-fgs-call",
            channelName = "Timeout Test",
            onHeld = {},
            onUnhold = {},
            onMuteFromSystem = {},
            onRouteChanged = { _, _ -> },
            onEndedFromSystem = {},
        )
        val service = Robolectric.setupService(KoderaConnectionService::class.java)
        val account = PhoneAccountHandle(ComponentName(app, KoderaConnectionService::class.java), "voice-rooms")
        val extras = Bundle().apply {
            putString(NativeTelecomRuntime.CALL_ID, "timeout-fgs-call")
            putBoolean(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        }
        val request = ConnectionRequest(account, Uri.fromParts("tel", "kodera-voice", null), extras)
        val connection = service.onCreateOutgoingConnection(account, request) as KoderaVoiceRoomConnection
        val startIntent = Intent(app, KoderaConnectionService::class.java)
            .putExtra(NativeTelecomRuntime.CALL_ID, "timeout-fgs-call")
            .putExtra(KoderaConnectionService.EXTRA_VOICE_ROOM, true)
        service.onStartCommand(startIntent, 0, 1)

        // Stall main dispatcher so promotion times out after 30ms
        dispatchImmediately = false
        val timedOut = bridge.setVoiceRoomVideoActive("timeout-fgs-call", true)
        assertEquals(VoiceFgsCameraResult.UNAVAILABLE, timedOut)

        // Now flush the late queued task: it MUST see abandoned == true and NOT promote FGS or Telecom!
        while (true) {
            val next = synchronized(queuedMainTasks) { queuedMainTasks.pollFirst() } ?: break
            next()
        }
        assertEquals("Abandoned timed-out runner must NOT call startForeground with CAMERA", 0, cameraStartForegroundCalls.get())
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, connection.videoState)
        assertEquals(0, bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

        // Now enable normally, then verify timed-out downgrade STILL executes its late runner
        // and clears Telecom videoState and FGS camera ownership!
        dispatchImmediately = true
        assertEquals(VoiceFgsCameraResult.GRANTED, bridge.setVoiceRoomVideoActive("timeout-fgs-call", true))
        assertEquals(VideoProfile.STATE_BIDIRECTIONAL, connection.videoState)
        assertTrue((bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0)

        dispatchImmediately = false
        assertEquals(VoiceFgsCameraResult.UNAVAILABLE, bridge.setVoiceRoomVideoActive("timeout-fgs-call", false))
        while (true) {
            val next = synchronized(queuedMainTasks) { queuedMainTasks.pollFirst() } ?: break
            next()
        }
        assertEquals("Timed-out downgrade MUST still clear Telecom videoState", VideoProfile.STATE_AUDIO_ONLY, connection.videoState)
        assertEquals(
            "Timed-out downgrade MUST still remove CAMERA FGS type",
            0,
            bridge.lastForegroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
        )

        // Enable again, then fail downgrade -> must propagate UNAVAILABLE (never blindly GRANTED)
        dispatchImmediately = true
        assertEquals(VoiceFgsCameraResult.GRANTED, bridge.setVoiceRoomVideoActive("timeout-fgs-call", true))
        failDowngrade.set(true)
        assertEquals(VoiceFgsCameraResult.UNAVAILABLE, bridge.setVoiceRoomVideoActive("timeout-fgs-call", false))
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, connection.videoState)

        failDowngrade.set(false)
        bridge.endVoiceRoomCall("timeout-fgs-call")
    }

    @Test
    fun initialCameraPositionFailsClosedWhenRequestedLensUnavailableOrUnconfirmed() {
        var switchCalls = 0
        // Rear-only device falls back to BACK when FRONT is requested: must fail closed without switching.
        assertFalse(
            LiveKitMediaEngine.confirmInitialCameraPosition(
                actualPosition = io.livekit.android.room.track.CameraPosition.BACK,
                targetPosition = io.livekit.android.room.track.CameraPosition.FRONT,
                hasTargetLens = false,
                switchAndAwait = {
                    switchCalls += 1
                    io.livekit.android.room.track.CameraPosition.FRONT
                },
            ),
        )
        assertEquals(0, switchCalls)

        // Lens present, switch fails to confirm -> fail closed.
        assertFalse(
            LiveKitMediaEngine.confirmInitialCameraPosition(
                actualPosition = io.livekit.android.room.track.CameraPosition.BACK,
                targetPosition = io.livekit.android.room.track.CameraPosition.FRONT,
                hasTargetLens = true,
                switchAndAwait = {
                    switchCalls += 1
                    io.livekit.android.room.track.CameraPosition.BACK
                },
            ),
        )
        assertEquals(1, switchCalls)

        // Lens present, switch confirms target -> succeeds.
        assertTrue(
            LiveKitMediaEngine.confirmInitialCameraPosition(
                actualPosition = io.livekit.android.room.track.CameraPosition.BACK,
                targetPosition = io.livekit.android.room.track.CameraPosition.FRONT,
                hasTargetLens = true,
                switchAndAwait = {
                    switchCalls += 1
                    io.livekit.android.room.track.CameraPosition.FRONT
                },
            ),
        )
        assertEquals(2, switchCalls)

        // Already on target position -> succeeds without switching.
        assertTrue(
            LiveKitMediaEngine.confirmInitialCameraPosition(
                actualPosition = io.livekit.android.room.track.CameraPosition.FRONT,
                targetPosition = io.livekit.android.room.track.CameraPosition.FRONT,
                hasTargetLens = false,
                switchAndAwait = {
                    switchCalls += 1
                    null
                },
            ),
        )
        assertEquals(2, switchCalls)
    }

    @Test
    fun liveKitTeardownRoomConnectionPropagatesDisconnectReleaseAndCameraFailures() {
        // 1. room.disconnect() failure MUST propagate while still calling room.release()
        var released = false
        try {
            LiveKitMediaEngine.teardownRoomConnection(
                closePolicy = {},
                cancelEvents = {},
                clearBindings = {},
                stopCamera = { true },
                disconnectRoom = { throw IllegalStateException("room disconnect failed") },
                releaseRoom = { released = true },
            )
            org.junit.Assert.fail("Expected disconnectRoom failure to propagate")
        } catch (error: IllegalStateException) {
            assertEquals("room disconnect failed", error.message)
        }
        assertTrue("room.release() must still run even after room.disconnect() throws", released)

        // 2. room.release() failure MUST propagate
        try {
            LiveKitMediaEngine.teardownRoomConnection(
                closePolicy = {},
                cancelEvents = {},
                clearBindings = {},
                stopCamera = { true },
                disconnectRoom = {},
                releaseRoom = { throw IllegalStateException("room release failed") },
            )
            org.junit.Assert.fail("Expected releaseRoom failure to propagate")
        } catch (error: IllegalStateException) {
            assertEquals("room release failed", error.message)
        }

        // 3. Unverified local camera shutdown MUST propagate failure while still disconnecting/releasing room
        var disconnected = false
        released = false
        try {
            LiveKitMediaEngine.teardownRoomConnection(
                closePolicy = {},
                cancelEvents = {},
                clearBindings = {},
                stopCamera = { false },
                disconnectRoom = { disconnected = true },
                releaseRoom = { released = true },
            )
            org.junit.Assert.fail("Expected unverified camera shutdown to propagate")
        } catch (_: IllegalStateException) {
            // Expected
        }
        assertTrue(disconnected)
        assertTrue(released)

        // 4. Healthy teardown completes without throwing
        var steps = 0
        LiveKitMediaEngine.teardownRoomConnection(
            closePolicy = { steps++ },
            cancelEvents = { steps++ },
            clearBindings = { steps++ },
            stopCamera = { steps++; true },
            disconnectRoom = { steps++ },
            releaseRoom = { steps++ },
        )
        assertEquals(6, steps)
    }
}
