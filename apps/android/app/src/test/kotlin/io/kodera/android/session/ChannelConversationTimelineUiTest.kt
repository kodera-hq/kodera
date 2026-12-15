package io.kodera.android.session

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import io.kodera.android.R
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChannelConversationTimelineUiTest : DebugComposeTest() {
    private val scope = ChannelConversationScope("organisation", "channel", "General", "Channel topic",
        ChannelKind.TEXT, ChannelRoomState.READY, false)
    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private fun label(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun show(controller: ChannelConversationController, onBack: () -> Unit = {}) {
        compose.setContent { KoderaTheme { ChannelConversationScreen(controller, onBack) } }
    }

    @Test @Config(fontScale = 2f)
    fun largeHeaderWrapsAndRefreshClearsTheStatusAnnouncement() {
        val transport = ConversationCallTransport()
        val name = "Community planning"
        val controller = ChannelConversationController(scope.copy(channelName = name, kind = ChannelKind.AUDIO), transport)
        controller.bootstrap()
        transport.failure = MatrixClientError.TRANSPORT
        var backedOut = false
        show(controller) { backedOut = true }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(name) and heading).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertFalse(layouts.single().hasVisualOverflow)
        val topicLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(scope.channelTopic).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(topicLayouts) }
        assertFalse(topicLayouts.single().hasVisualOverflow)
        compose.onNode(hasText(label(R.string.conversation_status_refresh_failed)) and polite).assertIsDisplayed()
        compose.runOnIdle { transport.failure = null }
        compose.onNodeWithContentDescription(label(R.string.conversation_sync_refresh)).performClick()
        compose.onNodeWithText(label(R.string.conversation_status_refresh_failed)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        assertTrue(backedOut)
    }

    @Test fun loadingThenFailureThenMemberRetryShowsEmptyTimeline() {
        val transport = ConversationCallTransport().apply { failure = MatrixClientError.TRANSPORT }
        val controller = ChannelConversationController(scope, transport, initialForeground = false)
        show(controller)
        compose.onNode(hasText(label(R.string.conversation_status_connecting)) and polite).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.conversation_empty_timeline)).assertDoesNotExist()
        compose.runOnIdle { controller.onForegroundChanged(true) }
        compose.onNode(hasText(label(R.string.conversation_load_error)) and heading).assertIsDisplayed()
        compose.runOnIdle { transport.failure = null }
        compose.onNodeWithText(label(R.string.conversation_retry_send)).performClick()
        compose.onNode(hasText(label(R.string.conversation_empty_timeline)) and heading).assertIsDisplayed()
        assertEquals(2, transport.bootstrapRequests)
    }

    @Test fun continuationAlignsUnderTheLeaderAndKeepsItsActions() {
        val transport = ConversationCallTransport()
        val room = transport.batch.plaintextAllowedRooms.single()
        val noon = LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val first = MatrixRawTimelineEvent("m.room.message", "\$first", "@river:example.org", noon, "m.text", "First post")
        val next = first.copy(eventId = "\$second", originServerTs = noon + 1, body = "Second post")
        transport.batch = MatrixSyncBatch("s", mapOf(room to listOf(first, next)), plaintextAllowedRooms = setOf(room))
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        compose.onNode(hasText(label(R.string.conversation_date_today)) and heading).assertIsDisplayed()
        compose.onAllNodesWithText("river").assertCountEquals(1)
        compose.onAllNodesWithText("R", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithContentDescription("river", substring = true).assertIsDisplayed()
        val leader = compose.onNodeWithText("First post").assertIsDisplayed().fetchSemanticsNode()
        val continuation = compose.onNodeWithText("Second post").assertIsDisplayed().fetchSemanticsNode()
        assertEquals(leader.boundsInRoot.left, continuation.boundsInRoot.left, 0f)
        for (action in listOf(R.string.conversation_reply_action, R.string.conversation_react_action, R.string.conversation_share_action)) {
            compose.onAllNodesWithText(label(action)).assertCountEquals(2)
        }
        compose.onAllNodesWithText(label(R.string.conversation_reply_action))[1].performClick()
        compose.runOnIdle { assertEquals(next.eventId, controller.activeReplyTarget?.eventId) }
    }

    @Test fun failedMessageInTimelineRetainsRetryAndDeleteAccessibilityActions() {
        val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
        val controller = ChannelConversationController(scope, transport)
        controller.bootstrap()
        controller.updateComposerText("Unsent post")
        controller.sendComposerMessage()
        show(controller)
        val failed = compose.onNode(hasText("Unsent post") and SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, label(R.string.conversation_failed_status)))
        val actions = failed.assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf(label(R.string.conversation_failed_retry), label(R.string.conversation_failed_delete)),
            actions.map { it.label })
    }
}
