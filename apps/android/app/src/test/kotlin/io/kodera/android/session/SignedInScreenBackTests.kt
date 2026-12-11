package io.kodera.android.session

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import io.kodera.android.snapshots.DebugComposeTest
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
