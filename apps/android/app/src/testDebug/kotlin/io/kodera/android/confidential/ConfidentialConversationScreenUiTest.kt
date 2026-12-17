package io.kodera.android.confidential

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.kodera.android.R
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.client.confidential.ConfidentialMessageDeliveryState
import io.kodera.android.client.confidential.ConfidentialQuarantineReason
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialTimelineItem
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.client.confidential.ConfidentialVisibleAttachment
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.ChannelConversationController
import io.kodera.android.session.ChannelConversationScope
import io.kodera.android.session.ChannelConversationScreen
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.settings.ChannelSectionCollapseStore
import io.kodera.android.settings.KeyValueBacking
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.screens.ChannelListScreen
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConfidentialConversationScreenUiTest : DebugComposeTest() {
    private val orgId = "11111111-1111-4111-8111-111111111111"
    private val channelId = "22222222-2222-4222-8222-222222222222"
    private val ownDeviceId = "44444444-4444-4444-8444-444444444444"
    private val peerDeviceId = "55555555-5555-4555-8555-555555555555"
    private val scope = ChannelConversationScope(
        organisationId = orgId,
        channelId = channelId,
        channelName = "Board Confidential",
        channelTopic = "Encrypted topic",
        kind = ChannelKind.TEXT,
        roomState = ChannelRoomState.READY,
        isConfidential = true,
    )
    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")

    private fun label(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    private fun controllerWithState(
        state: ConfidentialSurfaceState,
        history: List<ConfidentialTimelineItem> = emptyList(),
        driver: ConfidentialConversationDriver? = null,
    ): ConfidentialConversationController = ConfidentialConversationController(
        scope = scope,
        featureGate = enabledGate,
        driver = driver,
        initialStateOverride = state,
    ).also { it.seedHistoryForTesting(history) }

    @Test
    fun featureDisabledAndReleaseDisabledShowFailClosedNoticeWithNoComposer() {
        val controller = controllerWithState(ConfidentialSurfaceState.ReleaseDisabled)
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-release-disabled").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_release_disabled_body)).assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer").assertDoesNotExist()
        compose.onNodeWithTag("confidential-retry-button").assertDoesNotExist()
    }

    @Test
    fun deviceLockedAndSetupRequiredRenderExpectedGuidance() {
        val fakeDriver = object : ConfidentialConversationDriver {
            var unlocked = 0
            override fun checkDeviceStatus() = ConfidentialDeviceStatus.Locked
            override fun unlockDevice(): Boolean {
                unlocked++
                return false
            }
            override fun resolveRoom(organisationId: String, channelId: String) =
                ConfidentialRoomDiscoveryOutcome.RelayUnavailable()
            override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                ConfidentialSyncOutcome.RelayUnavailable()
            override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.NETWORK)
        }
        val controller = controllerWithState(ConfidentialSurfaceState.DeviceLocked, driver = fakeDriver)
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-device-locked").assertIsDisplayed()
        compose.onNodeWithTag("confidential-unlock-button").assertIsDisplayed().performClick()
        assertEquals(1, fakeDriver.unlocked)
        compose.onNodeWithTag("confidential-composer").assertDoesNotExist()
    }

    @Test
    fun relayUnavailableShowsWarningBannerRetryAfterAndRetryButton() {
        val controller = controllerWithState(ConfidentialSurfaceState.RelayUnavailable(retryAfterSeconds = 45))
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-relay-unavailable").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_service_unavailable)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_retry_after_hint, 45)).assertIsDisplayed()
        compose.onNodeWithTag("confidential-retry-button").assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer").assertDoesNotExist()
    }

    @Test
    fun awaitingKeysShowsCopyableMonospaceDeviceIdAndHidesCreateWhenRoomExists() {
        val controller = controllerWithState(
            ConfidentialSurfaceState.AwaitingKeys(ownDeviceId = ownDeviceId, roomExists = true),
            driver = object : ConfidentialConversationDriver {
                override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(ownDeviceId, "k")
                override fun resolveRoom(organisationId: String, channelId: String) =
                    ConfidentialRoomDiscoveryOutcome.AwaitingKeys(ownDeviceId, roomExists = true)
                override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                    ConfidentialSyncOutcome.AwaitingKeys(ownDeviceId, roomExists = true)
                override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                    ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.NOT_READY)
            },
        )
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-own-device").assertIsDisplayed()
        compose.onNodeWithText(ownDeviceId).assertIsDisplayed()
        compose.onNodeWithTag("confidential-create-button").assertDoesNotExist()

        compose.onNodeWithTag("confidential-copy-device-button").performClick()
        val clipboard = RuntimeEnvironment.getApplication()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(ownDeviceId, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun awaitingKeysShowsCreateButtonWhenRoomDoesNotExist() {
        val controller = controllerWithState(
            ConfidentialSurfaceState.AwaitingKeys(ownDeviceId = ownDeviceId, roomExists = false),
            driver = object : ConfidentialConversationDriver {
                override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(ownDeviceId, "k")
                override fun resolveRoom(organisationId: String, channelId: String) =
                    ConfidentialRoomDiscoveryOutcome.AwaitingKeys(ownDeviceId, roomExists = false)
                override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                    ConfidentialSyncOutcome.AwaitingKeys(ownDeviceId, roomExists = false)
                override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                    ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.NOT_READY)
            },
        )
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-create-button").assertIsDisplayed()
    }

    @Test
    fun terminalStopHidesComposerAndRetryWhilePreservingReadOnlyHistory() {
        val history = listOf(
            ConfidentialTimelineItem(
                key = "seq:1",
                sequence = 1L,
                senderDeviceId = peerDeviceId,
                isOwn = false,
                deliveryState = ConfidentialMessageDeliveryState.DELIVERED,
                text = "Historical encrypted decision",
            )
        )
        val controller = controllerWithState(
            ConfidentialSurfaceState.TerminalStop(ConfidentialRoomStop.CATCH_UP_REQUIRED),
            history = history,
        )
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-terminal-stop").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_terminal_catchup)).assertIsDisplayed()
        compose.onNodeWithText("Historical encrypted decision").assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer").assertDoesNotExist()
        compose.onNodeWithTag("confidential-retry-button").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.confidential_retry_action)).assertDoesNotExist()
    }

    @Test
    fun readyVerifiedUnverifiedAndRekeyStatesRenderTimelineAttachmentsAndComposerControls() {
        val history = listOf(
            ConfidentialTimelineItem(
                key = "seq:1",
                sequence = 1L,
                senderDeviceId = ownDeviceId,
                isOwn = true,
                deliveryState = ConfidentialMessageDeliveryState.DELIVERED,
                text = "Verified message",
                attachments = listOf(
                    ConfidentialVisibleAttachment(
                        attachmentId = "77777777-7777-4777-8777-777777777777",
                        name = "contract.pdf",
                        mime = "application/pdf",
                        sizeBytes = 2048L,
                    )
                ),
            ),
            ConfidentialTimelineItem(
                key = "seq:2",
                sequence = 2L,
                senderDeviceId = ownDeviceId,
                isOwn = true,
                deliveryState = ConfidentialMessageDeliveryState.UNSAVED,
                text = "Pending local save",
            ),
            ConfidentialTimelineItem(
                key = "seq:3",
                sequence = 3L,
                senderDeviceId = peerDeviceId,
                isOwn = false,
                deliveryState = ConfidentialMessageDeliveryState.UNDECRYPTABLE,
                text = null,
            ),
        )
        val controller = controllerWithState(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false),
            history = history,
        )
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithText(label(R.string.confidential_boundary_verified)).assertIsDisplayed()
        compose.onNodeWithText("Verified message").assertIsDisplayed()
        compose.onNodeWithText(
            label(R.string.confidential_attachment_protected, "contract.pdf", "2.0 KB")
        ).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_delivery_unsaved)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_undecryptable)).assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer").assertIsDisplayed()
        compose.onNodeWithTag("confidential-composer-input").performTextInput("Hello")
        compose.onNodeWithTag("confidential-send-button").assertIsEnabled()

        // Switch to unverified -> warning pill + banner.
        compose.runOnIdle {
            controller.applySurfaceStateForTesting(
                ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false)
            )
        }
        compose.onNodeWithTag("confidential-unverified-banner").assertIsDisplayed()

        // Switch to rekeyRequired -> rekey banner + send disabled.
        compose.runOnIdle {
            controller.applySurfaceStateForTesting(
                ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = true)
            )
        }
        compose.onNodeWithTag("confidential-rekey-banner").assertIsDisplayed()
        compose.onNodeWithTag("confidential-send-button").assertIsNotEnabled()
    }

    @Test
    fun transientFailureShowsRetryAndPreservesHistoryAndQuarantinedBlocksEverything() {
        val history = listOf(
            ConfidentialTimelineItem(
                key = "seq:1",
                sequence = 1L,
                senderDeviceId = peerDeviceId,
                isOwn = false,
                deliveryState = ConfidentialMessageDeliveryState.DELIVERED,
                text = "Still readable during outage",
            )
        )
        val controller = controllerWithState(
            ConfidentialSurfaceState.TransientFailure(ConfidentialRoomFailure.NETWORK),
            history = history,
        )
        compose.setContent { KoderaTheme { ConfidentialConversationScreen(controller, onBack = {}) } }

        compose.onNodeWithTag("confidential-transient-failure").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_retry_action)).assertIsDisplayed()
        compose.onNodeWithText("Still readable during outage").assertIsDisplayed()

        compose.runOnIdle {
            controller.quarantine(ConfidentialQuarantineReason.MARKER_REMOVED)
        }
        compose.onNodeWithTag("confidential-quarantined").assertIsDisplayed()
        compose.onNodeWithText("Still readable during outage").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.confidential_retry_action)).assertDoesNotExist()
    }

    @Test
    fun channelConversationScreenRoutesConfidentialChannelsAwayFromPlaintextComposer() {
        val ordinaryController = ChannelConversationController(scope = scope)
        val confidentialController = controllerWithState(
            ConfidentialSurfaceState.UnsupportedFeature(ConfidentialUnsupportedReason.LEGACY_ENCRYPTION)
        )
        compose.setContent {
            KoderaTheme {
                ChannelConversationScreen(
                    controller = ordinaryController,
                    onBack = {},
                    confidentialController = confidentialController,
                )
            }
        }
        compose.onNodeWithTag("confidential-screen").assertIsDisplayed()
        compose.onNodeWithTag("confidential-unsupported").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_unsupported_legacy)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.conversation_composer_placeholder)).assertDoesNotExist()
    }

    @Test
    fun channelListShowsConfidentialLockBadgeRedactsExcerptAndRefusesConfidentialVoiceCalls() {
        val ordinary = WorkspaceChannel(
            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            kind = ChannelKind.TEXT,
            name = "General",
            templateKey = null,
            topic = "Public",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = false,
        )
        val confidential = WorkspaceChannel(
            id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            kind = ChannelKind.TEXT,
            name = "Legal Vault",
            templateKey = null,
            topic = "Private",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = true,
        )
        val confidentialVoice = WorkspaceChannel(
            id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
            kind = ChannelKind.AUDIO,
            name = "Secret Call",
            templateKey = null,
            topic = "",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = true,
        )
        val workspace = WorkspaceViewState.Loaded(
            WorkspaceSnapshot(
                organisationId = orgId,
                state = WorkspaceState.INITIALISED,
                setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                canInitialise = false,
                id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                categories = emptyList(),
                uncategorisedChannels = listOf(ordinary, confidential, confidentialVoice),
            )
        )
        val store = ChannelSectionCollapseStore(object : KeyValueBacking {
            private val map = mutableMapOf<String, String>()
            override fun getString(key: String) = map[key]
            override fun putString(key: String, value: String) { map[key] = value }
        })

        compose.setContent {
            KoderaTheme {
                ChannelListScreen(
                    organisationName = "Kodera",
                    workspace = workspace,
                    actionsEnabled = true,
                    onRefresh = {},
                    onOpenProximity = null,
                    onOpenChannel = { _, _ -> },
                    collapseStore = store,
                )
            }
        }

        // Confidential channel exposes confidential state description & redacted subtitle; ordinary does not.
        compose.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                label(R.string.kit_channel_confidential),
            )
        ).assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.confidential_channel_row_redacted)).assertCountEquals(2)
        compose.onNodeWithText("General").assertIsDisplayed()

        // Tapping a confidential voice channel opens the clean refusal sheet (never starting a call).
        compose.onNodeWithText("Secret Call").performClick()
        compose.onNodeWithText(label(R.string.confidential_unsupported_calls_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.confidential_unsupported_calls)).assertIsDisplayed()
    }
}
