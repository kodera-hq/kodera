package io.kodera.android.ui.screens

import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixTimelineMessage
import org.junit.Assert.*
import org.junit.Test

class ConversationScrollStateTest {
    private fun sent(key: String) = MatrixTimelineMessage(
        key = key, eventId = key, transactionId = null, sender = "river", senderDisplayName = "River",
        body = key, originServerTs = 1L, deliveryStatus = MatrixDeliveryStatus.SENT,
    )

    private val failed = sent("F").copy(eventId = null, deliveryStatus = MatrixDeliveryStatus.FAILED)
    private val sending = sent("S").copy(eventId = null, deliveryStatus = MatrixDeliveryStatus.SENDING)
    private val previous = listOf(sent("A"), sent("B"), failed)

    private fun appended(before: List<MatrixTimelineMessage>, after: List<MatrixTimelineMessage>) =
        appendedAcknowledgedCount(acknowledgedKeys(before).lastOrNull(), acknowledgedKeys(after))

    @Test fun incomingMessageBeforeTrailingFailureCountsOnce() {
        assertEquals(1, appended(previous, listOf(sent("A"), sent("B"), sent("C"), failed)))
    }

    @Test fun incomingMessageBeforeTrailingSendingCountsOnceAndFailureDoesNotExplodeUnread() {
        val withSending = listOf(sent("A"), sent("B"), sending)
        assertEquals(1, appended(withSending, listOf(sent("A"), sent("B"), sent("C"), sending)))
        assertEquals(0, appended(withSending, listOf(sent("A"), sent("B"), sending.copy(deliveryStatus = MatrixDeliveryStatus.FAILED))))
    }

    @Test fun removingTrailingFailureDoesNotAddUnread() {
        assertEquals(0, appended(previous, previous.dropLast(1)))
    }

    @Test fun prependingHistoryWithTrailingFailureDoesNotAddUnread() {
        assertEquals(0, appended(previous, listOf(sent("OLD")) + previous))
    }

    @Test fun evictingHistoryWithTrailingFailureCountsOnlyNewMessages() {
        val window = (1..250).map { sent(it.toString()) }
        assertEquals(2, appended(window + failed, window.drop(2) + listOf(sent("251"), sent("252"), failed)))
    }

    @Test fun countsOnlyNewKeysBeyondThePreviousTail() {
        assertEquals(0, appendedAcknowledgedCount(null, listOf("first")))
        assertEquals(0, appendedAcknowledgedCount("last", emptyList()))
        assertEquals(0, appendedAcknowledgedCount("last", listOf("history", "edited", "last")))
        val window = (2..251).map(Int::toString)
        assertEquals(1, appendedAcknowledgedCount("250", window))
        assertEquals(250, appendedAcknowledgedCount("1", window))
        assertEquals(1, appendedAcknowledgedCount("last", listOf("last", "last", "new")))
    }

    @Test fun accumulatesWhileReadingHistoryAndResetsOnReturnOrLocalSend() {
        val history = reduceJumpState(ConversationJumpState(), false, 2, false)
        val unread = reduceJumpState(history, false, 3, false)
        assertTrue(unread.shouldShowJumpButton)
        assertEquals(5, unread.unreadBelowCount)
        assertEquals(unread, reduceJumpState(unread, false, -1, false))
        assertEquals(ConversationJumpState(), reduceJumpState(unread, true, 1, false))
        assertEquals(ConversationJumpState(), reduceJumpState(unread, false, 1, true))
        assertFalse(ConversationJumpState().shouldShowJumpButton)
    }
}
