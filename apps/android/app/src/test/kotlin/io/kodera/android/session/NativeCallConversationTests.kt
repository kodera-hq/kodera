package io.kodera.android.session

import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import io.kodera.android.client.AuthenticatedNativeCall
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.BootstrappedMatrixRoom
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.LiveKitWebRTCSession
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixRoomSyncDelta
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.client.NativeCallCoordinator
import io.kodera.android.client.NativeCallResolver
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.NativeCallWake
import io.kodera.android.domain.NativeRingPhase
import io.kodera.android.R
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

private const val ORG = "11111111-1111-4111-8111-111111111111"
private const val CHANNEL = "22222222-2222-4222-8222-222222222222"
private const val CALL = "33333333-3333-4333-8333-333333333333"
private const val ROOM = "!audio:example.org"
private const val OTHER_CHANNEL = "44444444-4444-4444-8444-444444444444"
private const val OTHER_ROOM = "!other:example.org"

class NativeCallConversationTests {
    @Test fun callRoomIsPolledWhileAnotherChannelInTheSameOrganisationIsSelected() {
        for (connected in listOf(false, true)) {
            for (boundary in listOf("answer", "leave", "confidential", "notFound", "forbidden")) {
                val transport = ConversationCallTransport(); val media = ConversationCallMedia()
                val coordinator = NativeCallCoordinator(ORG, "local", NativeCallResolver {
                    AuthenticatedNativeCall(it, ROOM, "Member")
                }, media, transport, { 100 })
                val selected = ChannelConversationController(scope().copy(channelId = OTHER_CHANNEL), transport,
                    onAuthenticatedSync = { roomId, batch -> coordinator.consumeAuthenticatedSync(batch, roomId) },
                )
                selected.bootstrap()
                coordinator.receive(NativeCallWake(CALL, ORG, CHANNEL, 1, NativeRingPhase.RINGING, 130))
                if (connected) { coordinator.answer(CALL); coordinator.audioSession(true) }
                transport.batch = MatrixSyncBatch("call-next", emptyMap(), plaintextAllowedRooms = setOf(ROOM))
                coordinator.pollCompanionTimeline()
                assertNotNull(coordinator.currentCall())
                transport.batch = when (boundary) {
                    "answer" -> MatrixSyncBatch("answer", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                        type = "m.call.answer", eventId = "\$answer", sender = transport.ownUserId,
                        originServerTs = 100, callId = CALL, callPartyId = "other",
                    ))), plaintextAllowedRooms = setOf(ROOM))
                    "leave" -> MatrixSyncBatch("left", emptyMap(), authorityLostRooms = setOf(ROOM))
                    "confidential" -> MatrixSyncBatch("blocked", emptyMap())
                    else -> transport.batch
                }
                if (boundary == "notFound" || boundary == "forbidden") {
                    transport.failure = if (boundary == "notFound") MatrixClientError.NOT_FOUND else MatrixClientError.FORBIDDEN
                }
                selected.refreshSync()
                assertNotNull("The selected room cannot observe the call room boundary", coordinator.currentCall())
                coordinator.pollCompanionTimeline()
                assertNull(boundary, coordinator.currentCall()); assertFalse(media.microphoneEnabled)
                assertEquals(boundary, 1, media.disconnects)
                assertEquals(if (boundary == "answer") NativeRingPhase.ANSWERED_ELSEWHERE else null, coordinator.phase(CALL))
                assertEquals(listOf(ROOM to "s", OTHER_ROOM to "other", ROOM to "call-next"), transport.syncRequests)
                coordinator.pollCompanionTimeline()
                assertEquals(3, transport.syncRequests.size)
                selected.clear()
            }
        }
    }

    @Test fun liveConversationRevokesRingingAndConnectedCallsAtAuthorityAndSecurityBoundaries() {
        for (connected in listOf(false, true)) {
            for (boundary in listOf("answer", "leave", "plaintext", "notFound", "forbidden", "backfill", "confidential", "unknown")) {
                val transport = ConversationCallTransport(); val media = ConversationCallMedia()
                val coordinator = NativeCallCoordinator(ORG, "local", NativeCallResolver {
                    AuthenticatedNativeCall(it, ROOM, "Member")
                }, media, transport, { 100 })
                val controller = ChannelConversationController(
                    scope = scope(), transport = transport,
                    onAuthenticatedSync = { roomId, batch -> coordinator.consumeAuthenticatedSync(batch, roomId) },
                    onTransportFailure = coordinator::consumeTransportFailure,
                    onSecurityBoundaryChanged = coordinator::revoke,
                )
                coordinator.receive(NativeCallWake(CALL, ORG, CHANNEL, 1, NativeRingPhase.RINGING, 130))
                controller.bootstrap()
                if (connected) { coordinator.answer(CALL); coordinator.audioSession(true) }
                assertNotNull(coordinator.currentCall())
                when (boundary) {
                    "confidential", "unknown" -> controller.updateChannelSecurity(if (boundary == "confidential") true else null)
                    "notFound", "forbidden" -> {
                        transport.failure = if (boundary == "notFound") MatrixClientError.NOT_FOUND else MatrixClientError.FORBIDDEN
                        controller.refreshSync()
                    }
                    "backfill" -> {
                        transport.batch = MatrixSyncBatch.fromDeltas("limited", mapOf(ROOM to MatrixRoomSyncDelta(emptyList(), limited = true, prevBatch = "previous"))).copy(plaintextAllowedRooms = setOf(ROOM))
                        transport.backfillFailure = MatrixClientError.FORBIDDEN
                        controller.refreshSync()
                    }
                    else -> {
                        transport.batch = when (boundary) {
                            "answer" -> MatrixSyncBatch("answer", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                                type = "m.call.answer", eventId = "\$answer", sender = transport.ownUserId,
                                originServerTs = 100, callId = CALL, callPartyId = "other",
                            ))), plaintextAllowedRooms = setOf(ROOM))
                            "leave" -> MatrixSyncBatch("left", emptyMap(), authorityLostRooms = setOf(ROOM))
                            else -> MatrixSyncBatch("blocked", emptyMap())
                        }
                        controller.refreshSync()
                    }
                }
                assertNull(boundary, coordinator.currentCall()); assertEquals(boundary, 1, media.disconnects)
                assertFalse(boundary, media.microphoneEnabled)
                assertEquals(boundary, if (boundary == "answer") NativeRingPhase.ANSWERED_ELSEWHERE else null, coordinator.phase(CALL))
                controller.clear()
            }
        }
    }

    @Test fun bootstrapFailuresReachOwnerAndClearedConsumersCannotRevokeLaterCalls() {
        val transport = ConversationCallTransport()
        val failures = mutableListOf<MatrixClientError>(); var syncs = 0; var securityChanges = 0
        val controller = ChannelConversationController(scope(), transport,
            onAuthenticatedSync = { _, _ -> syncs++ },
            onTransportFailure = { failures += it.reason },
            onSecurityBoundaryChanged = { securityChanges++ },
        )
        transport.failure = MatrixClientError.NOT_FOUND
        controller.bootstrap(); assertEquals(listOf(MatrixClientError.NOT_FOUND), failures)
        transport.failure = null; controller.bootstrap(); assertEquals(1, syncs)
        controller.clear(); controller.refreshSync(); controller.updateChannelSecurity(true)
        assertEquals(1, syncs); assertEquals(0, securityChanges)
    }

    @Test fun failedInitialLoadShowsErrorAndRetryCanConfirmAnEmptyConversation() {
        val transport = ConversationCallTransport().apply { failure = MatrixClientError.IDENTITY_UNAVAILABLE }
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        assertEquals(ConversationTimelineState.LOADING, controller.timelineState)
        assertNull(controller.headerStatusRes)
        controller.bootstrap()
        assertTrue(controller.isSyncing)
        assertEquals(ConversationTimelineState.LOADING, controller.timelineState)
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        assertEquals(R.string.conversation_load_error, controller.syncStatusRes)
        assertFalse(controller.isSyncing)
        assertFalse(controller.composerEnabled)
        assertNull(controller.headerStatusRes)
        controller.updateComposerText("Draft")
        assertFalse(controller.canSend)
        controller.sendComposerMessage()
        assertTrue(controller.messages.isEmpty())
        transport.failure = null
        controller.refreshSync()
        assertEquals(ConversationTimelineState.LOADING, controller.timelineState)
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        assertTrue(controller.composerEnabled)
        assertTrue(controller.canSend)
        assertNull(controller.syncStatusRes)
        assertNull(controller.headerStatusRes)
        controller.clear()
    }

    @Test fun refreshFailureAfterAnEmptyLoadSuppressesTheEmptyStateUntilRecovery() {
        val transport = ConversationCallTransport()
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        controller.bootstrap()
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        transport.failure = MatrixClientError.TRANSPORT
        controller.refreshSync()
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.UNAVAILABLE, controller.timelineState)
        assertTrue(controller.hasRefreshFailure)
        assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
        assertEquals(R.string.conversation_status_refresh_failed, controller.headerStatusRes)
        assertTrue(controller.composerEnabled)
        controller.updateComposerText("Draft")
        assertFalse(controller.canSend)
        controller.refreshSync()
        assertEquals(ConversationTimelineState.UNAVAILABLE, controller.timelineState)
        assertTrue(controller.hasRefreshFailure)
        assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
        transport.failure = null
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        assertFalse(controller.hasRefreshFailure)
        assertTrue(controller.canSend)
        assertNull(controller.syncStatusRes)
        assertNull(controller.headerStatusRes)
        assertEquals(4_000L, controller.nextRefreshDelayMillis)
        controller.clear()
    }

    @Test fun repeatedOfflinePollsKeepMessagesAndOneStableStatusUntilRecovery() {
        val transport = ConversationCallTransport().apply {
            batch = MatrixSyncBatch("s", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                "m.room.message", "\$message", ownUserId, 100, msgtype = "m.text", body = "Hello",
            ))), plaintextAllowedRooms = setOf(ROOM))
        }
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        controller.bootstrap()
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.MESSAGES, controller.timelineState)
        assertFalse(controller.hasRefreshFailure)
        assertEquals(4_000L, controller.nextRefreshDelayMillis)
        transport.failure = MatrixClientError.TRANSPORT
        for ((index, delay) in listOf(8_000L, 16_000L, 32_000L, 60_000L, 60_000L).withIndex()) {
            controller.refreshSync()
            assertTrue(controller.isSyncing)
            assertEquals(ConversationTimelineState.MESSAGES, controller.timelineState)
            assertEquals("Hello", controller.messages.single().body)
            if (index > 0) {
                // No reset while a later request is in flight: the live region and Retry stay put.
                assertTrue(controller.hasRefreshFailure)
                assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
            }
            queue.removeAt(0).run()
            assertFalse(controller.isSyncing)
            assertTrue(controller.hasRefreshFailure)
            assertEquals(ConversationTimelineState.MESSAGES, controller.timelineState)
            assertEquals("Hello", controller.messages.single().body)
            assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
            assertEquals(R.string.conversation_status_refresh_failed, controller.headerStatusRes)
            assertTrue(controller.composerEnabled)
            assertEquals(delay, controller.nextRefreshDelayMillis)
        }
        transport.failure = null
        controller.refreshSync()
        assertTrue(controller.hasRefreshFailure)
        assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.MESSAGES, controller.timelineState)
        assertFalse(controller.hasRefreshFailure)
        assertNull(controller.syncStatusRes)
        assertNull(controller.headerStatusRes)
        assertEquals(4_000L, controller.nextRefreshDelayMillis)
        assertEquals(null, transport.syncRequests.last().second) // Recovery still revalidates room security.
        controller.clear()
    }

    @Test fun anUnavailableConversationHasAnErrorWithoutClaimingAnEmptyHistory() {
        val controller = ChannelConversationController(scope())
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        assertEquals(R.string.conversation_load_error, controller.syncStatusRes)
        assertFalse(controller.composerEnabled)
        assertNull(controller.headerStatusRes)
        controller.updateComposerText("Draft")
        assertFalse(controller.canSend)
        controller.sendComposerMessage()
        assertTrue(controller.messages.isEmpty())
        controller.bootstrap()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        controller.refreshSync()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        controller.clear()
    }

    @Test fun successfulSendCannotClearAConnectionNoticeFromAnOverlappingRefresh() {
        val transport = ConversationCallTransport()
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        controller.bootstrap()
        queue.removeAt(0).run()
        controller.updateComposerText("Hello")
        controller.sendComposerMessage()
        transport.failure = MatrixClientError.TRANSPORT
        controller.refreshSync()
        queue.removeAt(1).run() // The refresh fails before the already-admitted send completes.
        assertEquals(R.string.conversation_status_refresh_failed, controller.headerStatusRes)
        queue.removeAt(0).run()
        assertEquals(MatrixDeliveryStatus.SENT, controller.messages.single().deliveryStatus)
        assertTrue(controller.hasRefreshFailure)
        assertEquals(8_000L, controller.nextRefreshDelayMillis)
        assertEquals(R.string.conversation_status_refresh_failed, controller.syncStatusRes)
        assertEquals(R.string.conversation_status_refresh_failed, controller.headerStatusRes)
        transport.failure = null
        controller.refreshSync()
        queue.removeAt(0).run()
        assertFalse(controller.hasRefreshFailure)
        assertNull(controller.headerStatusRes)
        controller.clear()
    }

    @Test fun failedReactionLeavesHealthyAndInterruptedChannelStatusUnchanged() {
        for (connectionLost in listOf(false, true)) {
            val transport = ConversationCallTransport().apply {
                batch = MatrixSyncBatch("s", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                    "m.room.message", "\$message", ownUserId, 100, msgtype = "m.text", body = "Hello",
                ))), plaintextAllowedRooms = setOf(ROOM))
                reactionFailure = MatrixClientError.TRANSPORT
            }
            val queue = mutableListOf<Runnable>()
            val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
            controller.bootstrap()
            queue.removeAt(0).run()
            controller.toggleReaction(controller.messages.single(), "🎉")
            if (connectionLost) {
                transport.failure = MatrixClientError.TRANSPORT
                controller.refreshSync()
                queue.removeAt(1).run()
            }
            val statusBeforeReaction = controller.headerStatusRes
            queue.removeAt(0).run()
            assertTrue(controller.messages.single().reactions.isEmpty())
            assertEquals(statusBeforeReaction, controller.headerStatusRes)
            assertEquals(connectionLost, controller.hasRefreshFailure)
            assertEquals(if (connectionLost) R.string.conversation_status_refresh_failed else null, controller.syncStatusRes)
            controller.clear()
        }
    }

    @Test fun aMissingSignInReturnShowsAnHonestFailureAndCanBeRetried() {
        val transport = ConversationCallTransport().apply { failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE }
        val controller = ChannelConversationController(scope(), transport)
        controller.bootstrap()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        assertFalse(controller.isSyncing)
        assertEquals(R.string.conversation_signin_return_failed, controller.timelineErrorRes)
        assertEquals(R.string.conversation_signin_return_failed, controller.syncStatusRes)
        controller.refreshAutomatically()
        assertEquals(1, transport.bootstrapRequests)
        transport.failure = null
        controller.refreshSync()
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        assertEquals(2, transport.bootstrapRequests)
        controller.clear()
    }

    @Test fun anExpiredConversationWaitsForRetryAfterAMissingSignInReturn() {
        val transport = ConversationCallTransport()
        val controller = ChannelConversationController(scope(), transport)
        controller.bootstrap()
        transport.failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
        controller.refreshSync()
        assertEquals(R.string.conversation_signin_return_failed, controller.headerStatusRes)
        val attempts = transport.syncRequests.size
        controller.refreshAutomatically()
        controller.onForegroundChanged(false)
        controller.onForegroundChanged(true)
        assertEquals(attempts, transport.syncRequests.size)
        transport.failure = null
        controller.refreshSync()
        assertNull(controller.headerStatusRes)
        controller.clear()
    }

    @Test fun aMissingReauthenticationReturnSurvivesTheBrowserPauseInEitherResumeOrder() {
        for (resumeBeforeResult in listOf(false, true)) {
            val transport = ConversationCallTransport()
            val failures = mutableListOf<MatrixClientError>()
            val controller = ChannelConversationController(scope(), transport,
                onTransportFailure = { failures += it.reason })
            controller.bootstrap()
            transport.beforeSync = {
                controller.onForegroundChanged(false)
                if (resumeBeforeResult) controller.onForegroundChanged(true)
                controller.refreshAutomatically()
                assertEquals(1, transport.syncRequests.size)
            }
            transport.failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
            controller.refreshSync()
            assertEquals(R.string.conversation_signin_return_failed, controller.headerStatusRes)
            assertFalse(controller.isSyncing)
            assertFalse(controller.canRetrySend)
            assertFalse(controller.plaintextAllowed)
            assertEquals(listOf(MatrixClientError.SSO_CALLBACK_UNAVAILABLE), failures)
            transport.beforeSync = null
            controller.onForegroundChanged(true)
            repeat(3) {
                controller.refreshAutomatically()
                controller.onForegroundChanged(false)
                controller.onForegroundChanged(true)
            }
            assertEquals(1, transport.syncRequests.size)
            transport.failure = null
            controller.refreshSync() // The explicit Retry action alone may start a new attempt.
            assertEquals(2, transport.syncRequests.size)
            assertNull(controller.headerStatusRes)
            assertTrue(controller.composerEnabled)
            controller.clear()
        }
    }

    @Test fun aMissingFirstSignInReturnWaitsForRetryInBothResumeOrders() {
        for (resumeBeforeResult in listOf(false, true)) {
            val transport = ConversationCallTransport().apply { failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE }
            val failures = mutableListOf<MatrixClientError>()
            val controller = ChannelConversationController(scope(), transport,
                onTransportFailure = { failures += it.reason })
            transport.beforeBootstrap = {
                controller.onForegroundChanged(false)
                if (resumeBeforeResult) controller.onForegroundChanged(true)
                controller.bootstrap()
                controller.refreshAutomatically()
                assertEquals(1, transport.bootstrapRequests)
            }
            controller.bootstrap()
            assertEquals(R.string.conversation_signin_return_failed, controller.timelineErrorRes)
            assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
            assertEquals(listOf(MatrixClientError.SSO_CALLBACK_UNAVAILABLE), failures)
            transport.beforeBootstrap = null
            controller.onForegroundChanged(true)
            repeat(3) {
                controller.refreshAutomatically()
                controller.onForegroundChanged(false)
                controller.onForegroundChanged(true)
            }
            assertEquals(1, transport.bootstrapRequests)
            assertTrue(transport.syncRequests.isEmpty())
            transport.failure = null
            controller.refreshSync()
            assertEquals(2, transport.bootstrapRequests)
            assertTrue(controller.isBootstrapped)
            controller.clear()
        }
    }

    @Test fun signInFailuresSelectTheHeaderRetryActionUntilExplicitRecovery() {
        for (operation in listOf("load", "send", "reaction")) {
            val transport = ConversationCallTransport().apply {
                batch = MatrixSyncBatch("s", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                    "m.room.message", "\$message", ownUserId, 100, msgtype = "m.text", body = "Hello",
                ))), plaintextAllowedRooms = setOf(ROOM))
                if (operation == "load") failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
            }
            val controller = ChannelConversationController(scope(), transport)
            assertFalse(controller.hasRefreshFailure)
            controller.bootstrap()
            when (operation) {
                "send" -> {
                    transport.sendFailure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
                    controller.updateComposerText("Hello")
                    controller.sendComposerMessage()
                }
                "reaction" -> {
                    transport.reactionFailure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
                    controller.toggleReaction(controller.messages.single(), "🎉")
                }
            }
            assertEquals(R.string.conversation_signin_return_failed, controller.syncStatusRes)
            assertTrue(operation, controller.hasRefreshFailure)
            controller.refreshAutomatically()
            assertTrue(operation, controller.hasRefreshFailure)
            transport.failure = null
            controller.refreshSync()
            assertFalse(operation, controller.hasRefreshFailure)
            assertNull(controller.headerStatusRes)
            controller.clear()
        }
    }

    @Test fun outboundSignInFailuresPauseAutomaticRefreshUntilRetry() {
        for (reaction in listOf(false, true)) {
            val transport = ConversationCallTransport().apply {
                batch = MatrixSyncBatch("s", mapOf(ROOM to listOf(MatrixRawTimelineEvent(
                    "m.room.message", "\$message", ownUserId, 100, msgtype = "m.text", body = "Hello",
                ))), plaintextAllowedRooms = setOf(ROOM))
            }
            val failures = mutableListOf<MatrixClientError>()
            val controller = ChannelConversationController(scope(), transport,
                onTransportFailure = { failures += it.reason })
            controller.bootstrap()
            if (reaction) {
                transport.reactionFailure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
                controller.toggleReaction(controller.messages.single(), "🎉")
            } else {
                transport.sendFailure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
                controller.updateComposerText("Hello")
                controller.sendComposerMessage()
            }
            assertEquals(R.string.conversation_signin_return_failed, controller.headerStatusRes)
            assertEquals(listOf(MatrixClientError.SSO_CALLBACK_UNAVAILABLE), failures)
            repeat(3) {
                controller.refreshAutomatically()
                controller.onForegroundChanged(false)
                controller.onForegroundChanged(true)
            }
            assertTrue(transport.syncRequests.isEmpty())
            controller.refreshSync()
            assertEquals(1, transport.syncRequests.size)
            assertNull(controller.headerStatusRes)
            controller.clear()
        }
    }

    @Test fun aMissingSignInReturnCannotPublishIntoAClearedConversation() {
        val transport = ConversationCallTransport()
        val failures = mutableListOf<MatrixClientError>()
        val controller = ChannelConversationController(scope(), transport,
            onTransportFailure = { failures += it.reason })
        controller.bootstrap()
        transport.beforeSync = { controller.onForegroundChanged(false); controller.clear() }
        transport.failure = MatrixClientError.SSO_CALLBACK_UNAVAILABLE
        controller.refreshSync()
        assertTrue(controller.isCleared)
        assertTrue(failures.isEmpty())
        assertNull(controller.syncStatusRes)
    }

    @Test fun returningToForegroundRetriesAFailedFirstLoadOnceWithoutOverlappingRequests() {
        val transport = ConversationCallTransport().apply { failure = MatrixClientError.TRANSPORT }
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        controller.bootstrap()
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        assertEquals(1, transport.bootstrapRequests)
        assertTrue(queue.isEmpty())
        controller.onForegroundChanged(true)
        assertTrue(queue.isEmpty()) // Repeated foreground notifications do not restart a failed load.

        controller.onForegroundChanged(false)
        controller.onForegroundChanged(true)
        assertEquals(ConversationTimelineState.LOADING, controller.timelineState)
        controller.onForegroundChanged(true)
        controller.bootstrap()
        controller.refreshSync()
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertEquals(ConversationTimelineState.FAILED, controller.timelineState)
        assertEquals(2, transport.bootstrapRequests)
        assertTrue(queue.isEmpty()) // A second failure still waits for Retry or another foreground entry.

        transport.failure = null
        controller.onForegroundChanged(false)
        controller.onForegroundChanged(true)
        queue.removeAt(0).run()
        assertEquals(3, transport.bootstrapRequests)
        assertEquals(ConversationTimelineState.EMPTY, controller.timelineState)
        assertTrue(controller.composerEnabled)
        assertNull(controller.headerStatusRes)
        assertTrue(queue.isEmpty())
        controller.clear()
    }

    @Test fun failedMessageRetryExposesAButtonActionAndMinimumTouchTarget() {
        val previousInspectorSetting = isDebugInspectorInfoEnabled
        isDebugInspectorInfoEnabled = true
        try {
            val modifier = Modifier.failedMessageRetry(true, "failed-send", "Try again") { }
            val semantics = retrySemantics(modifier)
            assertEquals(Role.Button, semantics[SemanticsProperties.Role])
            assertFalse(semantics.contains(SemanticsProperties.Disabled))
            assertEquals("Try again", semantics[SemanticsActions.OnClick].label)
            assertNotNull(semantics[SemanticsActions.OnClick].action)
            val bounds = modifier.foldIn(emptyMap<String, Any?>()) { values, element ->
                values + ((element as? InspectableValue)?.inspectableElements
                    ?.map { it.name to it.value }?.toMap() ?: emptyMap())
            }
            assertEquals(48.dp, bounds["minWidth"])
            assertEquals(48.dp, bounds["minHeight"])
            assertTrue(retrySemantics(Modifier.failedMessageRetry(true, null, "Try again") { })
                .contains(SemanticsProperties.Disabled))
        } finally {
            isDebugInspectorInfoEnabled = previousInspectorSetting
        }
    }

    @Test fun retryDuringConnectionLossStaysFailedAndRecoveryEnablesOneSend() {
        val transport = ConversationCallTransport()
        val queue = mutableListOf<Runnable>()
        val controller = ChannelConversationController(scope(), transport, workerExecutor = Executor { queue += it })
        controller.bootstrap()
        queue.removeAt(0).run()
        transport.sendFailure = MatrixClientError.TRANSPORT
        controller.updateComposerText("Hello")
        controller.sendComposerMessage()
        queue.removeAt(0).run()
        val failedMessage = controller.messages.single()
        val transactionId = checkNotNull(failedMessage.transactionId)
        assertEquals(MatrixDeliveryStatus.FAILED, failedMessage.deliveryStatus)
        assertEquals(listOf(transactionId), transport.sentTransactions)

        transport.failure = MatrixClientError.TRANSPORT
        controller.refreshSync()
        queue.removeAt(0).run()
        assertFalse(controller.canRetrySend)
        val disabled = retrySemantics(Modifier.failedMessageRetry(controller.canRetrySend, transactionId,
            "Try again", controller::retryFailedMessage))
        assertEquals(Role.Button, disabled[SemanticsProperties.Role])
        assertTrue(disabled.contains(SemanticsProperties.Disabled))
        controller.retryFailedMessage(transactionId)
        assertEquals(MatrixDeliveryStatus.FAILED, controller.messages.single().deliveryStatus)
        assertTrue(queue.isEmpty())
        assertEquals(listOf(transactionId), transport.sentTransactions)

        transport.failure = null
        transport.sendFailure = null
        controller.refreshSync()
        assertFalse(controller.canRetrySend) // Wait for the channel's security revalidation.
        controller.retryFailedMessage(transactionId)
        assertEquals(MatrixDeliveryStatus.FAILED, controller.messages.single().deliveryStatus)
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertTrue(controller.canRetrySend)
        val enabled = retrySemantics(Modifier.failedMessageRetry(controller.canRetrySend, transactionId,
            "Try again", controller::retryFailedMessage))
        assertFalse(enabled.contains(SemanticsProperties.Disabled))
        controller.retryFailedMessage(transactionId)
        assertEquals(MatrixDeliveryStatus.SENDING, controller.messages.single().deliveryStatus)
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertEquals(listOf(transactionId, transactionId), transport.sentTransactions)
        assertEquals(failedMessage.key, controller.messages.single().key)
        assertEquals(MatrixDeliveryStatus.SENT, controller.messages.single().deliveryStatus)
        controller.retryFailedMessage(transactionId)
        assertTrue(queue.isEmpty())
        controller.clear()
        assertFalse(controller.canRetrySend)
    }

    @Test fun retryRequiresAnActiveForegroundPublicChannel() {
        for (boundary in listOf("background", "confidential", "unknown", "cleared")) {
            val transport = ConversationCallTransport()
            val controller = ChannelConversationController(scope(), transport)
            controller.bootstrap()
            transport.sendFailure = MatrixClientError.TRANSPORT
            controller.updateComposerText("Hello")
            controller.sendComposerMessage()
            val transactionId = checkNotNull(controller.messages.single().transactionId)
            assertTrue(controller.canRetrySend)
            when (boundary) {
                "background" -> controller.onForegroundChanged(false)
                "confidential" -> controller.updateChannelSecurity(true)
                "unknown" -> controller.updateChannelSecurity(null)
                "cleared" -> controller.clear()
            }
            assertFalse(boundary, controller.canRetrySend)
            controller.retryFailedMessage(transactionId)
            assertEquals(boundary, listOf(transactionId), transport.sentTransactions)
            assertTrue(boundary, controller.messages.none { it.deliveryStatus == MatrixDeliveryStatus.SENDING })
            controller.clear()
        }
    }

    private fun retrySemantics(modifier: Modifier): SemanticsConfiguration =
        modifier.foldIn(SemanticsConfiguration()) { config, element ->
            val node = (element as? ModifierNodeElement<*>)?.create()
            if (node is SemanticsModifierNode) with(node) { config.applySemantics() }
            config
        }

    private fun scope() = ChannelConversationScope(ORG, CHANNEL, "audio", "", ChannelKind.AUDIO, ChannelRoomState.READY, false)
}

private class ConversationCallMedia : LiveKitWebRTCSession {
    var disconnects = 0; var microphoneEnabled = false
    override fun connect(call: AuthenticatedNativeCall) {}
    override fun microphone(enabled: Boolean) { microphoneEnabled = enabled }
    override fun audioSession(active: Boolean) {}
    override fun networkPathChanged() {}
    override fun disconnect() { disconnects++; microphoneEnabled = false }
}

internal class ConversationCallTransport : ChannelConversationTransport {
    override val ownUserId = "@member:example.org"
    var backfillFailure: MatrixClientError? = null
    override fun backfillRoomMessages(roomId: String, fromToken: String, limit: Int): List<MatrixRawTimelineEvent> {
        backfillFailure?.let { throw MatrixClientException(it) }
        return emptyList()
    }
    var failure: MatrixClientError? = null
    var reactionFailure: MatrixClientError? = null
    var sendFailure: MatrixClientError? = null
    var beforeBootstrap: (() -> Unit)? = null
    var beforeSync: (() -> Unit)? = null
    val sentTransactions = mutableListOf<String>()
    var bootstrapRequests = 0
    var batch = MatrixSyncBatch("s", emptyMap(), plaintextAllowedRooms = setOf(ROOM))
    val syncRequests = mutableListOf<Pair<String, String?>>()
    override fun bootstrapRoom(organisationId: String, channelId: String): BootstrappedMatrixRoom {
        bootstrapRequests++
        beforeBootstrap?.invoke()
        if (channelId == OTHER_CHANNEL) return BootstrappedMatrixRoom(OTHER_ROOM,
            MatrixSyncBatch("other", emptyMap(), plaintextAllowedRooms = setOf(OTHER_ROOM)))
        failure?.let { throw MatrixClientException(it) }
        return BootstrappedMatrixRoom(ROOM, batch)
    }
    override fun syncRoom(roomId: String, since: String?): MatrixSyncBatch {
        syncRequests += roomId to since
        beforeSync?.invoke()
        if (roomId == OTHER_ROOM) return MatrixSyncBatch("other", emptyMap(), plaintextAllowedRooms = setOf(OTHER_ROOM))
        failure?.let { throw MatrixClientException(it) }
        return batch
    }
    override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>): String {
        sentTransactions += transactionId
        sendFailure?.let { throw MatrixClientException(it) }
        return "\$sent"
    }
    override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) = "\$edit"
    override fun redactEvent(roomId: String, transactionId: String, targetEventId: String) = "\$redacted"
    override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String): String {
        reactionFailure?.let { throw MatrixClientException(it) }
        return "\$reaction"
    }
    override fun uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload): AttachmentMetadataRef = error("unused")
}
