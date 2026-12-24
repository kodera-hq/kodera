package io.kodera.android.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.*
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.entry.Deployment
import org.junit.Assert.*
import org.junit.Test

internal class ReportResolverFixture(
    manualReportMembershipId: ((organisationId: String, sender: String) -> String?)? = null,
    /** What Core answers to every list of blocks, the first one at sign-in included. */
    var listBlocksHandler: (String, String?) -> SafetyOutcome<BlockedMembersPage> = { _, _ ->
        SafetyOutcome.Accepted(BlockedMembersPage(emptyList(), hasMore = false, nextCursor = null))
    },
) {
    val workers = SafetyTaskQueue()
    val main = SafetyTaskQueue()
    val resolveCalls = mutableListOf<Triple<String, String, List<String>>>()
    val reportCalls = mutableListOf<ReportCall>()

    data class ReportCall(
        val organisationId: String,
        val membershipId: String,
        val reason: String,
        val idempotencyKey: String,
        val channelId: String?,
        val eventId: String?,
    )

    var resolveHandler: (String, String, List<String>) -> SafetyOutcome<Map<String, String>> = { _, _, _ ->
        SafetyOutcome.Accepted(emptyMap())
    }
    var reportHandler: (ReportCall) -> SafetyOutcome<AbuseReportReceipt> = { call ->
        SafetyOutcome.Accepted(AbuseReportReceipt(RECEIPT_ID, call.membershipId, call.reason, AbuseReportStatus.Open))
    }

    val listBlocksCalls = mutableListOf<Pair<String, String?>>()
    val blockCalls = mutableListOf<Triple<String, String, String>>()
    val unblockCalls = mutableListOf<Pair<String, String>>()
    var blockHandler: (String) -> SafetyOutcome<BlockedMemberRecord> = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
    var unblockHandler: (String) -> SafetyOutcome<Unit> = { SafetyOutcome.Accepted(Unit) }

    val roomEventsByChannel = linkedMapOf<String, List<MatrixRawTimelineEvent>>()
    val roomFailureByChannel = linkedMapOf<String, MatrixClientError?>()
    private var syncCounter = 0

    private val client = "test-client"
    private val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
    private val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
    private val configuration = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
    private val backend = object : AuthorizationBackend {
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) = StoredGrant(issuer.issuer, "test-grant")
        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("test-token", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
    }
    private val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)

    private val channelA = textChannel(CHANNEL_A, "general")
    private val channelB = textChannel(CHANNEL_B, "random")
    private val channelOrgB = textChannel(CHANNEL_ORG_B, "beta-general")

    private val profile = MemberProfile(
        RECEIPT_ID,
        "member@example.test",
        "Member",
        listOf(
            MemberOrganisation(ORG_A, "acme-sa", "Acme", "acme-sa", "member", "active"),
            MemberOrganisation(ORG_B, "beta-sa", "Beta", "acme-sa", "member", "active"),
        ),
    )

    private fun workspaceSnapshot(orgId: String): WorkspaceSnapshot = when (orgId) {
        ORG_A -> WorkspaceSnapshot(
            ORG_A,
            WorkspaceState.INITIALISED,
            WorkspaceSetup(WorkspaceSetupState.READY, null),
            false,
            PROXIMITY_CHANNEL_A,
            emptyList(),
            listOf(channelA, channelB),
        )
        else -> WorkspaceSnapshot(
            ORG_B,
            WorkspaceState.INITIALISED,
            WorkspaceSetup(WorkspaceSetupState.READY, null),
            false,
            PROXIMITY_CHANNEL_B,
            emptyList(),
            listOf(channelOrgB),
        )
    }

    private fun transportFor(channelId: String): ChannelConversationTransport = object : ChannelConversationTransport {
        override val ownUserId: String = OWN_USER_ID
        private val roomId = "!room-$channelId:acme.kodera.test"

        private fun nextBatch(): MatrixSyncBatch {
            roomFailureByChannel[channelId]?.let { throw MatrixClientException(it) }
            val events = roomEventsByChannel[channelId].orEmpty()
            return MatrixSyncBatch(
                nextBatch = "s-${++syncCounter}",
                roomEvents = mapOf(roomId to events),
                plaintextAllowedRooms = setOf(roomId),
            )
        }

        override fun bootstrapRoom(organisationId: String, channelId: String): BootstrappedMatrixRoom =
            BootstrappedMatrixRoom(roomId, nextBatch())

        override fun syncRoom(roomId: String, since: String?): MatrixSyncBatch = nextBatch()
        override fun backfillRoomMessages(roomId: String, fromToken: String, limit: Int): List<MatrixRawTimelineEvent> = emptyList()
        override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>) = "\$sent"
        override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) = "\$edit"
        override fun redactEvent(roomId: String, transactionId: String, targetEventId: String) = "\$redact"
        override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) = "\$react"
        override fun uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload) = error("unused")
    }

    val controller = SessionController(
        deployment = Deployment(null, configuration, coreOrigin, null),
        backend = null,
        service = service,
        main = main,
        onMainThread = { true },
        workers = workers,
        fetchMember = { MeOutcome.Member(profile) },
        fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceSnapshot(orgId)) },
        conversationTransportFactory = { scope, _, _, _, _, _ -> transportFor(scope.channelId) },
        requestReport = { _, orgId, membershipId, reason, key, channelId, eventId ->
            val call = ReportCall(orgId, membershipId, reason, key, channelId, eventId)
            reportCalls += call
            reportHandler(call)
        },
        reportMembershipId = manualReportMembershipId,
        requestResolveSenders = { _, orgId, channelId, senders ->
            resolveCalls += Triple(orgId, channelId, senders.toList())
            resolveHandler(orgId, channelId, senders)
        },
        requestListBlocks = { _, orgId, cursor, _ ->
            listBlocksCalls += orgId to cursor
            listBlocksHandler(orgId, cursor)
        },
        requestBlock = { _, orgId, membershipId, key ->
            blockCalls += Triple(orgId, membershipId, key)
            blockHandler(membershipId)
        },
        requestUnblock = { _, orgId, membershipId ->
            unblockCalls += orgId to membershipId
            unblockHandler(membershipId)
        },
    )

    init {
        controller.onForeground()
        controller.selectOrganisation(organisationId = ORG_A)
        check(controller.enter(service.signInAccepted(issuer), refreshFirst = false))
        drainAll()
        check(controller.member is MemberState.Loaded)
        check(controller.workspace is WorkspaceViewState.Loaded)
    }

    fun drainAll() {
        while (workers.size > 0 || main.size > 0) {
            workers.drain()
            main.drain()
        }
    }

    fun openChannelA(bootstrap: Boolean = true): ChannelConversationController {
        controller.openChannel(channelA, ORG_A)
        val conversation = checkNotNull(controller.activeConversation)
        if (bootstrap) {
            conversation.bootstrap()
            drainAll()
        }
        return conversation
    }

    fun openChannelB(bootstrap: Boolean = true): ChannelConversationController {
        controller.openChannel(channelB, ORG_A)
        val conversation = checkNotNull(controller.activeConversation)
        if (bootstrap) {
            conversation.bootstrap()
            drainAll()
        }
        return conversation
    }

    fun openOrgBChannel(bootstrap: Boolean = true): ChannelConversationController {
        controller.selectOrganisation(organisationId = ORG_B)
        drainAll()
        controller.openChannel(channelOrgB, ORG_B)
        val conversation = checkNotNull(controller.activeConversation)
        if (bootstrap) {
            conversation.bootstrap()
            drainAll()
        }
        return conversation
    }

    companion object {
        const val ORG_A = "11111111-2222-4333-8444-555555555551"
        const val ORG_B = "11111111-2222-4333-8444-555555555552"
        const val CHANNEL_A = "33333333-2222-4333-8444-555555555551"
        const val CHANNEL_B = "33333333-2222-4333-8444-555555555552"
        const val CHANNEL_ORG_B = "33333333-2222-4333-8444-555555555553"
        const val PROXIMITY_CHANNEL_A = "99999999-2222-4333-8444-555555555551"
        const val PROXIMITY_CHANNEL_B = "99999999-2222-4333-8444-555555555552"
        const val ALICE_MEMBERSHIP = "22222222-2222-4333-8444-555555555551"
        const val BOB_MEMBERSHIP = "22222222-2222-4333-8444-555555555552"
        const val RECEIPT_ID = "44444444-2222-4333-8444-555555555555"
        const val ATTEMPT_KEY = "55555555-2222-4333-8444-555555555555"
        const val OWN_USER_ID = "@me:acme.kodera.test"
        const val ALICE = "@alice:acme.kodera.test"
        const val BOB = "@bob:acme.kodera.test"
        const val EXTERNAL = "@outsider:other.example.test"

        fun textChannel(id: String, name: String) = WorkspaceChannel(
            id = id,
            kind = ChannelKind.TEXT,
            name = name,
            templateKey = name,
            topic = "Topic",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = false,
        )

        fun textEvent(
            eventId: String,
            sender: String,
            body: String = "hello",
            ts: Long = 1_700_000_000_000L,
            redacted: Boolean = false,
        ) = MatrixRawTimelineEvent(
            type = "m.room.message",
            eventId = eventId,
            sender = sender,
            originServerTs = ts,
            msgtype = "m.text",
            body = body,
            isRedactedUnsigned = redacted,
        )
    }
}

class ReportSenderResolverSessionTests {
    @Test fun automaticResolutionEnablesReportSubmissionAndFullAbuseReport() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "mine"),
        )
        f.resolveHandler = { orgId, channelId, senders ->
            assertEquals(ReportResolverFixture.ORG_A, orgId)
            assertEquals(ReportResolverFixture.CHANNEL_A, channelId)
            assertEquals(listOf(ReportResolverFixture.ALICE), senders)
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }

        val conversation = f.openChannelA()
        val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }
        val selfMsg = conversation.messages.first { it.eventId == "\$evt-self" }

        assertEquals(1, f.resolveCalls.size)
        assertNull(f.controller.reportSubmission(selfMsg))
        val submission = requireNotNull(f.controller.reportSubmission(aliceMsg))

        var outcome: SafetyOutcome<AbuseReportReceipt>? = null
        submission("Spam: unsolicited link", ReportResolverFixture.ATTEMPT_KEY) { outcome = it }
        f.drainAll()

        assertEquals(
            SafetyOutcome.Accepted(
                AbuseReportReceipt(
                    ReportResolverFixture.RECEIPT_ID,
                    ReportResolverFixture.ALICE_MEMBERSHIP,
                    "Spam: unsolicited link",
                    AbuseReportStatus.Open,
                ),
            ),
            outcome,
        )
        val call = f.reportCalls.single()
        assertEquals(ReportResolverFixture.ORG_A, call.organisationId)
        assertEquals(ReportResolverFixture.ALICE_MEMBERSHIP, call.membershipId)
        assertEquals(ReportResolverFixture.CHANNEL_A, call.channelId)
        assertEquals("\$evt-alice", call.eventId)
        assertEquals("Spam: unsolicited link", call.reason)
        assertEquals(ReportResolverFixture.ATTEMPT_KEY, call.idempotencyKey)
    }

    @Test fun omittedNonRetryableSelfRedactedPendingAndInvalidSendersStayFailClosedWithoutSpinLoop() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-ext", ReportResolverFixture.EXTERNAL, "ext"),
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "self"),
            ReportResolverFixture.textEvent("\$evt-redacted", ReportResolverFixture.BOB, "gone", redacted = true),
            ReportResolverFixture.textEvent("\$evt-invalid", "not-a-matrix-id", "bad"),
        )
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Accepted(emptyMap()) }

        val conversation = f.openChannelA()
        assertEquals(1, f.resolveCalls.size)
        assertEquals(listOf(ReportResolverFixture.EXTERNAL), f.resolveCalls.single().third)

        val extMsg = conversation.messages.first { it.eventId == "\$evt-ext" }
        val selfMsg = conversation.messages.first { it.eventId == "\$evt-self" }
        val redactedMsg = conversation.messages.first { it.eventId == "\$evt-redacted" }
        val invalidMsg = conversation.messages.first { it.eventId == "\$evt-invalid" }
        val pendingMsg = MatrixTimelineMessage(
            key = "pending:1",
            eventId = "\$evt-pending",
            transactionId = "tx-1",
            sender = ReportResolverFixture.ALICE,
            senderDisplayName = "Alice",
            body = "pending",
            originServerTs = 1L,
            deliveryStatus = MatrixDeliveryStatus.SENDING,
        )
        val blankEventMsg = MatrixTimelineMessage(
            key = "blank:1",
            eventId = "   ",
            transactionId = null,
            sender = ReportResolverFixture.ALICE,
            senderDisplayName = "Alice",
            body = "blank",
            originServerTs = 2L,
            deliveryStatus = MatrixDeliveryStatus.SENT,
        )

        listOf(extMsg, selfMsg, redactedMsg, invalidMsg, pendingMsg, blankEventMsg).forEach {
            assertNull(f.controller.reportSubmission(it))
            f.controller.prepareReportActions(it)
        }
        conversation.refreshSync()
        f.drainAll()
        assertEquals(1, f.resolveCalls.size)

        // Non-retryable 403 settles a newly arriving sender and does not spin-loop.
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] =
            f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A].orEmpty() +
                ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "new")
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Forbidden) }
        conversation.refreshSync()
        f.drainAll()
        val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }
        assertEquals(2, f.resolveCalls.size)
        assertNull(f.controller.reportSubmission(aliceMsg))

        f.controller.prepareReportActions(aliceMsg)
        conversation.refreshSync()
        f.drainAll()
        assertEquals(2, f.resolveCalls.size)
        assertNull(f.controller.reportSubmission(aliceMsg))
    }

    @Test fun moreThanFiftyUniqueSendersAreChunkedIntoBoundedBatchesOfAtMostFifty() {
        val f = ReportResolverFixture()
        val senders = (1..125).map { "@member$it:acme.kodera.test" }
        val memberships = senders.mapIndexed { idx, sender ->
            sender to String.format("22222222-2222-4333-8444-%012d", idx + 1)
        }.toMap()
        // Add duplicates as well to confirm deduplication across timeline.
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] =
            (senders + senders.take(10)).mapIndexed { idx, sender ->
                ReportResolverFixture.textEvent("\$evt-$idx", sender, "msg $idx", ts = 1_700_000_000_000L + idx)
            }
        f.resolveHandler = { _, _, batch ->
            assertTrue(batch.size <= CoreSafetyClient.MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE)
            SafetyOutcome.Accepted(batch.associateWith { requireNotNull(memberships[it]) })
        }

        val conversation = f.openChannelA()
        assertEquals(listOf(50, 50, 25), f.resolveCalls.map { it.third.size })
        assertEquals(senders, f.resolveCalls.flatMap { it.third })

        val firstMsg = conversation.messages.first { it.sender == senders.first() }
        val lastMsg = conversation.messages.first { it.sender == senders.last() }
        assertNotNull(f.controller.reportSubmission(firstMsg))
        assertNotNull(f.controller.reportSubmission(lastMsg))
    }

    @Test fun transientRetryableFailureDoesNotPoisonCacheOrSpinOnSyncAndRetriesOnPrepare() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Unavailable) }

        val conversation = f.openChannelA()
        val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }
        assertEquals(1, f.resolveCalls.size)
        assertNull(f.controller.reportSubmission(aliceMsg))

        // Passive periodic sync polls must not spin-loop while Core is 503.
        conversation.refreshSync()
        f.drainAll()
        assertEquals(1, f.resolveCalls.size)
        assertNull(f.controller.reportSubmission(aliceMsg))

        // Opening MessageActionSheet calls prepareReportActions, retrying cleanly without duplicate in-flight dispatch.
        f.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val observer = SnapshotStateObserver { it() }
        var snapshotInvalidated = false
        observer.start()
        try {
            observer.observeReads(Unit, { snapshotInvalidated = true }) {
                assertNull(f.controller.reportSubmission(aliceMsg))
            }
            f.controller.prepareReportActions(aliceMsg)
            // Calling prepare again while already in-flight must not dispatch a second worker task.
            f.controller.prepareReportActions(aliceMsg)
            assertEquals(1, f.workers.size)
            f.drainAll()
            Snapshot.sendApplyNotifications()
            assertTrue(snapshotInvalidated)
        } finally {
            observer.stop()
        }
        assertEquals(2, f.resolveCalls.size)
        assertNotNull(f.controller.reportSubmission(aliceMsg))
    }

    @Test fun channelSwitchAndCloseWipeCacheAndFenceStaleAsyncReplies() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_B] = listOf(
            ReportResolverFixture.textEvent("\$evt-bob", ReportResolverFixture.BOB, "yo"),
        )
        f.resolveHandler = { _, channelId, senders ->
            when {
                channelId == ReportResolverFixture.CHANNEL_A && ReportResolverFixture.ALICE in senders ->
                    SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
                else -> SafetyOutcome.Accepted(emptyMap())
            }
        }

        // Open A and hold its resolve worker task before completion.
        val convA = f.openChannelA(bootstrap = false)
        convA.bootstrap()
        // Run bootstrap worker + main publication (which enqueues the resolve worker task).
        f.workers.next()
        f.main.next()
        val aliceMsg = convA.messages.first { it.eventId == "\$evt-alice" }
        assertEquals(1, f.workers.size)
        assertNull(f.controller.reportSubmission(aliceMsg))

        // Close channel A and immediately reopen channel A before the stale worker lands.
        f.controller.closeChannel()
        val reopenedA = f.openChannelA(bootstrap = false)
        reopenedA.bootstrap()
        // Now drain the stale channel A resolve worker + its main publication first, keeping reopenedA bootstrap queued.
        f.workers.next() // stale resolve from convA
        f.main.drain()
        // Reopened A's bootstrap runs next, with handler returning empty so only a leaked stale cache would match.
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Accepted(emptyMap()) }
        f.drainAll()
        val reopenedAliceMsg = reopenedA.messages.first { it.eventId == "\$evt-alice" }
        assertNull(f.controller.reportSubmission(reopenedAliceMsg))

        // Resolve Alice in A, then switch to B: Alice's submission from A is immediately invalidated.
        f.controller.closeChannel()
        f.resolveHandler = { _, channelId, _ ->
            if (channelId == ReportResolverFixture.CHANNEL_A) {
                SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
            } else {
                SafetyOutcome.Accepted(emptyMap())
            }
        }
        val convA2 = f.openChannelA()
        val msgA2 = convA2.messages.first { it.eventId == "\$evt-alice" }
        val capturedSubmission = requireNotNull(f.controller.reportSubmission(msgA2))

        val convB = f.openChannelB()
        assertNotNull(convB)
        var capturedOutcome: SafetyOutcome<AbuseReportReceipt>? = null
        capturedSubmission("spam", ReportResolverFixture.ATTEMPT_KEY) { capturedOutcome = it }
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Forbidden), capturedOutcome)
        assertTrue(f.reportCalls.isEmpty())
    }

    @Test fun orgSwitchAccessEndedSignOutCloseAndSignedOutOutcomeImmediatelyWipeCache() {
        // 1. Org switch wipes cache.
        val fOrg = ReportResolverFixture()
        fOrg.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fOrg.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val convA = fOrg.openChannelA()
        val msgA = convA.messages.first { it.eventId == "\$evt-alice" }
        val subA = requireNotNull(fOrg.controller.reportSubmission(msgA))
        fOrg.openOrgBChannel()
        var orgSwitchOutcome: SafetyOutcome<AbuseReportReceipt>? = null
        subA("spam", ReportResolverFixture.ATTEMPT_KEY) { orgSwitchOutcome = it }
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Forbidden), orgSwitchOutcome)

        // 2. ACCESS_ENDED wipes cache and blocks captured submission.
        val fAccess = ReportResolverFixture()
        fAccess.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fAccess.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val convAccess = fAccess.openChannelA()
        val msgAccess = convAccess.messages.first { it.eventId == "\$evt-alice" }
        val subAccess = requireNotNull(fAccess.controller.reportSubmission(msgAccess))
        fAccess.roomFailureByChannel[ReportResolverFixture.CHANNEL_A] = MatrixClientError.ACCESS_ENDED
        convAccess.refreshSync()
        fAccess.drainAll()
        assertEquals(MatrixClientError.ACCESS_ENDED, convAccess.messagesNotice)
        assertNull(fAccess.controller.reportSubmission(msgAccess))
        var accessOutcome: SafetyOutcome<AbuseReportReceipt>? = null
        subAccess("spam", ReportResolverFixture.ATTEMPT_KEY) { accessOutcome = it }
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Forbidden), accessOutcome)

        // 3. SafetyOutcome.SignedOut immediately wipes previously resolved senders in cache.
        val fSignedOut = ReportResolverFixture()
        fSignedOut.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fSignedOut.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val convSignedOut = fSignedOut.openChannelA()
        val msgAlice = convSignedOut.messages.first { it.eventId == "\$evt-alice" }
        assertNotNull(fSignedOut.controller.reportSubmission(msgAlice))
        fSignedOut.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] =
            fSignedOut.roomEventsByChannel[ReportResolverFixture.CHANNEL_A].orEmpty() +
                ReportResolverFixture.textEvent("\$evt-bob", ReportResolverFixture.BOB, "yo")
        fSignedOut.resolveHandler = { _, _, _ -> SafetyOutcome.SignedOut }
        convSignedOut.refreshSync()
        fSignedOut.drainAll()
        assertNull(fSignedOut.controller.reportSubmission(msgAlice))

        // 4. signOut() and close() wipe cache and fence late replies.
        val fSignOut = ReportResolverFixture()
        fSignOut.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fSignOut.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val convSignOut = fSignOut.openChannelA()
        val msgSignOut = convSignOut.messages.first { it.eventId == "\$evt-alice" }
        assertNotNull(fSignOut.controller.reportSubmission(msgSignOut))
        fSignOut.controller.signOut()
        fSignOut.drainAll()
        assertNull(fSignOut.controller.reportSubmission(msgSignOut))

        val fClose = ReportResolverFixture()
        fClose.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fClose.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        val convClose = fClose.openChannelA()
        val msgClose = convClose.messages.first { it.eventId == "\$evt-alice" }
        assertNotNull(fClose.controller.reportSubmission(msgClose))
        fClose.controller.close()
        assertNull(fClose.controller.reportSubmission(msgClose))
    }

    @Test fun manualReportMembershipIdOverrideRemainsBackwardCompatibleWithoutCallingResolver() {
        val f = ReportResolverFixture(
            manualReportMembershipId = { orgId, sender ->
                if (orgId == ReportResolverFixture.ORG_A && sender == ReportResolverFixture.ALICE) {
                    ReportResolverFixture.ALICE_MEMBERSHIP
                } else null
            },
        )
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
            ReportResolverFixture.textEvent("\$evt-bob", ReportResolverFixture.BOB, "yo"),
        )

        val conversation = f.openChannelA()
        val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }
        val bobMsg = conversation.messages.first { it.eventId == "\$evt-bob" }

        assertTrue(f.resolveCalls.isEmpty())
        assertNotNull(f.controller.reportSubmission(aliceMsg))
        assertNull(f.controller.reportSubmission(bobMsg))
        f.controller.prepareReportActions(bobMsg)
        f.drainAll()
        assertTrue(f.resolveCalls.isEmpty())
    }

    @Test fun crossOrgActiveMatrixSessionOverwriteCannotEnableSelfReportingOrResolveSelfSender() {
        val otherOrgSession = PersistedMatrixSession(
            homeserverOrigin = url(ConnectionPolicy.HTTPS, "beta-sa.kodera.test"),
            serverName = "beta-sa.kodera.test",
            userId = "@me:beta-sa.kodera.test",
            deviceId = "KDR-OTHER",
            accessToken = "other-token",
            refreshToken = null,
        )
        val activeMatrixSessionField = SessionController::class.java.getDeclaredField("activeMatrixSession").apply {
            isAccessible = true
        }

        // 1. B10 resolver path: overwriting global activeMatrixSession with another org's userId must never
        // resolve or expose reporting for the open conversation's own sender.
        val f = ReportResolverFixture()
        activeMatrixSessionField.set(f.controller, otherOrgSession)
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "mine"),
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "theirs"),
        )
        f.resolveHandler = { _, _, senders ->
            SafetyOutcome.Accepted(
                senders.associateWith {
                    if (it == ReportResolverFixture.OWN_USER_ID) ReportResolverFixture.BOB_MEMBERSHIP
                    else ReportResolverFixture.ALICE_MEMBERSHIP
                },
            )
        }
        val conversation = f.openChannelA()
        val selfMsg = conversation.messages.first { it.eventId == "\$evt-self" }
        val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }

        assertEquals(1, f.resolveCalls.size)
        assertEquals(listOf(ReportResolverFixture.ALICE), f.resolveCalls.single().third)
        assertNull(f.controller.reportSubmission(selfMsg))
        assertNotNull(f.controller.reportSubmission(aliceMsg))
        f.controller.prepareReportActions(selfMsg)
        f.drainAll()
        assertEquals(1, f.resolveCalls.size)

        // 2. Manual directory override returning a UUID for OWN_USER_ID still refuses self-reporting even after
        // activeMatrixSession was overwritten by another org.
        val fManual = ReportResolverFixture(
            manualReportMembershipId = { _, sender ->
                if (sender == ReportResolverFixture.OWN_USER_ID) ReportResolverFixture.ALICE_MEMBERSHIP else null
            },
        )
        activeMatrixSessionField.set(fManual.controller, otherOrgSession)
        fManual.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "mine"),
        )
        val manualConversation = fManual.openChannelA()
        val manualSelfMsg = manualConversation.messages.first { it.eventId == "\$evt-self" }
        assertNull(fManual.controller.reportSubmission(manualSelfMsg))

        // 3. Production path (conversationTransportFactory == null) binds ownUserId exclusively to
        // activeConversationMatrixSession and ignores global activeMatrixSession overwrites.
        val prodFixture = SafetyControllerFixture()
        activeMatrixSessionField.set(prodFixture.controller, otherOrgSession)
        val verifiedOwnUserIdMethod = SessionController::class.java
            .getDeclaredMethod("verifiedOwnUserId", ChannelConversationController::class.java)
            .apply { isAccessible = true }
        val activeConvDelegate = SessionController::class.java
            .getDeclaredField("activeConversation\$delegate")
            .apply { isAccessible = true }
            .get(prodFixture.controller) as androidx.compose.runtime.MutableState<ChannelConversationController?>
        val boundSessionField = SessionController::class.java.getDeclaredField("activeConversationMatrixSession").apply {
            isAccessible = true
        }
        val syntheticConv = ChannelConversationController(
            ChannelConversationScope(
                ReportResolverFixture.ORG_A,
                ReportResolverFixture.CHANNEL_A,
                "general",
                "",
                ChannelKind.TEXT,
                ChannelRoomState.READY,
                false,
            ),
        )
        val boundRef = java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>(
            PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "acme.kodera.test"),
                serverName = "acme.kodera.test",
                userId = ReportResolverFixture.OWN_USER_ID,
                deviceId = "KDR-ACME",
                accessToken = "acme-token",
                refreshToken = null,
            ),
        )
        activeConvDelegate.value = syntheticConv
        boundSessionField.set(prodFixture.controller, syntheticConv to boundRef)
        assertEquals(
            ReportResolverFixture.OWN_USER_ID,
            verifiedOwnUserIdMethod.invoke(prodFixture.controller, syntheticConv),
        )
        // Clearing the conversation-bound session fails closed even though global activeMatrixSession is still set.
        boundRef.set(null)
        assertNull(verifiedOwnUserIdMethod.invoke(prodFixture.controller, syntheticConv))
    }

    @Test fun queuedWorkerSkipsHttpDispatchAfterInvalidationAndWorkspaceAccessEndedBlocksReports() {
        // 1. closeChannel() before queued worker runs aborts before calling requestResolveSenders.
        val fClose = ReportResolverFixture()
        fClose.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        val convClose = fClose.openChannelA(bootstrap = false)
        convClose.bootstrap()
        fClose.workers.next() // bootstrapRoom
        fClose.main.next()    // publishes messages and enqueues resolve worker
        assertEquals(1, fClose.workers.size)
        fClose.controller.closeChannel()
        fClose.drainAll()
        assertTrue(fClose.resolveCalls.isEmpty())

        // 2. ACCESS_ENDED before queued retry worker runs aborts before calling requestResolveSenders.
        val fAccessOrder = ReportResolverFixture()
        fAccessOrder.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        fAccessOrder.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        val convOrder = fAccessOrder.openChannelA()
        val aliceOrderMsg = convOrder.messages.first { it.eventId == "\$evt-alice" }
        assertEquals(1, fAccessOrder.resolveCalls.size)
        fAccessOrder.roomFailureByChannel[ReportResolverFixture.CHANNEL_A] = MatrixClientError.ACCESS_ENDED
        convOrder.refreshSync()
        fAccessOrder.workers.next() // refreshSync throws ACCESS_ENDED and queues main publication
        fAccessOrder.controller.prepareReportActions(aliceOrderMsg) // queues resolve worker while ACCESS_ENDED is queued on main
        assertEquals(1, fAccessOrder.workers.size)
        fAccessOrder.main.drain() // publishes ACCESS_ENDED and invalidates cache BEFORE the queued resolve worker runs
        assertEquals(MatrixClientError.ACCESS_ENDED, convOrder.messagesNotice)
        fAccessOrder.drainAll() // queued resolve worker now runs and MUST skip HTTP dispatch
        assertEquals(1, fAccessOrder.resolveCalls.size)

        // 3. Workspace-level ACCESS_ENDED immediately disables reporting, refuses captured submissions,
        // and blocks new sender resolution.
        val fWorkspace = ReportResolverFixture()
        fWorkspace.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
            ReportResolverFixture.textEvent("\$evt-bob", ReportResolverFixture.BOB, "yo"),
        )
        fWorkspace.resolveHandler = { _, _, senders ->
            SafetyOutcome.Accepted(
                senders.filter { it == ReportResolverFixture.ALICE }
                    .associateWith { ReportResolverFixture.ALICE_MEMBERSHIP },
            )
        }
        val convWs = fWorkspace.openChannelA()
        val aliceWsMsg = convWs.messages.first { it.eventId == "\$evt-alice" }
        val bobWsMsg = convWs.messages.first { it.eventId == "\$evt-bob" }
        val capturedSubmission = requireNotNull(fWorkspace.controller.reportSubmission(aliceWsMsg))
        assertEquals(1, fWorkspace.resolveCalls.size)

        @Suppress("UNCHECKED_CAST")
        val workspaceMessagesDelegate = SessionController::class.java
            .getDeclaredField("workspaceMessages\$delegate")
            .apply { isAccessible = true }
            .get(fWorkspace.controller) as androidx.compose.runtime.MutableState<WorkspaceMessagesState>
        workspaceMessagesDelegate.value = WorkspaceMessagesState.Failed(MatrixClientError.ACCESS_ENDED)
        assertNull(fWorkspace.controller.reportSubmission(aliceWsMsg))
        var refusedOutcome: SafetyOutcome<AbuseReportReceipt>? = null
        capturedSubmission("spam", ReportResolverFixture.ATTEMPT_KEY) { refusedOutcome = it }
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Forbidden), refusedOutcome)
        assertTrue(fWorkspace.reportCalls.isEmpty())

        fWorkspace.controller.prepareReportActions(bobWsMsg)
        fWorkspace.drainAll()
        assertEquals(1, fWorkspace.resolveCalls.size)
    }

    @Test fun endHomeserverAccessAbortsQueuedResolverWorkerBeforeMainDrain() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hi"),
        )
        val conversation = f.openChannelA(bootstrap = false)
        conversation.bootstrap()
        f.workers.next() // bootstrapRoom
        f.main.next()    // publishes messages and enqueues resolve worker
        assertEquals(1, f.workers.size)
        assertEquals(0, f.main.size)

        val boundSessionField = SessionController::class.java
            .getDeclaredField("activeConversationMatrixSession")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val boundPair = boundSessionField.get(f.controller)
            as Pair<ChannelConversationController, java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>>
        boundPair.second.set(
            PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "acme.kodera.test"),
                serverName = "acme.kodera.test",
                userId = ReportResolverFixture.OWN_USER_ID,
                deviceId = "KDR-ACME",
                accessToken = "acme-token",
                refreshToken = null,
            ),
        )

        val tempDir = java.nio.file.Files.createTempDirectory("b10-end-access-test").toFile()
        try {
            val vaultDir = java.io.File(tempDir, "vault-v2").apply { mkdirs() }
            val secretKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val keys = object : SessionKeys {
                override fun existing(): javax.crypto.SecretKey? = secretKey
                override fun getOrCreate(): javax.crypto.SecretKey = secretKey
                override fun destroy() {}
            }
            val vault = RustSessionVault(
                vaultDir,
                { keys },
                java.io.File(tempDir, "vault.bin"),
                keys,
            )
            val binding = SessionVaultBinding(
                url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa"),
                io.kodera.android.domain.VaultAccount("acme.kodera.test", ReportResolverFixture.OWN_USER_ID),
                ReportResolverFixture.ORG_A,
                "01935800-0000-7000-8000-000000000042",
            )
            val endHomeserverAccess = SessionController::class.java.getDeclaredMethod(
                "endHomeserverAccess",
                RustSessionVault::class.java,
                SessionVaultBinding::class.java,
                Function0::class.java,
            ).apply { isAccessible = true }
            endHomeserverAccess.invoke(f.controller, vault, binding, { true })

            // Bound session was cleared synchronously and clearReportSenderCache() is still queued on main.
            assertNull(boundPair.second.get())
            assertEquals(1, f.main.size)
            assertEquals(1, f.workers.size)

            // Worker runs BEFORE main.drain(): MUST abort without dispatching requestResolveSenders.
            f.workers.next()
            assertTrue(f.resolveCalls.isEmpty())

            f.main.drain()
            val aliceMsg = conversation.messages.first { it.eventId == "\$evt-alice" }
            assertNull(f.controller.reportSubmission(aliceMsg))
        } finally {
            tempDir.deleteRecursively()
        }

        // Also verify production-mode (conversationTransportFactory == null) worker aborts solely on
        // boundSessionRef clearing, even before main runs.
        val workers = SafetyTaskQueue()
        val main = SafetyTaskQueue()
        val prodResolveCalls = mutableListOf<List<String>>()
        val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
        val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        val client = "test-client"
        val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) = StoredGrant(issuer.issuer, "grant")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("token", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
        }
        val service = KoderaSignInService(config, InMemoryTokenStore(), backend)
        val channelA = ReportResolverFixture.textChannel(ReportResolverFixture.CHANNEL_A, "general")
        val snapshot = WorkspaceSnapshot(
            ReportResolverFixture.ORG_A,
            WorkspaceState.INITIALISED,
            WorkspaceSetup(WorkspaceSetupState.READY, null),
            false,
            ReportResolverFixture.PROXIMITY_CHANNEL_A,
            emptyList(),
            listOf(channelA),
        )
        val profile = MemberProfile(
            ReportResolverFixture.RECEIPT_ID,
            "member@example.test",
            "Member",
            listOf(MemberOrganisation(ReportResolverFixture.ORG_A, "acme-sa", "Acme", "acme-sa", "member", "active")),
        )
        val prodController = SessionController(
            deployment = Deployment(null, config, coreOrigin, null),
            backend = null,
            service = service,
            main = main,
            onMainThread = { true },
            workers = workers,
            fetchMember = { MeOutcome.Member(profile) },
            fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(snapshot) },
            requestResolveSenders = { _, _, _, senders ->
                prodResolveCalls += senders.toList()
                SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
            },
            requestListBlocks = { _, _, _, _ ->
                SafetyOutcome.Accepted(BlockedMembersPage(emptyList(), hasMore = false, nextCursor = null))
            },
        )
        prodController.onForeground()
        check(prodController.enter(service.signInAccepted(issuer), refreshFirst = false))
        while (workers.size > 0 || main.size > 0) {
            workers.drain()
            main.drain()
        }
        val syntheticConv = ChannelConversationController(
            ChannelConversationScope(
                ReportResolverFixture.ORG_A,
                ReportResolverFixture.CHANNEL_A,
                "general",
                "",
                ChannelKind.TEXT,
                ChannelRoomState.READY,
                false,
            ),
        )
        val prodBoundRef = java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>(
            PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "acme.kodera.test"),
                serverName = "acme.kodera.test",
                userId = ReportResolverFixture.OWN_USER_ID,
                deviceId = "KDR-ACME",
                accessToken = "acme-token",
                refreshToken = null,
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val activeConvDelegate = SessionController::class.java
            .getDeclaredField("activeConversation\$delegate")
            .apply { isAccessible = true }
            .get(prodController) as androidx.compose.runtime.MutableState<ChannelConversationController?>
        activeConvDelegate.value = syntheticConv
        boundSessionField.set(prodController, syntheticConv to prodBoundRef)

        val aliceMsg = MatrixTimelineMessage(
            key = "evt:alice",
            eventId = "\$evt-alice",
            transactionId = null,
            sender = ReportResolverFixture.ALICE,
            senderDisplayName = "Alice",
            body = "hi",
            originServerTs = 1_700_000_000_000L,
            deliveryStatus = MatrixDeliveryStatus.SENT,
        )
        prodController.prepareReportActions(aliceMsg)
        assertEquals(1, workers.size)
        // Clear only the bound AtomicReference before the worker runs (without touching cache.invalidated or main).
        prodBoundRef.set(null)
        workers.next()
        assertTrue(prodResolveCalls.isEmpty())
        main.drain()
        prodController.close()
    }
}
