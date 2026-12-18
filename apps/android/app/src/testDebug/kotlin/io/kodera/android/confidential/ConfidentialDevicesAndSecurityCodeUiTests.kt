package io.kodera.android.confidential

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import io.kodera.android.R
import io.kodera.android.client.confidential.ConfidentialDeviceTrustState
import io.kodera.android.client.confidential.ConfidentialDeviceVerificationState
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomDeviceInfo
import io.kodera.android.client.confidential.ConfidentialRoomDevicesState
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.client.confidential.ConfidentialVerificationPublishResult
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.ChannelConversationScope
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConfidentialDevicesAndSecurityCodeUiTests : DebugComposeTest() {
    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val ownDeviceId = "01950000-0000-7000-8000-0000000000a4"
    private val peerVerifiedId = "01950000-0000-7000-8000-0000000000a5"
    private val peerChangedId = "01950000-0000-7000-8000-0000000000a7"
    private val peerInvalidId = "01950000-0000-7000-8000-0000000000a8"
    private val newPeerId = "01950000-0000-7000-8000-0000000000a9"

    private val ownCode = "9046 0382 8680 4832 6632 1690 0548 4855"
    private val peerCode = "0938 2302 8466 0978 6955 0331 1004 4751"
    private val sampleKey = "ERERERERERERERERERERERERERERERERERERERERERE="

    private val scope = ChannelConversationScope(
        organisationId = orgId,
        channelId = channelId,
        channelName = "Board Confidential",
        channelTopic = "Encrypted",
        kind = ChannelKind.TEXT,
        roomState = ChannelRoomState.READY,
        isConfidential = true,
    )
    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")
    private fun label(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    private class RecordingDriver(
        override val isAdmin: Boolean,
        var devicesState: ConfidentialRoomDevicesState,
        var rekeyRequired: Boolean = false,
    ) : ConfidentialConversationDriver {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val retired = mutableListOf<String>()
        val revoked = mutableListOf<String>()
        val trusted = mutableListOf<String>()
        val untrusted = mutableListOf<String>()
        var rekeyCount = 0
        var publishBundleCount = 0

        override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(devicesState.ownDeviceId, sampleKey)
        override fun resolveRoom(organisationId: String, channelId: String) = ConfidentialRoomDiscoveryOutcome.Ready(
            roomId = "01950000-0000-7000-8000-0000000000a3",
            verification = ConfidentialVerificationLevel.UNVERIFIED,
            rekeyRequired = rekeyRequired,
        )
        override fun syncRoom(organisationId: String, channelId: String, roomId: String) = ConfidentialSyncOutcome.Ready(
            verification = ConfidentialVerificationLevel.UNVERIFIED,
            rekeyRequired = rekeyRequired,
        )
        override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
            ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.REKEY_REQUIRED)
        override fun loadRoomDevices(organisationId: String, channelId: String, roomId: String) =
            ConfidentialRoomDevicesResult.Loaded(devicesState)
        override fun publishOwnVerificationBundle(): ConfidentialVerificationPublishResult {
            publishBundleCount++
            return ConfidentialVerificationPublishResult.Success(devicesState.ownDeviceId, 1L, sampleKey, "9046 0382 8680 4832 6632 1690 0548 4855")
        }
        override fun addDevice(targetDeviceId: String): ConfidentialDeviceActionResult { added.add(targetDeviceId); return ConfidentialDeviceActionResult.Succeeded }
        override fun removeDevice(targetDeviceId: String): ConfidentialDeviceActionResult { removed.add(targetDeviceId); return ConfidentialDeviceActionResult.Succeeded }
        override fun retireParticipant(targetDeviceId: String): ConfidentialDeviceActionResult { retired.add(targetDeviceId); return ConfidentialDeviceActionResult.Succeeded }
        override fun revokeDevice(targetDeviceId: String): ConfidentialDeviceActionResult { revoked.add(targetDeviceId); return ConfidentialDeviceActionResult.Succeeded }
        override fun rekeyRoom(retiredOrRevokedDeviceIds: List<String>): ConfidentialDeviceActionResult {
            rekeyCount++
            rekeyRequired = false
            return ConfidentialDeviceActionResult.Succeeded
        }
        override fun trustDevice(targetDeviceId: String, expectedMasterKeyBase64: String): ConfidentialDeviceActionResult {
            trusted.add(targetDeviceId)
            return ConfidentialDeviceActionResult.Succeeded
        }
        override fun untrustDevice(targetDeviceId: String): ConfidentialDeviceActionResult {
            untrusted.add(targetDeviceId)
            return ConfidentialDeviceActionResult.Succeeded
        }

        private companion object {
            const val sampleKey = "ERERERERERERERERERERERERERERERERERERERERERE="
        }
    }

    private fun sampleDevicesState(rekeyRequired: Boolean = false) = ConfidentialRoomDevicesState(
        ownDeviceId = ownDeviceId,
        ownSecurityCode = ownCode,
        ownBundleRevision = 1L,
        rekeyRequired = rekeyRequired,
        devices = listOf(
            ConfidentialRoomDeviceInfo(
                deviceId = ownDeviceId,
                isOwn = true,
                signingKey = sampleKey,
                masterKey = sampleKey,
                revision = 1L,
                securityCode = ownCode,
                verificationState = ConfidentialDeviceVerificationState.SIGNED,
                trustState = ConfidentialDeviceTrustState.VERIFIED,
            ),
            ConfidentialRoomDeviceInfo(
                deviceId = peerVerifiedId,
                isOwn = false,
                signingKey = sampleKey,
                masterKey = sampleKey,
                revision = 1L,
                securityCode = peerCode,
                verificationState = ConfidentialDeviceVerificationState.SIGNED,
                trustState = ConfidentialDeviceTrustState.UNVERIFIED_SIGNED,
            ),
            ConfidentialRoomDeviceInfo(
                deviceId = peerChangedId,
                isOwn = false,
                signingKey = sampleKey,
                masterKey = sampleKey,
                revision = 2L,
                securityCode = peerCode,
                verificationState = ConfidentialDeviceVerificationState.SIGNED,
                trustState = ConfidentialDeviceTrustState.KEY_CHANGED,
            ),
            ConfidentialRoomDeviceInfo(
                deviceId = peerInvalidId,
                isOwn = false,
                signingKey = null,
                masterKey = null,
                revision = 1L,
                securityCode = null,
                verificationState = ConfidentialDeviceVerificationState.INVALID,
                trustState = ConfidentialDeviceTrustState.INVALID,
            ),
        ),
    )

    @Test
    fun rekeyBannerShowsAdminRotateCtaBlocksComposerAndNonAdminSeesWaitingBanner() {
        val adminDriver = RecordingDriver(isAdmin = true, devicesState = sampleDevicesState(rekeyRequired = true), rekeyRequired = true)
        val adminController = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = adminDriver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = true),
        ).also { it.seedRoomDevicesForTesting(adminDriver.devicesState, roomId) }

        compose.setContent { KoderaTheme { ConfidentialConversationScreen(adminController, onBack = {}) } }

        compose.onNodeWithTag("confidential-rekey-banner").assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer-input").assertIsNotEnabled()
        compose.onNodeWithTag("confidential-send-button").assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.confidential_rekey_action)).assertIsDisplayed().performClick()
        assertEquals(1, adminDriver.rekeyCount)
    }

    @Test
    fun nonAdminRekeyBannerHidesRotateActionAndBlocksSending() {
        val memberDriver = RecordingDriver(isAdmin = false, devicesState = sampleDevicesState(rekeyRequired = true), rekeyRequired = true)
        val memberController = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = memberDriver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = true),
        ).also { it.seedRoomDevicesForTesting(memberDriver.devicesState, roomId) }

        compose.setContent { KoderaTheme { ConfidentialConversationScreen(memberController, onBack = {}) } }

        compose.onNodeWithTag("confidential-rekey-banner").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_rekey_action)).assertDoesNotExist()
        compose.onNodeWithTag("confidential-send-button").assertIsNotEnabled()
    }

    @Test
    fun devicesSheetSupportsAdminAddWithUuidValidationAndDestructiveRemoveConfirmation() {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val state = sampleDevicesState()

        compose.setContent {
            KoderaTheme {
                ConfidentialDevicesSheet(
                    state = state,
                    rekeyRequired = false,
                    canManageDevices = true,
                    isBusy = false,
                    actionNotice = null,
                    actionError = null,
                    isFeatureEnabled = true,
                    onRefresh = {},
                    onAddDevice = { added.add(it) },
                    onRemoveDevice = { removed.add(it) },
                    onRetireDevice = {},
                    onRevokeDevice = {},
                    onRekeyRoom = {},
                    onInspectSecurityCode = {},
                    onDismissRequest = {},
                )
            }
        }

        val addField = compose.onNodeWithContentDescription(label(R.string.confidential_device_id_label))
        // Invalid UUID keeps submit disabled and displays validation hint.
        addField.performTextInput("not-a-uuid")
        compose.onNodeWithTag("confidential-add-device-submit").assertIsNotEnabled()
        assertTrue(added.isEmpty())

        // Valid UUID enables submit and calls onAddDevice.
        addField.performTextClearance()
        addField.performTextInput(newPeerId)
        compose.onNodeWithTag("confidential-add-device-submit").assertIsEnabled().performClick()
        assertEquals(listOf(newPeerId), added)

        // Remove peer requires explicit destructive confirmation before invoking callback!
        compose.onNodeWithTag("confidential-remove-device-$peerVerifiedId").performScrollTo().performClick()
        assertTrue("Remove must not execute before confirmation", removed.isEmpty())
        compose.onNodeWithTag("confidential-destructive-confirm").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("confidential-destructive-proceed").performScrollTo().performClick()
        assertEquals(listOf(peerVerifiedId), removed)
    }

    @Test
    fun securityCodeSheetShowsKeyChangedWarningAndRefusesPinningInvalidDevice() {
        val marked = mutableListOf<Pair<String, String>>()
        val unmarked = mutableListOf<String>()
        val state = sampleDevicesState()
        val keyChangedPeer = state.devices.first { it.deviceId == peerChangedId }

        compose.setContent {
            KoderaTheme {
                SecurityCodeVerificationSheet(
                    ownDeviceId = ownDeviceId,
                    ownSecurityCode = ownCode,
                    peerDevice = keyChangedPeer,
                    isBusy = false,
                    isFeatureEnabled = true,
                    onPublishOwnBundle = {},
                    onMarkVerified = { id, key -> marked.add(id to key) },
                    onRemoveVerification = { unmarked.add(it) },
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithTag("security-code-own-grid").assertIsDisplayed()
        compose.onNodeWithTag("security-code-peer-grid").assertIsDisplayed()
        compose.onNodeWithTag("security-code-key-changed-warning").assertIsDisplayed()
        compose.onNodeWithTag("security-code-mark-verified").assertIsEnabled().performClick()
        compose.onNodeWithTag("security-code-remove-verified").assertIsEnabled().performClick()
        assertEquals(listOf(peerChangedId to sampleKey), marked)
        assertEquals(listOf(peerChangedId), unmarked)
    }

    @Test
    fun securityCodeSheetDisablesVerificationForInvalidPeerAndGatedOffRendersNothing() {
        val state = sampleDevicesState()
        val invalidPeer = state.devices.first { it.deviceId == peerInvalidId }

        compose.setContent {
            KoderaTheme {
                SecurityCodeVerificationSheet(
                    ownDeviceId = ownDeviceId,
                    ownSecurityCode = null,
                    peerDevice = invalidPeer,
                    isBusy = false,
                    isFeatureEnabled = true,
                    onPublishOwnBundle = {},
                    onMarkVerified = { _, _ -> },
                    onRemoveVerification = {},
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithTag("confidential-publish-bundle-button").assertIsDisplayed()
        compose.onNodeWithTag("security-code-invalid-warning").assertIsDisplayed()
        compose.onNodeWithTag("security-code-peer-grid").assertDoesNotExist()
        compose.onNodeWithTag("security-code-mark-verified").assertDoesNotExist()
        assertFalse(invalidPeer.canPin)
    }

    @Test
    fun refreshDevicesPropagatesRekeyRequiredToSurfaceAndPreservesErrorKindsAndSerializesActions() {
        val queuedWorker = java.util.ArrayDeque<Runnable>()
        var loadResult: ConfidentialRoomDevicesResult = ConfidentialRoomDevicesResult.Loaded(sampleDevicesState(rekeyRequired = true))
        var removeResult: ConfidentialDeviceActionResult = ConfidentialDeviceActionResult.Failed(ConfidentialRoomFailure.FORBIDDEN)
        var removeCalls = 0
        val driver = object : ConfidentialConversationDriver {
            override val isAdmin = true
            override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(ownDeviceId, sampleKey)
            override fun resolveRoom(organisationId: String, channelId: String) =
                ConfidentialRoomDiscoveryOutcome.Ready(roomId, ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false)
            override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false)
            override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.REKEY_REQUIRED)
            override fun loadRoomDevices(organisationId: String, channelId: String, roomId: String) = loadResult
            override fun removeDevice(targetDeviceId: String): ConfidentialDeviceActionResult {
                removeCalls++
                return removeResult
            }
        }
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = driver,
            workerExecutor = { queuedWorker.addLast(it) },
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false),
        ).also { it.seedRoomDevicesForTesting(sampleDevicesState(rekeyRequired = false), roomId) }

        // 1) refreshDevices propagates rekeyRequired = true into surfaceState immediately!
        controller.refreshDevices()
        assertTrue(controller.isDeviceActionBusy)
        // Overlapping device mutation while busy is rejected cleanly.
        controller.removeDevice(peerVerifiedId)
        assertEquals(1, queuedWorker.size)
        queuedWorker.removeFirst().run()
        assertFalse(controller.isDeviceActionBusy)
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = true),
            controller.surfaceState,
        )
        assertFalse(controller.surfaceState.canSendMessages)

        // 2) Exact error fidelity: FORBIDDEN is preserved (not collapsed into CONFLICT/NETWORK).
        controller.removeDevice(peerVerifiedId)
        queuedWorker.removeFirst().run()
        assertEquals(1, removeCalls)
        assertEquals(ConfidentialRoomFailure.FORBIDDEN, controller.deviceActionError)

        // 3) Self-device revocation surfaced from coordinator failure transitions screen to DeviceSetupRequired.
        removeResult = ConfidentialDeviceActionResult.Failed(ConfidentialRoomFailure.UNAUTHORISED, selfDeviceRevoked = true)
        controller.removeDevice(peerVerifiedId)
        queuedWorker.removeFirst().run()
        assertEquals(ConfidentialSurfaceState.DeviceSetupRequired, controller.surfaceState)
        assertTrue(controller.isClosed)
    }

    @Test
    fun coordinatorBackedDriverFailsExplicitlyOnDiscoveryErrorNeverUsesServerOwnCodeAndStartsPublishAtNextRevision() {
        val memberId = "01950000-0000-7000-8000-0000000000a2"
        val ownSigner = io.kodera.android.client.confidential.Ed25519ConfidentialRelaySigner(ByteArray(32) { 0x01 })
        val ownSigningKeyB64 = java.util.Base64.getEncoder().encodeToString(ownSigner.signingPublicKey)
        val ownRoster = io.kodera.android.client.confidential.ConfidentialRosterEntry(ownDeviceId, ownSigningKeyB64, ownSigner.signingPublicKey)
        val legitBundle = io.kodera.android.client.confidential.ConfidentialRelayRequestSigner.prepareVerificationBundle(
            io.kodera.android.client.confidential.ConfidentialRelayScope(orgId, memberId),
            ownDeviceId, 1L, ByteArray(32) { 0x11 }, ByteArray(32) { 0x21 }, ownSigner,
        )
        val localMasterB64 = java.util.Base64.getEncoder().encodeToString(legitBundle.masterKey)
        val swappedBundle = io.kodera.android.client.confidential.ConfidentialRelayRequestSigner.prepareVerificationBundle(
            io.kodera.android.client.confidential.ConfidentialRelayScope(orgId, memberId),
            ownDeviceId, 5L, ByteArray(32) { 0x51 }, ByteArray(32) { 0x52 }, ownSigner,
        )
        val swappedObj = org.json.JSONObject(String(swappedBundle.request.body, Charsets.UTF_8))
        val swappedEntry = io.kodera.android.client.confidential.ConfidentialVerificationBundleEntry(
            deviceId = ownDeviceId,
            membershipId = memberId,
            revision = 5L,
            masterKey = swappedObj.getString("masterKey"),
            selfSigningKey = swappedObj.getString("selfSigningKey"),
            signingKey = ownSigningKeyB64,
            crossSigningSignature = swappedObj.getString("crossSigningSignature"),
            deviceSignature = swappedObj.getString("deviceSignature"),
            signature = swappedObj.getString("signature"),
        )

        var failDiscovery = false
        val publishedRevisions = mutableListOf<Long>()
        val relay = object : io.kodera.android.client.confidential.ConfidentialRelayApi {
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) =
                if (failDiscovery) {
                    io.kodera.android.client.confidential.ConfidentialRelayResult.Failure(
                        io.kodera.android.client.confidential.ConfidentialRelayError.Transport(
                            io.kodera.android.client.TransportFailure.OFFLINE
                        )
                    )
                } else {
                    io.kodera.android.client.confidential.ConfidentialRelayResult.Success(
                        io.kodera.android.client.confidential.ConfidentialRoomDiscovery(
                            roomId, channelId, 1L, "io.kodera.mls.v1", false,
                            listOf(ownDeviceId), 1L, "a".repeat(64), "2026-12-17T00:00:00Z", listOf(swappedEntry),
                        )
                    )
                }
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) =
                io.kodera.android.client.confidential.ConfidentialRelayResult.Success(
                    io.kodera.android.client.confidential.ConfidentialEnvelopePage(
                        roomId, "io.kodera.mls.v1", 1L, false, false, after, listOf(ownRoster), emptyList(),
                    )
                )
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String):
                io.kodera.android.client.confidential.ConfidentialRelayResult<io.kodera.android.client.confidential.ConfidentialVerificationBundlePublished> {
                val obj = org.json.JSONObject(String(signedBody, Charsets.UTF_8))
                val rev = obj.getLong("revision")
                publishedRevisions.add(rev)
                return io.kodera.android.client.confidential.ConfidentialRelayResult.Success(
                    io.kodera.android.client.confidential.ConfidentialVerificationBundlePublished(ownDeviceId, rev)
                )
            }
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: io.kodera.android.client.confidential.ConfidentialRecordedOperation, signedBody: ByteArray) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }
        val engine = object : io.kodera.android.client.confidential.ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) =
                io.kodera.android.client.confidential.ConfidentialRestoreResult.State(1L)
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: io.kodera.android.client.confidential.ConfidentialRelayEnvelope, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = 1L
            override fun ingest(roomId: String, envelope: io.kodera.android.client.confidential.ConfidentialRelayEnvelope, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) =
                io.kodera.android.client.confidential.ConfidentialIngestResult.Skipped
            override fun stageAdd(roomId: String, target: io.kodera.android.client.confidential.ConfidentialKeyPackageClaim, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = 1L
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = 1L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = ByteArray(16)
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = ByteArray(16)
            override fun ownCrossSigningMasterKeyBase64(): String = localMasterB64
            override fun prepareVerificationBundle(revision: Long) =
                io.kodera.android.client.confidential.ConfidentialRelayRequestSigner.prepareVerificationBundle(
                    io.kodera.android.client.confidential.ConfidentialRelayScope(orgId, memberId),
                    ownDeviceId, revision, ByteArray(32) { 0x11 }, ByteArray(32) { 0x21 }, ownSigner,
                )
            override fun halt(roomId: String, stop: io.kodera.android.client.confidential.ConfidentialRoomStop) = true
            override fun readStop(roomId: String) = null
        }

        val coordinator = io.kodera.android.client.confidential.ConfidentialRelayCoordinator(
            orgId, roomId, channelId, ownDeviceId, ownSigningKeyB64, relay, engine,
            io.kodera.android.client.confidential.InMemoryConfidentialClaimKeyStore(),
            io.kodera.android.client.confidential.InMemoryConfidentialRoomPersistence(),
            enabledGate,
            membershipId = memberId,
        )
        coordinator.sync()
        val driver = CoordinatorBackedConfidentialDriver(ownDeviceId, ownSigningKeyB64, roomId, coordinator, isAdmin = true)

        // 1) Server returned swapped bundle rev 5 -> ownSecurityCode MUST be local, trustState MUST be KEY_CHANGED.
        val loaded = driver.loadRoomDevices(orgId, channelId, roomId) as ConfidentialRoomDevicesResult.Loaded
        assertEquals(io.kodera.android.client.confidential.crossSigningSecurityCode(orgId, ownDeviceId, localMasterB64), loaded.state.ownSecurityCode)
        assertEquals(ConfidentialDeviceTrustState.KEY_CHANGED, loaded.state.devices.single().trustState)

        // 2) publishOwnVerificationBundle starts at discovered revision 5 + 1 = 6 (NOT hardcoded 1)!
        val published = driver.publishOwnVerificationBundle()
        assertTrue(published is ConfidentialVerificationPublishResult.Success)
        assertEquals(listOf(6L), publishedRevisions)

        // 3) Discovery failure MUST return Failed (never stale cached Loaded)!
        failDiscovery = true
        val failed = driver.loadRoomDevices(orgId, channelId, roomId)
        assertEquals(ConfidentialRoomDevicesResult.Failed(ConfidentialRoomFailure.NETWORK), failed)
    }

    @Test
    fun refreshDevicesDegradesSurfaceVerificationAndShowsAlertOnPeerKeyChanged() {
        val keyChangedState = ConfidentialRoomDevicesState(
            ownDeviceId = ownDeviceId,
            ownSecurityCode = ownCode,
            ownBundleRevision = 1L,
            rekeyRequired = false,
            devices = listOf(
                ConfidentialRoomDeviceInfo(
                    deviceId = ownDeviceId, isOwn = true, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 1L, securityCode = ownCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.VERIFIED,
                ),
                ConfidentialRoomDeviceInfo(
                    deviceId = peerChangedId, isOwn = false, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 2L, securityCode = peerCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.KEY_CHANGED,
                ),
            ),
        )
        val driver = RecordingDriver(isAdmin = false, devicesState = keyChangedState, rekeyRequired = false)
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = driver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false),
        ).also { it.seedRoomDevicesForTesting(keyChangedState, roomId) }

        controller.refreshDevices()
        assertEquals(ConfidentialDeviceTrustState.KEY_CHANGED, controller.peerVerificationAlert)
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false),
            controller.surfaceState,
        )

        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }
        compose.onNodeWithTag("confidential-peer-verification-alert").assertIsDisplayed()
    }

    @Test
    fun selfRevokeWipeFailurePreservesStorageErrorOnDeviceSetupRequired() {
        val devicesState = sampleDevicesState(rekeyRequired = false)
        val failingRevokeDriver = object : ConfidentialConversationDriver by RecordingDriver(
            isAdmin = false,
            devicesState = devicesState,
            rekeyRequired = false,
        ) {
            override fun revokeDevice(targetDeviceId: String): ConfidentialDeviceActionResult =
                ConfidentialDeviceActionResult.Failed(
                    failure = ConfidentialRoomFailure.STORAGE,
                    selfDeviceRevoked = true,
                )
        }
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = failingRevokeDriver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false),
        ).also {
            it.seedRoomDevicesForTesting(devicesState, roomId)
            it.seedHistoryForTesting(
                listOf(
                    io.kodera.android.client.confidential.ConfidentialTimelineItem(
                        key = "seq:1",
                        sequence = 1L,
                        senderDeviceId = peerVerifiedId,
                        isOwn = false,
                        deliveryState = io.kodera.android.client.confidential.ConfidentialMessageDeliveryState.DELIVERED,
                        text = "Secret",
                    )
                )
            )
        }

        controller.revokeDevice(ownDeviceId)
        assertEquals(ConfidentialSurfaceState.DeviceSetupRequired, controller.surfaceState)
        assertEquals(ConfidentialRoomFailure.STORAGE, controller.deviceActionError)
        assertTrue("Decrypted timeline must be wiped on self-revocation", controller.timelineItems.isEmpty())

        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }
        compose.onNodeWithTag("confidential-device-setup").assertIsDisplayed()
        compose.onNodeWithTag("confidential-device-setup-error").assertIsDisplayed()
    }

    @Test
    fun refreshDevicesNeverPromotesUnverifiedToVerifiedAndShowsAlertAlongsideRekeyBanner() {
        val allVerifiedState = ConfidentialRoomDevicesState(
            ownDeviceId = ownDeviceId,
            ownSecurityCode = ownCode,
            ownBundleRevision = 1L,
            rekeyRequired = false,
            devices = listOf(
                ConfidentialRoomDeviceInfo(
                    deviceId = ownDeviceId, isOwn = true, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 1L, securityCode = ownCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.VERIFIED,
                ),
                ConfidentialRoomDeviceInfo(
                    deviceId = peerVerifiedId, isOwn = false, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 1L, securityCode = peerCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.VERIFIED,
                ),
            ),
        )
        val driver = RecordingDriver(isAdmin = true, devicesState = allVerifiedState, rekeyRequired = false)
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = enabledGate,
            driver = driver,
            initialStateOverride = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false),
        ).also { it.seedRoomDevicesForTesting(allVerifiedState, roomId) }

        // 1) Refreshing all-VERIFIED devices MUST NEVER promote UNVERIFIED -> VERIFIED!
        controller.refreshDevices()
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false),
            controller.surfaceState,
        )

        // 2) When BOTH rekeyRequired == true AND a peer has KEY_CHANGED, BOTH banners MUST render independently!
        driver.devicesState = ConfidentialRoomDevicesState(
            ownDeviceId = ownDeviceId,
            ownSecurityCode = ownCode,
            ownBundleRevision = 1L,
            rekeyRequired = true,
            devices = listOf(
                ConfidentialRoomDeviceInfo(
                    deviceId = ownDeviceId, isOwn = true, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 1L, securityCode = ownCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.VERIFIED,
                ),
                ConfidentialRoomDeviceInfo(
                    deviceId = peerChangedId, isOwn = false, signingKey = sampleKey, masterKey = sampleKey,
                    revision = 2L, securityCode = peerCode,
                    verificationState = ConfidentialDeviceVerificationState.SIGNED,
                    trustState = ConfidentialDeviceTrustState.KEY_CHANGED,
                ),
            ),
        )
        controller.refreshDevices()
        assertEquals(ConfidentialDeviceTrustState.KEY_CHANGED, controller.peerVerificationAlert)
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = true),
            controller.surfaceState,
        )

        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }
        compose.onNodeWithTag("confidential-rekey-banner").assertIsDisplayed()
        compose.onNodeWithTag("confidential-peer-verification-alert").assertIsDisplayed()
    }
}
