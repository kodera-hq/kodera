package io.kodera.android.snapshots

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.kodera.android.session.WorkspaceNavigationState
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposeHarnessTests {
    @get:Rule val compose = createComposeRule()

    @Test fun semanticsNodeIsDisplayed() {
        compose.setContent { KoderaTheme { Text("Harness ready") } }
        compose.onNodeWithText("Harness ready").assertIsDisplayed()
    }

    @Test fun systemBackClosesConversationWithoutFinishingActivity() {
        lateinit var activity: ComponentActivity
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            var navigation by remember { mutableStateOf(WorkspaceNavigationState()) }
            var conversationOpen by remember { mutableStateOf(true) }
            BackHandler(enabled = navigation.canGoBack(conversationOpen)) {
                navigation = navigation.back(conversationOpen)
                conversationOpen = false
            }
            KoderaTheme { Text(if (conversationOpen) "Conversation" else "Channel list") }
        }
        compose.onNodeWithText("Conversation").assertIsDisplayed()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Channel list").assertIsDisplayed()
        compose.onNodeWithText("Conversation").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(activity.isFinishing)
            assertFalse(activity.isDestroyed)
        }
    }
}
