package io.kodera.android.ui.screens

import androidx.compose.runtime.saveable.listSaver
import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixTimelineMessage

internal data class ConversationJumpState(val isAtBottom: Boolean = true, val unreadBelowCount: Int = 0) {
    val shouldShowJumpButton: Boolean get() = !isAtBottom

    companion object {
        val Saver = listSaver<ConversationJumpState, Any>(
            save = { listOf(it.isAtBottom, it.unreadBelowCount) },
            restore = { ConversationJumpState(it[0] as Boolean, it[1] as Int) },
        )
    }
}

internal fun acknowledgedKeys(messages: List<MatrixTimelineMessage>): List<String> =
    messages.filter { it.deliveryStatus == MatrixDeliveryStatus.SENT }.map { it.key }

internal fun appendedAcknowledgedCount(previousLastKey: String?, acknowledgedKeys: List<String>): Int {
    if (previousLastKey == null || acknowledgedKeys.isEmpty() || acknowledgedKeys.last() == previousLastKey) return 0
    val index = acknowledgedKeys.lastIndexOf(previousLastKey)
    return if (index >= 0) acknowledgedKeys.lastIndex - index else acknowledgedKeys.size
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
