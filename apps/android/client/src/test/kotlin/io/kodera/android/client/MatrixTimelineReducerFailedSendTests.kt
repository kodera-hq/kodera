package io.kodera.android.client

import io.kodera.android.domain.AttachmentMetadataRef
import org.junit.Assert.*
import org.junit.Test

class MatrixTimelineReducerFailedSendTests {
    @Test fun removesOnlyTheChosenFailedTransactionAndItsIndex() {
        val reducer = MatrixTimelineReducer("@member:example.test")
        for (id in listOf("failed", "other", "sending", "sent")) {
            reducer.enqueueOptimisticSend(id, id, nowMs = 1)
        }
        reducer.markOptimisticFailed("failed")
        reducer.markOptimisticFailed("other")
        reducer.acknowledgeOptimisticSend("sent", "event")
        assertFalse(reducer.removeFailedOptimisticSend("sending"))
        assertFalse(reducer.removeFailedOptimisticSend("sent"))
        assertTrue(reducer.removeFailedOptimisticSend("failed"))
        assertFalse(reducer.removeFailedOptimisticSend("failed"))
        assertEquals(listOf("other", "sending", "sent"), reducer.messages().map { it.transactionId })
        reducer.enqueueOptimisticSend("failed", "new body", nowMs = 2)
        assertEquals("new body", reducer.messages().last().body)
    }

    @Test fun reinjectionPreservesWritingOrderReplyAndAttachments() {
        val reducer = MatrixTimelineReducer("@member:example.test")
        val attachment = AttachmentMetadataRef.create("11111111-1111-4111-8111-111111111111", "notes.txt",
            io.kodera.android.domain.AttachmentMimeType.PLAIN_TEXT, 4)
        for ((index, id) in listOf("first", "second").withIndex()) {
            reducer.enqueueOptimisticSend(id, id, "reply", listOf(attachment), index.toLong())
            reducer.markOptimisticFailed(id)
        }
        val before = reducer.messages()
        reducer.clear()
        for (message in before) {
            reducer.enqueueOptimisticSend(checkNotNull(message.transactionId), message.body,
                message.replyToEventId, message.attachments, message.originServerTs)
            reducer.markOptimisticFailed(message.transactionId)
        }
        assertEquals(before, reducer.messages())
    }
}
