package io.kodera.android.session

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextLayoutResult
import io.kodera.android.R
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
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
        compose.onNodeWithContentDescription(label(R.string.conversation_sync_refresh)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.conversation_attach_action)).assertIsNotEnabled()
        compose.runOnIdle { controller.onForegroundChanged(true) }
        compose.onNode(hasText(label(R.string.conversation_load_error)) and heading).assertIsDisplayed()
        compose.runOnIdle { transport.failure = null }
        compose.onNodeWithText(label(R.string.conversation_retry_send)).performClick()
        compose.onNode(hasText(label(R.string.conversation_empty_timeline)) and heading).assertIsDisplayed()
        assertEquals(2, transport.bootstrapRequests)
    }

    @Test fun emptyTimelineShowsOnlyTheConnectionStatusUntilRefreshRecovers() {
        val transport = ConversationCallTransport()
        val controller = ChannelConversationController(scope, transport)
        controller.bootstrap()
        show(controller)
        compose.onNodeWithText(label(R.string.conversation_empty_timeline)).assertIsDisplayed()

        compose.runOnIdle {
            transport.failure = MatrixClientError.TRANSPORT
            controller.refreshSync()
        }
        compose.onNode(hasText(label(R.string.conversation_status_refresh_failed)) and polite).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.conversation_empty_timeline)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.conversation_status_connecting)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.conversation_load_error)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.conversation_attach_action)).assertIsNotEnabled()

        compose.runOnIdle { transport.failure = null }
        compose.onNodeWithContentDescription(label(R.string.conversation_sync_refresh)).performClick()
        compose.onNodeWithText(label(R.string.conversation_status_refresh_failed)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.conversation_empty_timeline)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.conversation_attach_action)).assertIsEnabled()
        compose.runOnIdle { controller.clear() }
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
        compose.onNode(hasText("river,", substring = true) and hasText("Second post")).assertIsDisplayed()
        val leader = compose.onNodeWithText("First post").assertIsDisplayed().fetchSemanticsNode()
        val continuation = compose.onNodeWithText("Second post").assertIsDisplayed().fetchSemanticsNode()
        assertEquals(leader.boundsInRoot.left, continuation.boundsInRoot.left, 0f)
        compose.onNodeWithText(label(R.string.conversation_reply_action)).assertDoesNotExist()
        val actions = compose.onAllNodesWithContentDescription("river, ${label(R.string.conversation_message_actions)}")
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
        val more = compose.onNodeWithContentDescription("river, ${label(R.string.conversation_message_actions)}")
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
        compose.runOnIdle {
            repeat(AttachmentMetadataRef.MAX_REFS_PER_MESSAGE) {
                controller.stageAttachment(AttachmentUploadPayload("note$it.txt", AttachmentMimeType.PLAIN_TEXT, byteArrayOf(1)))
            }
        }
        attach.assertIsNotEnabled()
        compose.runOnIdle {
            repeat(AttachmentMetadataRef.MAX_REFS_PER_MESSAGE) { controller.removeStagedAttachment(0) }
        }
        attach.assertIsEnabled()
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

    @Test fun restoringHistoryPreservesViewportUnreadCountAndOpenActions() {
        val transport = ConversationCallTransport().apply { receive(*(1..30).map { post(it) }.toTypedArray()) }
        val controller = ChannelConversationController(scope, transport)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme { ChannelConversationScreen(controller, {}) } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        val anchor = compose.onNodeWithText("Post 5")
        val top = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle {
            transport.receive(post(31))
            controller.refreshSync()
        }
        anchor.performTouchInput { longClick() }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(label(R.string.conversation_reply_action)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.kit_sheet_close)).performClick()
        assertEquals(top, anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 0f)
        val jump = compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom))
        jump.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1"))
        compose.runOnIdle {
            transport.receive(post(32))
            controller.refreshSync()
        }
        jump.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2"))
    }

    @Test fun synchronousSuccessAndFailureBothScrollToLatest() {
        val transport = ConversationCallTransport().apply { receive(*(1..30).map { post(it) }.toTypedArray()) }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        for ((text, failure) in listOf("Sent immediately" to null, "Failed immediately" to MatrixClientError.TRANSPORT)) {
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            compose.runOnIdle { transport.sendFailure = failure }
            compose.onNodeWithContentDescription(label(R.string.conversation_composer_placeholder)).performTextInput(text)
            compose.onNodeWithContentDescription(label(R.string.conversation_send_action)).performClick()
            compose.onNodeWithText(text).assertIsDisplayed()
            compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom)).assertDoesNotExist()
        }
    }

    @Test @Config(fontScale = 2f)
    fun tallFinalMessageAndLongTopicLeaveTheBottomReachable() {
        val longTopic = "Long topic ".repeat(100).take(1024)
        val transport = ConversationCallTransport().apply { receive(post(1).copy(body = "Long message ".repeat(300))) }
        show(ChannelConversationController(scope.copy(channelTopic = longTopic), transport))
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithContentDescription(longTopic).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(3, layouts.single().lineCount)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        val jump = compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom))
        jump.assertIsDisplayed().performClick()
        jump.assertDoesNotExist()
    }

    @Test fun timeZoneChangesRegroupVisiblePostsWithoutNewMessages() {
        val originalZone = TimeZone.getDefault()
        val utc = TimeZone.getTimeZone("UTC")
        try {
            TimeZone.setDefault(utc)
            val midnight = Instant.parse("2026-03-09T00:00:00Z").toEpochMilli()
            val transport = ConversationCallTransport().apply {
                receive(post(1).copy(originServerTs = midnight - 1), post(2).copy(originServerTs = midnight))
            }
            val controller = ChannelConversationController(scope, transport)
            show(controller)
            val authors = compose.onAllNodesWithText("river")
            authors.assertCountEquals(2)
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                RuntimeEnvironment.getApplication().sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            authors.assertCountEquals(1)
            compose.runOnIdle { controller.onForegroundChanged(false) }
            compose.runOnIdle {
                TimeZone.setDefault(utc)
                controller.onForegroundChanged(true)
            }
            authors.assertCountEquals(2)
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test fun unavailableChannelDisablesReactionPillsAndHidesQuickReactions() {
        val transport = ConversationCallTransport().apply { receive(post(1)) }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        val actions = compose.onNodeWithContentDescription("river, ${label(R.string.conversation_message_actions)}")
        actions.performClick()
        compose.onNodeWithContentDescription("👍").performClick()
        compose.runOnIdle {
            transport.failure = MatrixClientError.TRANSPORT
            controller.refreshSync()
        }
        compose.onNodeWithContentDescription("👍 1").assertIsNotEnabled()
        actions.performClick()
        compose.onNodeWithContentDescription("👍").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.conversation_share_action)).assertIsDisplayed()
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
        val pending = compose.onNodeWithText("Pending").assertIsDisplayed()
        pending.performTouchInput { swipeRight() }
        compose.runOnIdle { assertNull(controller.activeReplyTarget) }
        pending.performTouchInput { longClick() }
        compose.onNodeWithText(label(R.string.conversation_reply_action)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.conversation_copy_action)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.conversation_share_action)).assertIsDisplayed()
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

    @Test fun failedSendRetryWhileScrolledUpReturnsToLatestOnBothFailureAndSuccess() {
        val transport = ConversationCallTransport().apply {
            receive(*(1..30).map { post(it) }.toTypedArray())
            sendFailure = MatrixClientError.TRANSPORT
        }
        val controller = ChannelConversationController(scope, transport)
        show(controller)
        compose.runOnIdle {
            controller.updateComposerText("Retry target")
            controller.sendComposerMessage()
        }
        val txnId = controller.messages.last().transactionId!!
        val jump = compose.onNodeWithContentDescription(label(R.string.conversation_jump_to_bottom))

        // Scroll up, receive an incoming message, then retry while transport still fails synchronously.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.runOnIdle {
            transport.receive(post(31))
            controller.refreshSync()
        }
        jump.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1"))
        compose.runOnIdle { controller.retryFailedMessage(txnId) }
        compose.onNodeWithText("Retry target").assertIsDisplayed()
        jump.assertDoesNotExist()

        // Scroll up again, receive another incoming message, then retry with transport succeeding synchronously.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.runOnIdle {
            transport.sendFailure = null
            transport.receive(post(32))
            controller.refreshSync()
        }
        jump.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1"))
        compose.runOnIdle { controller.retryFailedMessage(txnId) }
        compose.onNodeWithText("Retry target").assertIsDisplayed()
        jump.assertDoesNotExist()
    }

    @Test @Config(fontScale = 2f)
    fun longTopicTapToExpandPersistsAcrossRotation() {
        val longTopic = "Long topic ".repeat(100).take(1024)
        val transport = ConversationCallTransport().apply { receive(post(1)) }
        val controller = ChannelConversationController(scope.copy(channelTopic = longTopic), transport)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme { ChannelConversationScreen(controller, {}) } }
        val topicNode = compose.onNodeWithContentDescription(longTopic)
        val collapsedLayouts = mutableListOf<TextLayoutResult>()
        topicNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(collapsedLayouts) }
        assertEquals(3, collapsedLayouts.single().lineCount)
        topicNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(R.string.kit_section_collapsed)))

        topicNode.performClick()
        topicNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(R.string.kit_section_expanded)))
        val expandedLayouts = mutableListOf<TextLayoutResult>()
        topicNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(expandedLayouts) }
        assertTrue(expandedLayouts.single().lineCount > 3)

        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithContentDescription(longTopic)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(R.string.kit_section_expanded)))
    }
}
