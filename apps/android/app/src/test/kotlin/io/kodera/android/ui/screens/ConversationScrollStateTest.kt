package io.kodera.android.ui.screens

import org.junit.Assert.*
import org.junit.Test

class ConversationScrollStateTest {
    @Test fun bottomIncludesEmptyUnmeasuredAndLastVisibleItem() {
        assertTrue(isLazyListAtBottom(null, 0))
        assertTrue(isLazyListAtBottom(0, 0))
        assertTrue(isLazyListAtBottom(null, 2))
        assertFalse(isLazyListAtBottom(0, 2))
        assertTrue(isLazyListAtBottom(1, 2))
        assertTrue(isLazyListAtBottom(2, 2))
    }

    @Test fun countsOnlyNewKeysBeyondThePreviousTail() {
        assertEquals(0, appendedTailCount(null, listOf("first")))
        assertEquals(0, appendedTailCount("last", emptyList()))
        assertEquals(0, appendedTailCount("last", listOf("history", "edited", "last")))
        val window = (2..251).map(Int::toString)
        assertEquals(1, appendedTailCount("250", window))
        assertEquals(250, appendedTailCount("1", window))
        assertEquals(1, appendedTailCount("last", listOf("last", "last", "new")))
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
