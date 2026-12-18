package io.kodera.android.session

import io.kodera.android.R
import io.kodera.android.client.*
import io.kodera.android.domain.*
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

internal class FailedSendStoreTests {
    private val scope = ChannelConversationScope("organisation", "channel", "general", "", ChannelKind.TEXT, ChannelRoomState.READY, false)
    private val owner = SessionFence()
    private val store = FailedSendStore(owner)
    private fun controller(transport: ChannelConversationTransport? = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }, channel: ChannelConversationScope = scope,
        worker: Executor = Executor { it.run() }) = ChannelConversationController(channel, transport,
        workerExecutor = worker, failedSendStore = store)
    private fun fail(controller: ChannelConversationController): String {
        if (!controller.isBootstrapped) controller.bootstrap()
        controller.updateComposerText("A message to keep")
        controller.sendComposerMessage()
        return checkNotNull(controller.messages.last().transactionId)
    }

    @Test fun closeReopenOtherChannelAndBackgroundKeepFailedRowsWithoutResending() {
        val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
        val first = controller(transport); first.bootstrap()
        val id = fail(first)
        first.onForegroundChanged(false); first.onForegroundChanged(true)
        assertEquals(id, first.messages.single().transactionId)
        first.clear()
        val other = controller(channel = scope.copy(channelId = "other"))
        assertTrue(other.messages.isEmpty()); other.clear()
        val reopened = controller(transport)
        assertEquals(MatrixDeliveryStatus.FAILED, reopened.messages.single().deliveryStatus)
        assertEquals(id, reopened.messages.single().transactionId)
        reopened.bootstrap()
        assertEquals(listOf(id), transport.sentTransactions)
        transport.sendFailure = null
        reopened.retryFailedMessage(id)
        assertEquals(listOf(id, id), transport.sentTransactions)
        assertEquals(MatrixDeliveryStatus.SENT, reopened.messages.single().deliveryStatus)
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun reopenedFailuresAndTheirSuccessfulRetriesFollowLoadedHistory() {
        val transport = ConversationCallTransport().apply {
            sendFailure = MatrixClientError.TRANSPORT
            batch = MatrixSyncBatch("history", mapOf("!audio:example.org" to listOf(MatrixRawTimelineEvent(
                "m.room.message", "earlier", "@other:example.test", 1, msgtype = "m.text", body = "Earlier message"))),
                plaintextAllowedRooms = setOf("!audio:example.org"))
        }
        val first = controller(transport); first.bootstrap()
        val id = fail(first)
        first.clear()
        val reopened = controller(transport); reopened.bootstrap()
        assertEquals(listOf("Earlier message", "A message to keep"), reopened.messages.map { it.body })
        transport.sendFailure = null
        reopened.retryFailedMessage(id)
        assertEquals(listOf("Earlier message", "A message to keep"), reopened.messages.map { it.body })
        assertEquals(MatrixDeliveryStatus.SENT, reopened.messages.last().deliveryStatus)
    }

    @Test fun deleteWorksOfflineConfidentialUnknownBlockedAndStillLoading() {
        for (boundary in listOf("offline", "confidential", "unknown", "blocked", "loading", "background")) {
            val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
            var conversation = controller(transport); conversation.bootstrap()
            val id = fail(conversation)
            when (boundary) {
                "offline" -> { transport.failure = MatrixClientError.TRANSPORT; conversation.refreshSync() }
                "confidential" -> conversation.updateChannelSecurity(true)
                "unknown" -> conversation.updateChannelSecurity(null)
                "blocked" -> { transport.batch = MatrixSyncBatch("blocked", emptyMap()); conversation.refreshSync() }
                "loading" -> { conversation.clear(); conversation = controller(transport) }
                "background" -> conversation.onForegroundChanged(false)
            }
            assertFalse(boundary, conversation.canRetrySend)
            if (boundary == "loading") assertNull(conversation.headerStatusRes)
            val expected = when (boundary) {
                "offline" -> R.string.conversation_failed_offline_hint
                "confidential", "unknown", "blocked" -> R.string.conversation_failed_blocked_hint
                else -> null
            }
            assertEquals(boundary, expected, conversation.failedSendHintRes)
            if (boundary == "offline") assertEquals(R.string.conversation_status_refresh_failed, conversation.headerStatusRes)
            if (boundary == "confidential") assertEquals(R.string.conversation_status_secure_transport_required, conversation.headerStatusRes)
            conversation.retryFailedMessage(id)
            assertEquals(listOf(id), transport.sentTransactions)
            assertTrue(boundary, conversation.deleteFailedMessage(id))
            assertTrue(conversation.messages.isEmpty())
            assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
            assertFalse(conversation.deleteFailedMessage(id))
            conversation.clear()
        }
    }

    @Test fun storeIsKeyedByOrganisationAndChannelAndFenceInvalidationIsTerminal() {
        val conversation = controller(); val id = fail(conversation)
        val entry = store.entries(scope.organisationId, scope.channelId).single()
        assertTrue(store.entries("another organisation", scope.channelId).isEmpty())
        assertTrue(store.entries(scope.organisationId, "another channel").isEmpty())
        conversation.clear()
        assertEquals(id, store.entries(scope.organisationId, scope.channelId).single().message.transactionId)
        owner.invalidate()
        store.put(scope.organisationId, scope.channelId, entry)
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun deletingOneScopeCannotRemoveAnotherOrganisationOrChannel() {
        val first = controller(); val firstId = fail(first)
        val otherChannel = controller(channel = scope.copy(channelId = "other")); fail(otherChannel)
        val otherOrganisation = controller(channel = scope.copy(organisationId = "other")); fail(otherOrganisation)
        assertTrue(first.deleteFailedMessage(firstId))
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
        assertEquals(1, store.entries(scope.organisationId, "other").size)
        assertEquals(1, store.entries("other", scope.channelId).size)
        owner.invalidate()
        assertTrue(store.entries(scope.organisationId, "other").isEmpty())
        assertTrue(store.entries("other", scope.channelId).isEmpty())
    }

    @Test fun storeHasOnlyInMemoryDependenciesAndNoSerializableState() {
        assertFalse(java.io.Serializable::class.java.isAssignableFrom(FailedSendStore::class.java))
        val dependencies = FailedSendStore::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.type }
        assertTrue(dependencies.all { it == SessionFence::class.java || it == java.util.LinkedHashMap::class.java || it == Boolean::class.javaPrimitiveType })
        assertEquals(listOf(SessionFence::class.java), FailedSendStore::class.java.declaredConstructors.single().parameterTypes.toList())
    }

    @Test fun manyFailedRowsAreNotSilentlyEvictedByTheHistoryCapacity() {
        val conversation = controller()
        repeat(MatrixTimelineReducer.MAX_TIMELINE_MESSAGES + 2) { fail(conversation) }
        assertEquals(MatrixTimelineReducer.MAX_TIMELINE_MESSAGES + 2, conversation.messages.size)
        val firstId = checkNotNull(conversation.messages.first().transactionId)
        conversation.clear()
        val reopened = controller()
        assertEquals(MatrixTimelineReducer.MAX_TIMELINE_MESSAGES + 2, reopened.messages.size)
        assertTrue(reopened.deleteFailedMessage(firstId))
    }

    @Test fun repliesAttachmentsAndPartialUploadsSurviveReopenAndRetry() {
        var uploads = 0
        val sentAttachments = mutableListOf<List<AttachmentMetadataRef>>()
        var failSend = true
        val transport = object : ChannelConversationTransport by ConversationCallTransport() {
            override fun uploadAttachment(
                organisationId: String,
                channelId: String,
                payload: AttachmentUploadPayload,
                uploadFence: io.kodera.android.client.SessionFence?,
            ): AttachmentMetadataRef {
                uploads++
                return AttachmentMetadataRef.create("11111111-1111-4111-8111-111111111111", payload.filename, payload.contentType, payload.sizeBytes)
            }
            override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>): String {
                assertEquals("reply", replyToEventId)
                sentAttachments += attachments
                if (failSend) throw MatrixClientException(MatrixClientError.TRANSPORT)
                return "sent"
            }
        }
        val first = controller(transport); first.bootstrap()
        first.selectReplyTarget(MatrixTimelineMessage("reply", "reply", null, "other", "Other", "Earlier", 0, MatrixDeliveryStatus.SENT))
        first.stageAttachment(AttachmentUploadPayload("notes.txt", AttachmentMimeType.PLAIN_TEXT, byteArrayOf(1, 2)))
        val id = fail(first)
        val failed = first.messages.single()
        first.clear()
        val reopened = controller(transport); reopened.bootstrap()
        assertEquals(failed, reopened.messages.single())
        failSend = false; reopened.retryFailedMessage(id)
        assertEquals(1, uploads)
        assertEquals(sentAttachments[0], sentAttachments[1])
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun interruptedUploadKeepsRemainingBytesAndReusesAlreadyUploadedReferences() {
        val uploads = mutableListOf<String>()
        var failSecond = true
        var sentRefs = emptyList<AttachmentMetadataRef>()
        val transport = object : ChannelConversationTransport by ConversationCallTransport() {
            override fun uploadAttachment(
                organisationId: String,
                channelId: String,
                payload: AttachmentUploadPayload,
                uploadFence: io.kodera.android.client.SessionFence?,
            ): AttachmentMetadataRef {
                uploads += payload.filename
                assertArrayEquals(byteArrayOf(1, 2), payload.dataBytes())
                if (payload.filename == "second.txt" && failSecond) throw MatrixClientException(MatrixClientError.TRANSPORT)
                return AttachmentMetadataRef.create(
                    if (payload.filename == "first.txt") "11111111-1111-4111-8111-111111111111" else "22222222-2222-4222-8222-222222222222",
                    payload.filename, payload.contentType, payload.sizeBytes)
            }
            override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>): String {
                sentRefs = attachments
                return "sent"
            }
        }
        val first = controller(transport); first.bootstrap()
        for (name in listOf("first.txt", "second.txt")) first.stageAttachment(
            AttachmentUploadPayload(name, AttachmentMimeType.PLAIN_TEXT, byteArrayOf(1, 2)))
        val id = fail(first)
        assertEquals(MatrixDeliveryStatus.FAILED, first.messages.single().deliveryStatus)
        first.clear()
        val reopened = controller(transport); reopened.bootstrap()
        assertEquals(listOf("first.txt", "second.txt"), reopened.messages.single().attachments.map { it.filename })
        failSecond = false
        reopened.retryFailedMessage(id)
        assertEquals(listOf("first.txt", "second.txt", "second.txt"), uploads)
        assertEquals(listOf("first.txt", "second.txt"), sentRefs.map { it.filename })
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun confirmedSuccessFromDetachedConversationRemovesStoredTransaction() {
        val main = ArrayDeque<Runnable>()
        val transport = ConversationCallTransport()
        val first = ChannelConversationController(scope, transport, mainExecutor = Executor { main.add(it) }, failedSendStore = store)
        first.bootstrap(); main.removeFirst().run()
        first.updateComposerText("Keep until acknowledged")
        first.sendComposerMessage() // The successful answer is queued, not yet published.
        first.clear()
        main.removeFirst().run()
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
        assertTrue(first.messages.isEmpty()) // Detached view state stays cleared.
        val reopened = controller(transport)
        assertTrue(reopened.messages.isEmpty())
        reopened.bootstrap()
        assertEquals(1, transport.sentTransactions.size)
    }

    @Test fun lateFailureFromDetachedConversationCannotEraseReopenedRetryState() {
        val main = ArrayDeque<Runnable>()
        val retryWork = ArrayDeque<Runnable>()
        val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
        val first = ChannelConversationController(scope, transport, mainExecutor = Executor { main.add(it) }, failedSendStore = store)
        first.bootstrap(); main.removeFirst().run()
        first.updateComposerText("Keep until acknowledged")
        first.sendComposerMessage() // Queue a failure from the old attempt.
        val id = checkNotNull(first.messages.single().transactionId)
        first.clear()
        val reopened = controller(transport, worker = Executor { retryWork.add(it) })
        reopened.bootstrap(); retryWork.removeFirst().run()
        transport.sendFailure = null
        reopened.retryFailedMessage(id)
        val retryEntry = store.entries(scope.organisationId, scope.channelId).single()
        main.removeFirst().run()
        assertSame(retryEntry, store.entries(scope.organisationId, scope.channelId).single())
        assertEquals(MatrixDeliveryStatus.SENDING, reopened.messages.single().deliveryStatus)
        retryWork.removeFirst().run()
        assertEquals(MatrixDeliveryStatus.SENT, reopened.messages.single().deliveryStatus)
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun retryAndAcknowledgementStayAfterHistorySyncedWhileFailed() {
        val work = ArrayDeque<Runnable>()
        val transport = ConversationCallTransport().apply { sendFailure = MatrixClientError.TRANSPORT }
        val conversation = controller(transport, worker = Executor { work.add(it) })
        conversation.bootstrap(); work.removeFirst().run()
        val id = fail(conversation); work.removeFirst().run()
        val key = conversation.messages.single().key
        assertEquals("txn:$id", key)
        transport.batch = MatrixSyncBatch("new-history", mapOf("!audio:example.org" to listOf(
            MatrixRawTimelineEvent("m.room.message", "peer", "@other:example.test", 2,
                msgtype = "m.text", body = "While you were away"))),
            plaintextAllowedRooms = setOf("!audio:example.org"))
        conversation.refreshSync(); work.removeFirst().run()
        val expected = listOf("While you were away", "A message to keep")
        assertEquals(expected, conversation.messages.map { it.body })
        transport.sendFailure = null
        conversation.retryFailedMessage(id)
        assertEquals(expected, conversation.messages.map { it.body })
        assertEquals(key, conversation.messages.last().key)
        assertEquals(MatrixDeliveryStatus.SENDING, conversation.messages.last().deliveryStatus)
        work.removeFirst().run()
        assertEquals(expected, conversation.messages.map { it.body })
        assertEquals(key, conversation.messages.last().key)
        assertEquals(MatrixDeliveryStatus.SENT, conversation.messages.last().deliveryStatus)
        assertEquals(listOf(id, id), transport.sentTransactions)
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
    }

    @Test fun deleteStillRemovesFailedRowAfterServiceRetiresStoreBeforeUiPublication() {
        val conversation = controller()
        val id = fail(conversation)
        store.end()
        assertTrue(conversation.deleteFailedMessage(id))
        assertTrue(conversation.messages.isEmpty())
        assertFalse(conversation.deleteFailedMessage(id))
    }

    @Test fun pendingWorkerCannotRestoreBodiesAfterOwnerEnds() {
        val work = ArrayDeque<Runnable>()
        val conversation = controller(ConversationCallTransport(), worker = Executor { work.add(it) })
        conversation.bootstrap(); work.removeFirst().run()
        fail(conversation)
        owner.invalidate(); conversation.clear()
        while (work.isNotEmpty()) work.removeFirst().run()
        assertTrue(store.entries(scope.organisationId, scope.channelId).isEmpty())
        assertTrue(conversation.messages.isEmpty())
    }
}
