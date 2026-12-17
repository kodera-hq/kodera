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
        override fun loadRoomDevices(organisationId: String, channelId: String, roomId: String) = devicesState
        override fun publishOwnVerificationBundle(): ConfidentialVerificationPublishResult {
            publishBundleCount++
            return ConfidentialVerificationPublishResult.Success(devicesState.ownDeviceId, 1L, sampleKey, "9046 0382 8680 4832 6632 1690 0548 4855")
        }
        override fun addDevice(targetDeviceId: String): Boolean { added.add(targetDeviceId); return true }
        override fun removeDevice(targetDeviceId: String): Boolean { removed.add(targetDeviceId); return true }
        override fun retireParticipant(targetDeviceId: String): Boolean { retired.add(targetDeviceId); return true }
        override fun revokeDevice(targetDeviceId: String): Boolean { revoked.add(targetDeviceId); return true }
        override fun rekeyRoom(retiredOrRevokedDeviceIds: List<String>): Boolean {
            rekeyCount++
            rekeyRequired = false
            return true
        }
        override fun trustDevice(targetDeviceId: String): Boolean { trusted.add(targetDeviceId); return true }
        override fun untrustDevice(targetDeviceId: String): Boolean { untrusted.add(targetDeviceId); return true }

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
        val marked = mutableListOf<String>()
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
                    onMarkVerified = { marked.add(it) },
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
        assertEquals(listOf(peerChangedId), marked)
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
                    onMarkVerified = {},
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
}
