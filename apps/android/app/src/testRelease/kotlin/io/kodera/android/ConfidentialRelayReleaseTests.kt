package io.kodera.android

import io.kodera.android.client.confidential.ConfidentialRecordedOperation
import io.kodera.android.client.confidential.ConfidentialRelayApi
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
import io.kodera.android.confidential.backup.ConfidentialBackupSecret
import io.kodera.android.confidential.backup.ConfidentialKeyBackupCoordinator
import io.kodera.android.confidential.backup.ConfidentialKeyBackupEngine
import io.kodera.android.confidential.backup.ConfidentialKeyBackupError
import io.kodera.android.confidential.backup.ConfidentialKeyBackupOutcome
import io.kodera.android.confidential.backup.ConfidentialKeyBackupScope
import io.kodera.android.confidential.backup.ConfidentialPriorIncarnationFence
import io.kodera.android.confidential.backup.KeyBackupEntryGate
import io.kodera.android.confidential.backup.KeyBackupModel
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialEngineTransactionProvider
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.confidential.vault.ConfidentialRelayVaultBridge
import io.kodera.android.confidential.vault.ConfidentialRoomRecord
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.confidential.vault.FileConfidentialClaimKeyStore
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.ChannelConversationScope
import io.kodera.android.ui.screens.resolveKeyBackupEntryFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * Runs against the release source set only (`testReleaseUnitTest`): a release build forces the
 * confidential relay and key-backup feature gates closed unconditionally regardless of any flag value.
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
        assertFalse(controller.canManageDevices)
        assertFalse(controller.canInspectDevices)
        controller.refreshDevices()
        controller.publishOwnVerificationBundle()
        controller.addDevice("55555555-5555-4555-8555-555555555555")
        controller.removeDevice("55555555-5555-4555-8555-555555555555")
        controller.retireParticipant("55555555-5555-4555-8555-555555555555")
        controller.revokeDevice("44444444-4444-4444-8444-444444444444")
        controller.rekeyRoom()
        controller.trustDevice("55555555-5555-4555-8555-555555555555", "ERERERERERERERERERERERERERERERERERERERERERE=")
        controller.untrustDevice("55555555-5555-4555-8555-555555555555")
        controller.applySurfaceStateForTesting(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        )
        assertEquals(ConfidentialSurfaceState.ReleaseDisabled, controller.surfaceState)
        assertTrue(controller.timelineItems.isEmpty())
        assertEquals(0, driverCalls)
    }

    @Test fun testAReleaseBuildForcesKeyBackupCoordinatorAndProfileEntryClosed() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse(KeyBackupEntryGate.isAvailable(null))
        assertFalse(KeyBackupEntryGate.isAvailable("true"))

        val authority = ConfidentialAuthorityToken()
        val store = AtomicConfidentialVaultStore(temporary.root.canonicalFile, "release-backup-vault", {})
        val untouchedRelay = object : ConfidentialRelayApi {
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) = throw AssertionError("Relay must not be called in Release")
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) = throw AssertionError("Relay must not be called in Release")
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) = throw AssertionError("Relay must not be called in Release")
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun getKeyBackup(organisationId: String) = throw AssertionError("Relay must not be called in Release")
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw AssertionError("Relay must not be called in Release")
            override fun discardKeyBackup(organisationId: String) = throw AssertionError("Relay must not be called in Release")
        }
        val untouchedEngine = object : ConfidentialKeyBackupEngine {
            override fun exportBackupPlaintext(scope: ConfidentialKeyBackupScope) = throw AssertionError("Engine must not be called in Release")
            override fun signPublishKeyBackup(scope: ConfidentialKeyBackupScope, backupEpoch: Long, capsule: ByteArray) = throw AssertionError("Engine must not be called in Release")
            override fun openRestoredIdentityInMemory(plaintext: ByteArray, scope: ConfidentialKeyBackupScope) = throw AssertionError("Engine must not be called in Release")
        }
        val untouchedFence = object : ConfidentialPriorIncarnationFence {
            override fun establishPriorIncarnationFence(organisationId: String, accountId: String, deviceId: String, membershipId: String) =
                throw AssertionError("Fence must not be called in Release")
        }

        // Even with internal debug gate passed, Release MUST fail closed with RelayDisabled.
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = untouchedRelay,
            vaultStore = store,
            engine = untouchedEngine,
            fence = untouchedFence,
            authority = authority,
            staleOwnerTombstonePresent = { false },
            featureGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
        )
        assertFalse(coordinator.featureGate.isEnabled)

        val scope = ConfidentialKeyBackupScope(
            organisationId = "01950000-0000-7000-8000-0000000000a1",
            accountId = "01950000-0000-7000-8000-0000000000b1",
            deviceId = "01950000-0000-7000-8000-0000000000c1",
        )
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.fetchStatus(scope))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.prepareRecoveryKeyBackup(scope))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.preparePassphraseBackup(scope, "Release passphrase 1234"))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.publishPendingBackup())
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.deleteBackup(scope))

        val s1 = ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(ByteArray(32) { 1 }))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.restoreFromRelay(scope, s1))
        assertTrue(s1.isZeroized)

        val s2 = ConfidentialBackupSecret.Passphrase("Release passphrase 1234")
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RelayDisabled), coordinator.restoreFromFile(scope, ByteArray(64), s2))
        assertTrue(s2.isZeroized)

        // KeyBackupEntryGate ignores setDebugModelFactory in Release and YouScreen's entry resolver clamps to null.
        val direct = Executor { it.run() }
        val nonNullFactory: () -> KeyBackupModel? = { KeyBackupModel(coordinator, scope, direct, direct) }
        KeyBackupEntryGate.setDebugModelFactory(nonNullFactory)
        assertNull(KeyBackupEntryGate.currentFactory())
        assertNull(resolveKeyBackupEntryFactory(nonNullFactory))
    }
}
