package io.kodera.android

import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.confidential.ConfidentialConversationController
import io.kodera.android.confidential.ConfidentialConversationDriver
import io.kodera.android.confidential.ConfidentialDeviceStatus
import io.kodera.android.confidential.ConfidentialRoomDiscoveryOutcome
import io.kodera.android.confidential.ConfidentialSendOutcome
import io.kodera.android.confidential.ConfidentialSyncOutcome
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialEngineTransactionProvider
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.confidential.vault.ConfidentialRelayVaultBridge
import io.kodera.android.confidential.vault.ConfidentialRoomRecord
import io.kodera.android.confidential.vault.FileConfidentialClaimKeyStore
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.ChannelConversationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs against the release source set only (`testReleaseUnitTest`): a release build forces the
 * confidential relay feature gate closed unconditionally regardless of any flag value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialRelayReleaseTests {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun testAReleaseBuildForcesConfidentialRelayFeatureGateClosed() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse(ConfidentialRelayAppFeatureGate.create(null).isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("false").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("true").isEnabled)

        val authority = ConfidentialAuthorityToken()
        val store = AtomicConfidentialVaultStore(temporary.root.canonicalFile, "release-vault", {})
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, flagValue = "true")
        assertFalse(bridge.featureGate.isEnabled)

        // Even invoking the internal constructor with a debug-enabled gate MUST remain disabled in Release!
        val forcedInternal = ConfidentialRelayVaultBridge(
            store,
            claimStore,
            authority,
            provider,
            ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
        )
        assertFalse(forcedInternal.featureGate.isEnabled)
    }

    @Test fun testAReleaseBuildClampsConfidentialConversationControllerFailClosed() {
        assertFalse(BuildConfig.DEBUG)
        val scope = ChannelConversationScope(
            organisationId = "11111111-1111-4111-8111-111111111111",
            channelId = "22222222-2222-4222-8222-222222222222",
            channelName = "Confidential",
            channelTopic = "",
            kind = ChannelKind.TEXT,
            roomState = ChannelRoomState.READY,
            isConfidential = true,
        )
        var driverCalls = 0
        val liveDriver = object : ConfidentialConversationDriver {
            override fun checkDeviceStatus(): ConfidentialDeviceStatus {
                driverCalls++
                return ConfidentialDeviceStatus.Ready("44444444-4444-4444-8444-444444444444", "key")
            }
            override fun resolveRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome {
                driverCalls++
                return ConfidentialRoomDiscoveryOutcome.Ready(
                    roomId = "33333333-3333-4333-8333-333333333333",
                    verification = ConfidentialVerificationLevel.VERIFIED,
                    rekeyRequired = false,
                )
            }
            override fun syncRoom(organisationId: String, channelId: String, roomId: String): ConfidentialSyncOutcome {
                driverCalls++
                return ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, false)
            }
            override fun sendEncrypted(
                organisationId: String,
                channelId: String,
                roomId: String,
                plaintextPayload: ByteArray,
            ): ConfidentialSendOutcome {
                driverCalls++
                return ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.FEATURE_DISABLED)
            }
        }

        // Even with a debug-enabled gate and live driver injected, Release unconditionally clamps to ReleaseDisabled!
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
            driver = liveDriver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, false),
        )
        assertFalse(controller.effectiveFeatureGate.isEnabled)
        assertEquals(ConfidentialSurfaceState.ReleaseDisabled, controller.surfaceState)
        assertFalse(controller.surfaceState.showsComposer)
        assertFalse(controller.surfaceState.canSendMessages)
        assertFalse(controller.surfaceState.boundaryState.permitsPlaintext)
        assertFalse(controller.canSend)

        controller.start()
        controller.updateComposerText("must never send in release")
        assertFalse(controller.sendMessage())
        controller.applySurfaceStateForTesting(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        )
        assertEquals(ConfidentialSurfaceState.ReleaseDisabled, controller.surfaceState)
        assertTrue(controller.timelineItems.isEmpty())
        assertEquals(0, driverCalls)
    }
}
