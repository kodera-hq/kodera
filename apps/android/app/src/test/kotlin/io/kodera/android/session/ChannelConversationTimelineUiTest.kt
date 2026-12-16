package io.kodera.android.session

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import io.kodera.android.R
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.domain.AttachmentMimeType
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
import org.robolectric.Shadows.shadowOf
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
        compose.onNodeWithText(label(R.string.conversation_reply_action)).assertDoesNotExist()
        val actions = compose.onAllNodesWithContentDescription(label(R.string.conversation_message_actions))
        actions.assertCountEquals(2)
        actions[1].performClick()
        compose.onNodeWithText(label(R.string.conversation_reply_action)).performClick()
        compose.runOnIdle { assertEquals(next.eventId, controller.activeReplyTarget?.eventId) }
        compose.onNodeWithContentDescription(label(R.string.conversation_cancel_reply)).performClick()
        compose.runOnIdle { assertNull(controller.activeReplyTarget) }
        compose.onNodeWithText("First post").performTouchInput { swipeRight() }
        compose.runOnIdle { assertEquals(first.eventId, controller.activeReplyTarget?.eventId) }
    }

    private fun post(index: Int, sender: String = "@river:example.org") =
        MatrixRawTimelineEvent("m.room.message", "\$post$index", sender, 1_800_000_000_000L + index, "m.text", "Post $index")

    private fun ConversationCallTransport.receive(vararg posts: MatrixRawTimelineEvent) {
        val room = batch.plaintextAllowedRooms.single()
        batch = MatrixSyncBatch("s", mapOf(room to posts.toList()), plaintextAllowedRooms = setOf(room))
    }

    @Test @Config(fontScale = 2f)
    fun longPressAndMoreOpenActionsForReactionCopyAndShare() {
        val transport = ConversationCallTransport().apply { receive(post(1)) }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        val more = compose.onNodeWithContentDescription(label(R.string.conversation_message_actions))
        compose.onNodeWithText("Post 1").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("👍").performClick()
        compose.onNodeWithContentDescription("👍 1").assertIsSelected().performClick()
        compose.runOnIdle { assertTrue(controller.messages.single().reactions.isEmpty()) }

        more.performClick()
        compose.onNodeWithText(label(R.string.conversation_copy_action)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.conversation_message_copied)).assertIsDisplayed()
        val app = RuntimeEnvironment.getApplication()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("Post 1", clipboard.primaryClip?.getItemAt(0)?.text)

        more.performClick()
        compose.onNodeWithText(label(R.string.conversation_share_action)).performScrollTo().performClick()
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("#General — river: Post 1", send.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test @Config(fontScale = 2f)
    fun composerSupportsAttachmentsTextAndSendAsAvailabilityChanges() {
        val transport = ConversationCallTransport().apply { failure = MatrixClientError.TRANSPORT }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        val attach = compose.onNodeWithContentDescription(label(R.string.conversation_attach_action))
        val input = compose.onNodeWithContentDescription(label(R.string.conversation_composer_placeholder))
        val send = compose.onNodeWithContentDescription(label(R.string.conversation_send_action))
        attach.assertIsNotEnabled()
        input.assertIsNotEnabled()
        send.assertIsNotEnabled()

        compose.runOnIdle {
            transport.failure = null
            controller.retryByMember()
        }
        attach.assertIsEnabled().performClick()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.action)
        input.assertIsEnabled()
        send.assertIsNotEnabled()
        compose.runOnIdle {
            controller.stageAttachment(AttachmentUploadPayload("notes.txt", AttachmentMimeType.PLAIN_TEXT, byteArrayOf(1)))
        }
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        send.assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.conversation_remove_attachment)).performClick()
        send.assertIsNotEnabled()
        input.performTextInput("A new post")
        send.assertIsEnabled().performClick()
        send.assertIsNotEnabled()
        compose.onNodeWithText("A new post").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, transport.sentTransactions.size) }
    }

    @Test fun jumpCountsMessagesFromAnotherDeviceWhileReadingHistoryAndFollowsTheTailAfterTap() {
        val transport = ConversationCallTransport().apply { receive(*(1..30).map { post(it) }.toTypedArray()) }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        val jump = compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom))
        compose.onNodeWithText("Post 30").assertIsDisplayed()
        jump.assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        jump.assertIsDisplayed()
        compose.runOnIdle {
            transport.receive(post(31), post(32, transport.ownUserId))
            controller.refreshSync()
        }
        jump.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2"))
        compose.onNodeWithText("Post 1").assertIsDisplayed()
        jump.performClick()
        compose.onNodeWithText("Post 32").assertIsDisplayed()
        jump.assertDoesNotExist()
        compose.runOnIdle {
            transport.receive(post(33))
            controller.refreshSync()
        }
        compose.onNodeWithText("Post 33").assertIsDisplayed()
        jump.assertDoesNotExist()
    }

    @Test fun localPendingSendReturnsToLatestAndOffersActionsWithoutReactions() {
        val transport = ConversationCallTransport().apply { receive(*(1..30).map { post(it) }.toTypedArray()) }
        val work = ArrayDeque<Runnable>()
        val controller = ChannelConversationController(scope, transport, workerExecutor = { work.addLast(it) })
        show(controller)
        compose.runOnIdle { work.removeFirst().run() }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        val jump = compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom))
        jump.assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.conversation_composer_placeholder)).performTextInput("Pending")
        compose.onNodeWithContentDescription(label(R.string.conversation_send_action)).performClick()
        compose.onNodeWithText("Pending").assertIsDisplayed().performTouchInput { longClick() }
        compose.onNodeWithText(label(R.string.conversation_reply_action)).assertIsDisplayed()
        compose.onNodeWithContentDescription("👍").assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.kit_sheet_close)).performClick()
        jump.assertDoesNotExist()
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
