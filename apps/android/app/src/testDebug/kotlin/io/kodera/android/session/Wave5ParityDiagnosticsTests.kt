package io.kodera.android.session

import io.kodera.android.R
import io.kodera.android.domain.CallAudioRoute
import io.kodera.android.domain.CallEndReason
import io.kodera.android.domain.CallRejectionReason
import io.kodera.android.domain.IncomingCallWakeup
import io.kodera.android.domain.PushRelayTransport
import io.kodera.android.domain.TelecomCallPhase
import io.kodera.android.domain.VerifiedCallDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.kodera.android.diagnostics.telecomPhaseLabelRes

class Wave5ParityDiagnosticsTests {
    private val orgA = "11111111-2222-4333-8444-555555555555"
    private val wakeupUuidOne = "22222222-3333-4444-8555-666666666666"
    private val roomHashHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private class RecordingTelecomDriver : TelecomConnectionDriver {
        val events = mutableListOf<String>()

        override fun onIncomingCallRinging(wakeup: IncomingCallWakeup, descriptor: VerifiedCallDescriptor) {
            events += "ringing:${wakeup.connectionId}:video=${descriptor.hasVideo}"
        }

        override fun onCallAnswered(connectionId: String) {
            events += "answered:$connectionId"
        }

        override fun onCallConnected(connectionId: String) {
            events += "connected:$connectionId"
        }

        override fun onCallMutedChanged(connectionId: String, muted: Boolean) {
            events += "muted:$connectionId:$muted"
        }

        override fun onCallHoldChanged(connectionId: String, held: Boolean) {
            events += "held:$connectionId:$held"
        }

        override fun onAudioRouteChanged(connectionId: String, route: CallAudioRoute) {
            events += "route:$connectionId:${route.name}"
        }

        override fun onCallEnded(connectionId: String, reason: CallEndReason) {
            events += "ended:$connectionId:${reason.name}"
        }

        override fun onCallRejected(connectionId: String?, reason: CallRejectionReason) {
            events += "rejected:${connectionId ?: "none"}:${reason.name}"
        }
    }

    @Test
    fun telecomCoordinatorAdmitsPayloadFreePushAndDrivesConnectionServiceLifecycle() {
        val driver = RecordingTelecomDriver()
        val coordinator = TelecomPushCoordinator(
            driver = driver,
            descriptorResolver = { wakeup ->
                VerifiedCallDescriptor.create(
                    wakeupId = wakeup.wakeupId,
                    organisationId = wakeup.organisationId,
                    roomId = "office-hours",
                    liveKitRoomName = wakeup.roomHash,
                    callerLabel = "Camille",
                    hasVideo = false,
                )
            },
        )
        coordinator.configureOrganisation(orgA)
        assertTrue(coordinator.isDriverProvisioned)
        assertEquals(R.string.telecom_phase_idle, telecomPhaseLabelRes(coordinator.phase))

        val opaqueUnifiedPush = """
            {
              "wakeup_id": "$wakeupUuidOne",
              "org_id": "$orgA",
              "room_hash": "$roomHashHex",
              "epoch_ms": 1762992000000,
              "transport": "unifiedpush"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val wakeup = coordinator.admitPayloadFreePush(
            rawJsonBytes = opaqueUnifiedPush,
            nowEpochMs = 1_762_992_005_000L,
        )
        assertEquals(wakeupUuidOne, wakeup.connectionId)
        assertEquals(PushRelayTransport.UNIFIED_PUSH, coordinator.lastWakeupTransport)
        assertEquals(1, coordinator.admittedWakeupCount)
        assertTrue(coordinator.phase is TelecomCallPhase.Ringing)
        assertEquals(R.string.telecom_phase_ringing, telecomPhaseLabelRes(coordinator.phase))

        coordinator.answerCall()
        assertTrue(coordinator.phase is TelecomCallPhase.Connecting)
        coordinator.markConnected()
        assertTrue(coordinator.phase is TelecomCallPhase.Connected)

        coordinator.setMuted(true)
        assertTrue((coordinator.phase as TelecomCallPhase.Connected).isMuted)

        coordinator.setHeld(true)
        assertTrue(coordinator.phase is TelecomCallPhase.OnHold)
        assertEquals(R.string.telecom_phase_on_hold, telecomPhaseLabelRes(coordinator.phase))

        coordinator.setHeld(false)
        assertTrue(coordinator.phase is TelecomCallPhase.Connected)

        coordinator.toggleSpeakerRoute()
        assertEquals(CallAudioRoute.SPEAKER, (coordinator.phase as TelecomCallPhase.Connected).audioRoute)

        coordinator.endCall(CallEndReason.LOCAL_HANGUP)
        assertTrue(coordinator.phase is TelecomCallPhase.Ended)
        coordinator.resetIdleIfTerminal()
        assertEquals(TelecomCallPhase.Idle, coordinator.phase)

        assertEquals(
            listOf(
                "ringing:$wakeupUuidOne:video=false",
                "answered:$wakeupUuidOne",
                "connected:$wakeupUuidOne",
                "muted:$wakeupUuidOne:true",
                "held:$wakeupUuidOne:true",
                "held:$wakeupUuidOne:false",
                "route:$wakeupUuidOne:SPEAKER",
                "ended:$wakeupUuidOne:LOCAL_HANGUP",
            ),
            driver.events,
        )
    }

}
