package io.kodera.android.ui.screens

internal data class ConversationJumpState(val isAtBottom: Boolean = true, val unreadBelowCount: Int = 0) {
    val shouldShowJumpButton: Boolean get() = !isAtBottom
}

internal fun isLazyListAtBottom(lastVisibleIndex: Int?, totalItemsCount: Int): Boolean =
    totalItemsCount == 0 || lastVisibleIndex == null || lastVisibleIndex >= totalItemsCount - 1

internal fun appendedTailCount(previousLastKey: String?, messageKeys: List<String>): Int {
    if (previousLastKey == null || messageKeys.isEmpty() || messageKeys.last() == previousLastKey) return 0
    val index = messageKeys.lastIndexOf(previousLastKey)
    return if (index >= 0) messageKeys.lastIndex - index else messageKeys.size
}

internal fun reduceJumpState(
    current: ConversationJumpState,
    isNowAtBottom: Boolean,
    newAppendedCount: Int,
    isOwnMessage: Boolean,
): ConversationJumpState = if (isOwnMessage || isNowAtBottom) {
    ConversationJumpState()
} else {
    ConversationJumpState(isAtBottom = false, unreadBelowCount = current.unreadBelowCount + newAppendedCount.coerceAtLeast(0))
}
