package io.kodera.android.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.SemanticsMatcher
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import io.kodera.android.client.MatrixClientError
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.snapshots.SnapshotReference
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.tokens.KoderaTokens
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "fr-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FailedConversationSnapshotTests : DebugComposeTest() {
    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi")
    fun dark() = snapshot("dark")

    @Test @Config(qualifiers = "fr-w393dp-h852dp-notnight-xxhdpi")
    fun light() = snapshot("light")

    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi", fontScale = 2f)
    fun large() = snapshot("large", fontScale = 2f)

    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi")
    fun offlineDark() = snapshot("offline-dark", offline = true)

    private fun snapshot(variant: String, fontScale: Float = 1f, offline: Boolean = false) {
        val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
        val controller = ChannelConversationController(ChannelConversationScope("organisation", "channel", "general", "",
            ChannelKind.TEXT, ChannelRoomState.READY, false), transport)
        controller.bootstrap()
        controller.updateComposerText("Can we meet here tomorrow?")
        controller.sendComposerMessage()
        if (offline) { transport.failure = MatrixClientError.TRANSPORT; controller.refreshSync() }
        val message = controller.messages.single()
        val announcements = mutableListOf<String>()
        compose.setContent {
            assertEquals(fontScale, LocalDensity.current.fontScale)
            // Resolve the light/dark palette from the configured system setting.
            KoderaTheme {
                Box(Modifier.testTag("failed-row").fillMaxWidth().background(LocalKoderaPalette.current.page)
                    .padding(KoderaTokens.Space.s4)) {
                    FailedConversationMessageItem(message, controller.canRetrySend, controller.failedSendHintRes,
                        controller::retryFailedMessage, controller::deleteFailedMessage, announcements::add)
                }
            }
        }
        val row = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        row.assertCountEquals(1)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).assertCountEquals(0)
        val minimum = KoderaTokens.Space.s12.value * compose.density.density
        // The visual status also clears its semantics: only the two action targets reach 48 dp.
        val visualButtons = compose.onAllNodes(SemanticsMatcher("cleared visual content") {
            it.config.isClearingSemantics
        }, useUnmergedTree = true).fetchSemanticsNodes().filter { it.boundsInRoot.height >= minimum }
        assertEquals(2, visualButtons.size)
        for (button in visualButtons) {
            assertTrue(button.boundsInRoot.width >= minimum)
            assertTrue(button.boundsInRoot.height >= minimum)
        }
        val semantics = row[0].fetchSemanticsNode().config
        assertEquals("Non envoyé", semantics[SemanticsProperties.StateDescription])
        assertFalse(semantics.contains(SemanticsProperties.ContentDescription))
        assertFalse(semantics[SemanticsProperties.Text].any { it.text.contains("Non envoyé") })
        row[0].assertTextContains(message.body)
        val actions = semantics[SemanticsActions.CustomActions]
        assertEquals(if (offline) listOf("Supprimer") else listOf("Réessayer", "Supprimer"), actions.map { it.label })
        SnapshotReference.capture("p0-conv-android-failed-row-$variant",
            RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))) { path, options ->
            compose.onNodeWithTag("failed-row").captureRoboImage(filePath = path.path, roborazziOptions = options)
        }
        compose.runOnIdle {
            if (!offline) {
                assertTrue(actions.first().action())
                assertEquals(listOf(message.transactionId, message.transactionId), transport.sentTransactions)
            }
            assertTrue(actions.last().action())
            assertTrue(controller.messages.isEmpty())
            assertEquals(listOf("Message non envoyé supprimé."), announcements)
            assertFalse(actions.last().action())
            assertEquals(1, announcements.size)
            controller.clear()
        }
    }
}
