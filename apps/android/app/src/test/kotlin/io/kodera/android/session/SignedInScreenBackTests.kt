package io.kodera.android.session

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.proximity.*
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SignedInScreenBackTests : DebugComposeTest() {
    @Test fun finishingSignOutStaysVisibleAcrossLoadingTabsAndWorkspaceSignOut() {
        var member by mutableStateOf<MemberState>(MemberState.Loading)
        var workspace by mutableStateOf<WorkspaceViewState>(WorkspaceViewState.Hidden)
        var retries = 0
        var signedOutWorkspace: String? = null
        compose.setContent { KoderaTheme {
            SignedInScreen(member, workspace, {}, {}, {}, {}, signOutFinishing = true,
                onSignOutRetry = { retries++ }, onSignOutWorkspace = { signedOutWorkspace = it })
        } }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        fun text(id: Int) = resources.getString(id)
        compose.onNodeWithText(text(io.kodera.android.R.string.sign_out_finishing)).assertIsDisplayed()
        compose.onNodeWithText(text(io.kodera.android.R.string.conversation_retry_send)).performClick()
        assertEquals(1, retries)
        compose.runOnIdle { member = blockingMember; workspace = blockingWorkspace() }
        for (tab in listOf(io.kodera.android.R.string.workspace_tab_profile, io.kodera.android.R.string.workspace_tab_proximity)) {
            compose.onNodeWithText(text(tab)).performClick()
            compose.onNodeWithText(text(io.kodera.android.R.string.sign_out_finishing)).assertIsDisplayed()
        }
        compose.onNodeWithText(text(io.kodera.android.R.string.workspace_tab_profile)).performClick()
        compose.onNodeWithText(text(io.kodera.android.R.string.workspace_sign_out)).performScrollTo().performClick()
        assertEquals((blockingWorkspace().snapshot).organisationId, signedOutWorkspace)
    }

    @Test fun signedOutEntryShowsFinishingAndRetryBeforeSignIn() {
        var retries = 0
        compose.setContent { KoderaTheme {
            io.kodera.android.entry.OrganisationEntryScreen(io.kodera.android.entry.OrganisationEntryState(),
                {}, {}, {}, {}, {}, signOutFinishing = true, onSignOutRetry = { retries++ })
        } }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        compose.onNodeWithText(resources.getString(io.kodera.android.R.string.sign_out_finishing)).assertIsDisplayed()
        compose.onNodeWithText(resources.getString(io.kodera.android.R.string.conversation_retry_send)).performClick()
        assertEquals(1, retries)
    }

    @Test fun blockingTimerFollowsVirtualClockAndResetsForEveryAttempt() {
        var attempt by mutableLongStateOf(1L)
        var member by mutableStateOf<MemberState>(MemberState.Loading)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            KoderaTheme { BlockingStateScreen(member, WorkspaceViewState.Hidden,
                onRetry = { attempt++ }, onCheckAgain = {}, onSignOut = {}, readAttemptId = attempt) }
        }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        val loading = resources.getString(io.kodera.android.R.string.shell_blocked_loading)
        val slow = resources.getString(io.kodera.android.R.string.shell_blocked_slow)
        val retry = resources.getString(io.kodera.android.R.string.session_retry)
        val start = compose.mainClock.currentTime
        fun advanceTo(elapsed: Long) = compose.mainClock.advanceTimeBy(
            start + elapsed - compose.mainClock.currentTime, ignoreFrameDuration = true)
        advanceTo(399L)
        compose.onNodeWithText(loading).assertDoesNotExist()
        advanceTo(400L)
        // Publish the deadline change on the next rendering frame.
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(loading).assertIsDisplayed()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
        advanceTo(4_999L)
        compose.onNodeWithText(slow).assertDoesNotExist()
        advanceTo(5_000L)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(slow).assertIsDisplayed()
        compose.onNodeWithText(retry).performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(loading).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(400L)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(loading).assertIsDisplayed()
        // Background invalidation advances the attempt even while member stays Loading.
        compose.runOnIdle { attempt++ }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(loading).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_000L)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(slow).assertIsDisplayed()
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { member = MemberState.CoreUnavailable }
        compose.onNodeWithText(resources.getString(io.kodera.android.R.string.shell_blocked_unavailable_title)).assertIsFocused()
        compose.runOnIdle { member = MemberState.Loading; attempt++ }
        compose.onNodeWithText(loading).assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(400L)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(loading).assertIsDisplayed()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
    }

    @Test fun blockingHasNoTabsAndForegroundReadKeepsTheShell() {
        var member by mutableStateOf<MemberState>(MemberState.NoOrganisationYet)
        var workspace by mutableStateOf<WorkspaceViewState>(WorkspaceViewState.Hidden)
        var opens = 0
        compose.setContent {
            KoderaTheme { SignedInScreen(member, workspace, {}, {}, {}, {}, onOpenChannel = { _, _ -> opens++ }) }
        }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        val channels = resources.getString(io.kodera.android.R.string.workspace_tab_channels)
        val profile = resources.getString(io.kodera.android.R.string.workspace_tab_profile)
        compose.onNodeWithText(channels).assertDoesNotExist()
        compose.onNodeWithText(profile).assertDoesNotExist()
        compose.runOnIdle { member = blockingMember; workspace = blockingWorkspace() }
        compose.onNodeWithText(channels).assertIsDisplayed()
        compose.onNodeWithText(profile).performClick()
        compose.runOnIdle {
            workspace = WorkspaceViewState.Rereading(requireNotNull(shellPresentation(member, workspace)))
            member = MemberState.Loading
        }
        compose.onNodeWithText(profile).assertIsSelected()
        compose.onNodeWithText(channels).performClick()
        compose.onNodeWithText("General").assertIsDisplayed()
        compose.onNodeWithText("General").performClick()
        assertEquals(0, opens)
        compose.runOnIdle { member = MemberState.NoOrganisationYet; workspace = WorkspaceViewState.Hidden }
        compose.onNodeWithText(channels).assertDoesNotExist()
        compose.onNodeWithText("General").assertDoesNotExist()
    }

    @Test fun retainedProfileAndAroundMeStayVisibleWithoutActions() {
        var member by mutableStateOf<MemberState>(blockingMember)
        var workspace by mutableStateOf<WorkspaceViewState>(blockingWorkspace())
        val radio = VoluntaryProximitySessionController(
            object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) {}
                override fun stopAll() {}
            }, object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) {}
                override fun stopAll() {}
            }, RuntimeProximityPermissionChecker({ 33 }, { true }))
        var actions = 0
        compose.setContent {
            KoderaTheme { SignedInScreen(member, workspace, {}, {}, {}, {},
                voluntaryProximityController = radio, onActivateProximity = { actions++ },
                onOpenProximityChannel = { actions++ }) }
        }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        fun text(id: Int) = resources.getString(id)
        compose.onNodeWithText(text(io.kodera.android.R.string.workspace_tab_profile)).performClick()
        compose.onNodeWithText("Member").assertIsDisplayed()
        compose.runOnIdle {
            workspace = WorkspaceViewState.Rereading(requireNotNull(shellPresentation(member, workspace)))
            member = MemberState.Loading
        }
        compose.onNodeWithText("Member").assertIsDisplayed()
        compose.onNodeWithText(text(io.kodera.android.R.string.workspace_tab_proximity)).performClick()
        compose.onNodeWithText(text(io.kodera.android.R.string.proximity_voluntary_workspace_pending)).assertDoesNotExist()
        compose.onNodeWithText(text(io.kodera.android.R.string.proximity_voluntary_activate)).assertIsNotEnabled()
        compose.onNodeWithText(text(io.kodera.android.R.string.proximity_voluntary_open_thread)).assertDoesNotExist()
        assertEquals(0, actions)
        compose.runOnIdle { radio.close() }
    }

    @Test fun workspaceSetupMustBeReadyBeforeChannelRowsCanOpen() {
        var workspace by mutableStateOf<WorkspaceViewState>(blockingWorkspace())
        var opens = 0
        compose.setContent {
            KoderaTheme { SignedInScreen(blockingMember, workspace, {}, {}, {}, {}, onOpenChannel = { _, _ -> opens++ }) }
        }
        for (setup in listOf(WorkspaceSetupState.PENDING,
            WorkspaceSetupState.RUNNING, WorkspaceSetupState.FAILED)) {
            compose.runOnIdle { workspace = blockingWorkspace(setup).copy(shellWasVisible = true) }
            compose.onNodeWithText("General").performClick()
            assertEquals(0, opens)
        }
        compose.runOnIdle { workspace = blockingWorkspace() }
        compose.onNodeWithText("General").performClick()
        assertEquals(1, opens)
    }

    @Test fun systemBackFromProductionConversationReturnsToChannelsThenLeavesActivity() {
        lateinit var activity: ComponentActivity
        var conversation by mutableStateOf<ChannelConversationController?>(null)
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme {
                SignedInScreen(blockingMember, blockingWorkspace(), {}, {}, {}, {},
                    activeConversation = conversation,
                    onOpenChannel = { channel, organisation ->
                        conversation = ChannelConversationController(requireNotNull(ChannelConversationScope.fromChannel(organisation, channel)))
                    }, onCloseChannel = { conversation?.clear(); conversation = null })
            }
        }
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        val channelTab = resources.getString(io.kodera.android.R.string.workspace_tab_channels)
        val back = resources.getString(io.kodera.android.R.string.conversation_back)
        compose.onNodeWithText("General").performClick()
        compose.onNodeWithText(back).assertIsDisplayed()
        compose.onNodeWithText(channelTab).assertDoesNotExist()
        compose.runOnIdle { assertNotNull(conversation) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("General").assertIsDisplayed()
        compose.onNodeWithText(channelTab).assertIsDisplayed()
        compose.onNodeWithText(back).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(conversation)
            assertFalse(activity.isFinishing); assertFalse(activity.isDestroyed)
            activity.onBackPressedDispatcher.onBackPressed()
        }
        compose.runOnIdle { assertTrue(activity.isFinishing || activity.isDestroyed) }
    }
}
