package io.kodera.android.session

import io.kodera.android.client.*
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectMap
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.PendingDirectInvite
import org.junit.Assert.*
import org.junit.Test

class BlockedMembersSessionTests {
    private val alice = ReportResolverFixture.ALICE
    private val bob = ReportResolverFixture.BOB
    private val aliceMembership = ReportResolverFixture.ALICE_MEMBERSHIP
    private val bobMembership = ReportResolverFixture.BOB_MEMBERSHIP

    private fun record(membershipId: String, sender: String?) = BlockedMemberRecord(
        id = "77777777-2222-4333-8444-" + membershipId.takeLast(12),
        membershipId = membershipId,
        matrixUserId = sender,
        createdAt = "2026-01-05T10:00:00Z",
    )

    private fun page(vararg records: BlockedMemberRecord, next: String? = null): SafetyOutcome<BlockedMembersPage> =
        SafetyOutcome.Accepted(BlockedMembersPage(records.toList(), hasMore = next != null, nextCursor = next))

    private fun fixture(f: ReportResolverFixture = ReportResolverFixture()) = f.also {
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", alice, "from alice"),
            ReportResolverFixture.textEvent("\$evt-bob", bob, "from bob"),
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "mine"),
        )
        f.resolveHandler = { _, _, senders ->
            SafetyOutcome.Accepted(mapOf(alice to aliceMembership, bob to bobMembership).filterKeys { it in senders })
        }
    }

    private fun ReportResolverFixture.reloadBlocks() {
        requireNotNull(controller.blockedMembers).load()
        drainAll()
    }

    private fun ChannelConversationController.senders() = messages.map { it.sender }

    private fun ReportResolverFixture.blockAlice(conversation: ChannelConversationController) {
        blockHandler = { SafetyOutcome.Accepted(record(it, alice)) }
        requireNotNull(controller.blockAction(conversation.messages.first { it.sender == alice })).block()
        drainAll()
    }

    @Test fun listIsReadOnOrganisationSelectionAndHidesSendersInTimelineAndSearch() {
        val f = fixture()
        assertEquals(listOf(ReportResolverFixture.ORG_A to null), f.listBlocksCalls.distinct())
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }
        f.reloadBlocks()

        val conversation = f.openChannelA()
        assertEquals(listOf(bob, ReportResolverFixture.OWN_USER_ID), conversation.senders())
        assertEquals(
            listOf(bob, ReportResolverFixture.OWN_USER_ID),
            f.controller.cachedSearchMessages.getValue(conversation.scope.key).map { it.sender },
        )
    }

    @Test fun blockHidesAtOnceAndUnblockRestoresTheSameMessages() {
        val f = fixture()
        val conversation = f.openChannelA()
        val before = conversation.messages
        val aliceMessage = before.first { it.sender == alice }
        conversation.selectReplyTarget(aliceMessage)
        f.blockHandler = { SafetyOutcome.Accepted(record(it, alice)) }

        val action = requireNotNull(f.controller.blockAction(aliceMessage))
        action.block()
        action.block()
        assertTrue(action.isBlocking)
        assertEquals("One request for one intention", 1, f.workers.size)
        assertEquals("Hidden only once Core confirmed", before, conversation.messages)
        f.drainAll()

        assertTrue(action.isBlocked)
        val call = f.blockCalls.single()
        assertEquals(ReportResolverFixture.ORG_A to aliceMembership, call.first to call.second)
        assertFalse(alice in conversation.senders())
        assertNull(conversation.activeReplyTarget)

        // New messages of the same person stay hidden.
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = f.roomEventsByChannel.getValue(ReportResolverFixture.CHANNEL_A) +
            ReportResolverFixture.textEvent("\$evt-alice-2", alice, "again")
        conversation.refreshSync()
        f.drainAll()
        assertFalse(alice in conversation.senders())

        requireNotNull(f.controller.blockedMembers).unblock(aliceMembership)
        f.drainAll()
        assertEquals(listOf(ReportResolverFixture.ORG_A to aliceMembership), f.unblockCalls)
        assertEquals(2, conversation.senders().count { it == alice })
        assertEquals(2, f.controller.cachedSearchMessages.getValue(conversation.scope.key).count { it.sender == alice })
    }

    @Test fun ownAndUnverifiedSendersCannotBeBlocked() {
        val f = fixture()
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Accepted(mapOf(alice to aliceMembership)) }
        val conversation = f.openChannelA()
        assertNotNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))
        assertNull(f.controller.blockAction(conversation.messages.first { it.sender == bob }))
        assertNull(f.controller.blockAction(conversation.messages.first { it.sender == ReportResolverFixture.OWN_USER_ID }))
    }

    @Test fun recordWithoutMatrixIdentityHidesThroughTheResolvedSender() {
        val f = fixture()
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, null)) }
        f.reloadBlocks()
        val conversation = f.openChannelA()
        assertFalse(alice in conversation.senders())

        // The mapping outlives the conversation that taught it.
        f.controller.closeChannel()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_B] = listOf(ReportResolverFixture.textEvent("\$b", alice, "elsewhere"))
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        assertTrue(f.openChannelB().messages.isEmpty())

        requireNotNull(f.controller.blockedMembers).unblock(aliceMembership)
        f.drainAll()
        assertEquals(listOf(alice), requireNotNull(f.controller.activeConversation).senders())
    }

    @Test fun missingResourceOnAnOlderServerIsAnEmptyListAndOffersNoBlocking() {
        val f = fixture(ReportResolverFixture(listBlocksHandler = { _, _ -> SafetyOutcome.Refused(SafetyFailure.NotFound) }))
        val blocks = requireNotNull(f.controller.blockedMembers)
        assertTrue(blocks.hasLoaded)
        assertNull(blocks.loadFailure)
        assertTrue(blocks.members.isEmpty())
        val conversation = f.openChannelA()
        assertEquals(3, conversation.messages.size)
        assertNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))

        // The server was updated since.
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }
        f.reloadBlocks()
        assertTrue(blocks.isSupported)
        assertFalse(alice in conversation.senders())
    }

    @Test fun missingResourceAfterCoreConfirmedItIsAFailureEvenWithNobodyBlocked() {
        val f = fixture()
        val blocks = requireNotNull(f.controller.blockedMembers)
        assertTrue("The first list was read at sign-in", blocks.hasLoaded)
        f.listBlocksHandler = { _, _ -> SafetyOutcome.Refused(SafetyFailure.NotFound) }
        f.reloadBlocks()
        assertEquals(SafetyFailure.NotFound, blocks.loadFailure)
        assertTrue(blocks.isSupported)

        val conversation = f.openChannelA()
        f.blockAlice(conversation)
        f.reloadBlocks()
        assertEquals(SafetyFailure.NotFound, blocks.loadFailure)
        assertEquals(setOf(alice), blocks.hiddenSenders)
        assertFalse(alice in conversation.senders())
    }

    @Test fun aReadThatNoLongerNamesTheMatrixAccountKeepsTheSenderHidden() {
        val f = fixture()
        // Nothing but the record knows who Alice is.
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Forbidden) }
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }
        f.reloadBlocks()
        val conversation = f.openChannelA()
        val blocks = requireNotNull(f.controller.blockedMembers)
        assertFalse(alice in conversation.senders())

        f.listBlocksHandler = { _, cursor ->
            if (cursor == null) page(record(aliceMembership, null), next = "next")
                else SafetyOutcome.Refused(SafetyFailure.Unavailable)
        }
        f.reloadBlocks()
        assertEquals(SafetyFailure.Unavailable, blocks.loadFailure)
        assertEquals(alice, blocks.members.single().matrixUserId)
        assertEquals(setOf(alice), blocks.hiddenSenders)
        assertFalse(alice in conversation.senders())

        // A complete list still names the member, so the block stands.
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, null)) }
        f.reloadBlocks()
        assertNull(blocks.loadFailure)
        assertEquals(setOf(alice), blocks.hiddenSenders)

        // A newer account replaces the one known.
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, bob)) }
        f.reloadBlocks()
        assertEquals(setOf(bob), blocks.hiddenSenders)
    }

    @Test fun failedOrPartialReadsNeverUnhideAnyone() {
        val f = fixture()
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }
        f.reloadBlocks()
        val conversation = f.openChannelA()
        val blocks = requireNotNull(f.controller.blockedMembers)

        // The second page fails: Bob, on the first page, is added; Alice, not seen yet, stays.
        f.listBlocksHandler = { _, cursor ->
            if (cursor == null) page(record(bobMembership, bob), next = "next") else SafetyOutcome.Refused(SafetyFailure.Unavailable)
        }
        f.reloadBlocks()
        assertEquals(SafetyFailure.Unavailable, blocks.loadFailure)
        assertEquals(setOf(alice, bob), blocks.hiddenSenders)
        assertEquals(listOf(ReportResolverFixture.OWN_USER_ID), conversation.senders())

        for (failure in listOf(SafetyFailure.NotFound, SafetyFailure.Forbidden, SafetyFailure.ProtocolViolation)) {
            f.listBlocksHandler = { _, _ -> SafetyOutcome.Refused(failure) }
            f.reloadBlocks()
            assertEquals(failure.toString(), setOf(alice, bob), blocks.hiddenSenders)
        }

        // A server that goes round in circles never delivers a complete list.
        f.listBlocksHandler = { _, _ -> page(next = "same") }
        f.reloadBlocks()
        assertEquals(SafetyFailure.ProtocolViolation, blocks.loadFailure)
        assertEquals(setOf(alice, bob), blocks.hiddenSenders)

        // Only a complete list takes someone off.
        f.listBlocksHandler = { _, cursor ->
            if (cursor == null) page(next = "last") else page(record(bobMembership, bob))
        }
        f.reloadBlocks()
        assertEquals(setOf(bob), blocks.hiddenSenders)
        assertTrue(alice in conversation.senders())
    }

    @Test fun retryableFailureIsRetriedWhenAChannelOpens() {
        val f = fixture()
        f.listBlocksHandler = { _, _ -> SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        f.reloadBlocks()
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }
        assertFalse(alice in f.openChannelA().senders())
    }

    @Test fun aListReadBeforeABlockCannotUndoIt() {
        val f = fixture()
        val conversation = f.openChannelA()
        val action = requireNotNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))
        f.blockHandler = { SafetyOutcome.Accepted(record(it, alice)) }

        requireNotNull(f.controller.blockedMembers).load()
        action.block()
        f.workers.drain() // The list, still without Alice, is read; then the block is accepted.
        f.main.next() // Publishes the outdated list first.
        f.main.next() // Then the block.
        assertTrue(action.isBlocked)

        // The other order: the block is published while an older list is still on its way.
        requireNotNull(f.controller.blockedMembers).unblock(aliceMembership)
        f.drainAll()
        val pendingList = mutableListOf(page(), page(record(aliceMembership, alice)))
        f.listBlocksHandler = { _, _ -> pendingList.removeAt(0) }
        action.block()
        requireNotNull(f.controller.blockedMembers).load()
        f.drainAll()
        assertTrue("The outdated list was dropped and read again", pendingList.isEmpty())
        assertTrue(action.isBlocked)
        assertFalse(alice in conversation.senders())
    }

    @Test fun ambiguousBlockKeepsItsKeyAndATerminalRefusalDoesNot() {
        val f = fixture()
        val conversation = f.openChannelA()
        val action = requireNotNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))
        f.blockHandler = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        action.block(); f.drainAll()
        assertEquals(SafetyFailure.Unavailable, action.failure)
        assertTrue(alice in conversation.senders())

        f.blockHandler = { SafetyOutcome.Refused(SafetyFailure.Rejected) }
        action.block(); f.drainAll()
        assertEquals(SafetyFailure.Rejected, action.failure)

        f.blockHandler = { error("decoder") }
        action.block(); f.drainAll()
        assertEquals(SafetyFailure.ProtocolViolation, action.failure)

        val keys = f.blockCalls.map { it.third }
        assertEquals("Same intention, same key", keys[0], keys[1])
        assertNotEquals("A refused intention is over", keys[1], keys[2])
        keys.forEach { assertTrue(io.kodera.android.domain.TrustPolicy.canonicalNonNilUUID(it)) }
    }

    @Test fun failedUnblockKeepsThePersonHiddenAndAMissingBlockCountsAsDone() {
        val f = fixture()
        val conversation = f.openChannelA()
        f.blockAlice(conversation)
        val blocks = requireNotNull(f.controller.blockedMembers)
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, alice)) }

        f.unblockHandler = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        blocks.unblock(aliceMembership); f.drainAll()
        assertEquals(SafetyFailure.Unavailable, blocks.failure(aliceMembership))
        assertFalse(alice in conversation.senders())

        f.unblockHandler = { SafetyOutcome.Refused(SafetyFailure.NotFound) }
        blocks.unblock(aliceMembership); f.drainAll()
        assertNull(blocks.failure(aliceMembership))
        assertTrue(blocks.members.isEmpty())
        assertTrue(alice in conversation.senders())
    }

    @Test fun aBlockWhoseAnswerWasLostIsConfirmedByTheListAndItsKeyIsRetired() {
        val f = fixture()
        val conversation = f.openChannelA()
        val action = requireNotNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))
        // Core blocked Alice, but its answer never arrived; the record does not name her account.
        f.blockHandler = { SafetyOutcome.Refused(SafetyFailure.Transport(TransportFailure.TIMEOUT)) }
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, null)) }
        action.block(); f.drainAll()
        assertTrue(action.isBlocked)
        assertNull(action.failure)
        assertFalse(alice in conversation.senders())

        val blocks = requireNotNull(f.controller.blockedMembers)
        blocks.unblock(aliceMembership); f.drainAll()
        assertTrue(alice in conversation.senders())
        f.blockHandler = { SafetyOutcome.Accepted(record(it, alice)) }
        action.block(); f.drainAll()
        assertTrue(action.isBlocked)
        assertNotEquals("A confirmed intention is over", f.blockCalls[0].third, f.blockCalls[1].third)
    }

    @Test fun anUnblockWhoseAnswerWasLostIsConfirmedByTheList() {
        val f = fixture()
        val conversation = f.openChannelA()
        f.blockAlice(conversation)
        val blocks = requireNotNull(f.controller.blockedMembers)
        f.unblockHandler = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        f.listBlocksHandler = { _, _ -> page() }
        blocks.unblock(aliceMembership); f.drainAll()
        assertNull(blocks.failure(aliceMembership))
        assertTrue(blocks.members.isEmpty())
        assertTrue(alice in conversation.senders())
    }

    @Test fun aLostAnswerSupersedesTheListAlreadyOnItsWay() {
        val f = fixture()
        val conversation = f.openChannelA()
        val action = requireNotNull(f.controller.blockAction(conversation.messages.first { it.sender == alice }))
        f.blockHandler = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        val answers = mutableListOf(page(), page(record(aliceMembership, alice)))
        f.listBlocksHandler = { _, _ -> answers.removeAt(0) }
        action.block()
        requireNotNull(f.controller.blockedMembers).load()
        f.workers.drain() // The block fails and the list, read too early, is empty.
        f.drainAll()
        assertTrue("Read again after the failure", answers.isEmpty())
        assertTrue(action.isBlocked)
        assertNull(action.failure)
        assertFalse(alice in conversation.senders())
    }

    @Test fun closingTellsTheObserverThatNobodyIsHidden() {
        val f = ReportResolverFixture()
        val told = mutableListOf<Set<String>>()
        val blocks = BlockedMembersController(
            owner = requireNotNull(f.controller.blockedMembers).owner,
            organisationId = ReportResolverFixture.ORG_A,
            mainExecutor = { it.run() },
            workerExecutor = { it.run() },
            clientProvider = { error("unused") },
            isCurrent = { false },
            requestList = { _, _, _, _ -> error("unused") },
            requestBlock = { _, _, _ -> error("unused") },
            requestUnblock = { _, _ -> error("unused") },
            onHiddenSendersChanged = { told += it },
        )
        blocks.close()
        blocks.close()
        assertEquals(listOf(emptySet<String>()), told)
    }

    @Test fun signOutWipesEverythingAndDropsLateAnswers() {
        val f = fixture()
        val conversation = f.openChannelA()
        f.blockAlice(conversation)
        val blocks = requireNotNull(f.controller.blockedMembers)
        f.listBlocksHandler = { _, _ -> page(record(bobMembership, bob)) }
        blocks.load()
        f.workers.drain() // The answer is on its way to the main thread when the person signs out.
        f.controller.signOut()
        assertNull(f.controller.blockedMembers)
        f.drainAll()
        assertTrue(blocks.isClosed)
        assertTrue(blocks.members.isEmpty())
        assertTrue(blocks.hiddenSenders.isEmpty())
        assertNull(f.controller.blockedMembers)
        assertTrue(f.controller.cachedSearchMessages.isEmpty())
    }

    @Test fun organisationSwitchStartsFromAnEmptyListOfItsOwn() {
        val f = fixture()
        f.blockAlice(f.openChannelA())
        val first = requireNotNull(f.controller.blockedMembers)
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_ORG_B] = listOf(ReportResolverFixture.textEvent("\$b", alice, "other workspace"))
        val inOrgB = f.openOrgBChannel()
        val second = requireNotNull(f.controller.blockedMembers)
        assertNotSame(first, second)
        assertTrue(first.isClosed)
        assertTrue(first.members.isEmpty())
        assertEquals(ReportResolverFixture.ORG_B, second.organisationId)
        assertEquals(ReportResolverFixture.ORG_B, f.listBlocksCalls.last().first)
        assertEquals(listOf(alice), inOrgB.senders())
    }

    @Test fun closingTheControllerWipesTheList() {
        val f = fixture()
        f.blockAlice(f.openChannelA())
        val blocks = requireNotNull(f.controller.blockedMembers)
        f.controller.close()
        assertTrue(blocks.isClosed)
        assertTrue(blocks.members.isEmpty())
        assertNull(f.controller.blockedMembers)
    }

    @Test fun directMessagesHidePreviewsAndInvitationsAndRestoreThem() {
        val direct = DirectSummary("!one:acme.kodera.test", listOf(alice), "Alice", unread = 3, lastPreview = "secret")
        val group = DirectSummary("!group:acme.kodera.test", listOf(alice, bob), "Alice, Bob", unread = 2, lastPreview = "group words")
        val other = DirectSummary("!two:acme.kodera.test", listOf(bob), "Bob", unread = 1, lastPreview = "hello")
        val invite = PendingDirectInvite("!invite:acme.kodera.test", alice)
        val controller = DirectMessagesController(ReportResolverFixture.ORG_A, transportProvider = { null })
        controller.seedForTest(listOf(direct, group, other), listOf(invite))

        controller.hideSenders(setOf(alice))
        assertEquals(
            listOf(direct.copy(unread = 0, lastPreview = null), group.copy(lastPreview = null), other),
            controller.directs,
        )
        assertTrue(controller.pendingInvites.isEmpty())

        controller.hideSenders(emptySet())
        assertEquals(listOf(direct, group, other), controller.directs)
        assertEquals(listOf(invite), controller.pendingInvites)
        controller.close()
    }

    @Test fun directMessagesRecordHiddenSendersEvenWhileInactive() {
        val fence = SessionFence()
        val controller = DirectMessagesController(ReportResolverFixture.ORG_A, transportProvider = { null }, fence = fence)
        val direct = DirectSummary("!one:acme.kodera.test", listOf(alice), "Alice", unread = 3, lastPreview = "secret")
        controller.seedForTest(listOf(direct))
        fence.invalidate()
        assertFalse(controller.isActive)
        controller.hideSenders(setOf(alice))
        assertEquals(listOf(direct.copy(unread = 0, lastPreview = null)), controller.directs)
    }

    @Test fun aGroupPreviewWrittenByABlockedPersonItsPeersDoNotNameIsHidden() {
        // An accepted group invitation: `m.direct` knows only Bob, who sent it.
        val carol = "@carol:acme.kodera.test"
        val byAlice = DirectSummary(
            "!group:acme.kodera.test", listOf(bob), "Bob", unread = 2, lastPreview = "secret", lastPreviewSender = alice,
        )
        val byCarol = DirectSummary(
            "!other:acme.kodera.test", listOf(bob), "Bob", unread = 1, lastPreview = "hello", lastPreviewSender = carol,
        )
        val controller = DirectMessagesController(ReportResolverFixture.ORG_A, transportProvider = { null })
        controller.seedForTest(listOf(byAlice, byCarol))

        controller.hideSenders(setOf(alice))
        assertEquals(listOf(byAlice.copy(lastPreview = null, lastPreviewSender = null), byCarol), controller.directs)

        controller.hideSenders(emptySet())
        assertEquals(listOf(byAlice, byCarol), controller.directs)
        controller.close()
    }

    /** A homeserver that settles what a sync answers when the sync arrives, however late the answer is read. */
    private class DirectsHomeserver(
        override val ownUserId: String,
        var direct: DirectMap,
        var invites: List<PendingDirectInvite>,
    ) : ChannelConversationTransport {
        val syncedSince = mutableListOf<String?>()

        /** Runs once, between a sync's answer and its reading. */
        var beforeAnswerIsRead: (() -> Unit)? = null

        override fun syncDirectOverview(
            since: String?,
            existingDirectMap: DirectMap,
            syncFence: SessionFence?,
            onEncryptedRoomsObserved: ((Set<String>) -> Unit)?,
        ): MatrixDirectSyncSnapshot {
            syncedSince += since
            val answer = MatrixDirectSyncSnapshot(
                nextBatch = "s${syncedSince.size}",
                directMap = direct,
                pendingInvites = invites,
                joinedDirects = DirectConversations.directRooms(direct).map { (room, peers) -> DirectSummary(room, peers, room) },
            )
            val interruption = beforeAnswerIsRead
            beforeAnswerIsRead = null
            interruption?.invoke()
            return answer
        }

        override fun joinRoom(roomId: String) = leaveRoom(roomId)
        override fun leaveRoom(roomId: String) {
            invites = invites.filterNot { it.roomId == roomId }
        }
        override fun getDirectAccountData(): DirectMap = direct
        override fun setDirectAccountData(map: DirectMap) {
            direct = map
        }
        override fun createDirectRoom(inviteUserIds: List<String>) = "!created:acme.kodera.test"

        override fun bootstrapRoom(organisationId: String, channelId: String) = error("unused")
        override fun syncRoom(roomId: String, since: String?) = error("unused")
        override fun backfillRoomMessages(roomId: String, fromToken: String, limit: Int) = error("unused")
        override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>) = error("unused")
        override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) = error("unused")
        override fun redactEvent(roomId: String, transactionId: String, targetEventId: String) = error("unused")
        override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) = error("unused")
        override fun uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload) = error("unused")
    }

    /** [change] succeeds while a refresh begun before it is still on its way; the refresh then lands. */
    private fun assertAnOlderRefreshCannotUndo(
        directs: Set<String>,
        invites: Set<String>,
        change: DirectMessagesController.(PendingDirectInvite) -> Unit,
    ) {
        val invite = PendingDirectInvite("!invite:acme.kodera.test", bob)
        val server = DirectsHomeserver(
            ReportResolverFixture.OWN_USER_ID,
            direct = mapOf(alice to listOf("!known:acme.kodera.test")),
            invites = listOf(invite),
        )
        val workers = SafetyTaskQueue()
        val main = SafetyTaskQueue()
        val controller = DirectMessagesController(
            ReportResolverFixture.ORG_A, transportProvider = { server }, mainExecutor = main, workerExecutor = workers,
        )
        fun drainAll() {
            while (workers.size > 0 || main.size > 0) {
                workers.drain()
                main.drain()
            }
        }
        fun assertShown(moment: String, rooms: Set<String>, pending: Set<String>) {
            assertEquals(moment, rooms, controller.directs.mapTo(HashSet()) { it.roomId })
            assertEquals(moment, pending, controller.pendingInvites.mapTo(HashSet()) { it.roomId })
        }

        controller.refresh()
        drainAll()
        assertShown("first read", setOf("!known:acme.kodera.test"), setOf(invite.roomId))

        server.beforeAnswerIsRead = {
            controller.change(invite)
            workers.next()
            main.next()
            assertFalse(controller.isMutating)
            assertShown("changed", directs, invites)
        }
        controller.refresh()
        workers.next()
        main.next()
        assertShown("the older refresh landed", directs, invites)
        assertTrue("What it said is read again", controller.isLoading)
        drainAll()
        assertShown("read again", directs, invites)
        assertFalse(controller.isLoading)
        assertNull(controller.errorRes)
        assertEquals("From where the dropped answer began", listOf(null, "s1", "s1"), server.syncedSince)
        controller.close()
    }

    @Test fun anOlderRefreshCannotUndoAnAcceptedInvitation() = assertAnOlderRefreshCannotUndo(
        directs = setOf("!known:acme.kodera.test", "!invite:acme.kodera.test"),
        invites = emptySet(),
    ) { acceptInvite(it) }

    @Test fun anOlderRefreshCannotBringBackADeclinedInvitation() = assertAnOlderRefreshCannotUndo(
        directs = setOf("!known:acme.kodera.test"),
        invites = emptySet(),
    ) { declineInvite(it) }

    @Test fun anOlderRefreshCannotDropAConversationJustCreated() = assertAnOlderRefreshCannotUndo(
        directs = setOf("!known:acme.kodera.test", "!created:acme.kodera.test"),
        invites = setOf("!invite:acme.kodera.test"),
    ) { startConversation(listOf("@carol:acme.kodera.test")) {} }

    @Test fun someoneBlockedWhoOnlyReactedIsResolvedAndTheirReactionRemoved() {
        val f = fixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-bob", bob, "from bob"),
            ReportResolverFixture.textEvent("\$evt-self", ReportResolverFixture.OWN_USER_ID, "mine"),
            reaction("\$r1", alice, "\$evt-self", "👍"),
            reaction("\$r2", alice, "\$evt-bob", "🎉"),
            reaction("\$r3", bob, "\$evt-self", "👍"),
            reaction("\$r4", ReportResolverFixture.OWN_USER_ID, "\$evt-bob", "🎉"),
            reaction("\$r5", "not-a-matrix-id", "\$evt-bob", "👀"),
        )
        f.listBlocksHandler = { _, _ -> page(record(aliceMembership, null)) }
        f.reloadBlocks()
        assertTrue(requireNotNull(f.controller.blockedMembers).hiddenSenders.isEmpty())

        val conversation = f.openChannelA()
        assertEquals("Each asked about once, never oneself", listOf(listOf(bob, alice)), f.resolveCalls.map { it.third })
        assertEquals(setOf(alice), requireNotNull(f.controller.blockedMembers).hiddenSenders)
        fun reactors(id: String) = conversation.messages.first { it.eventId == id }.reactions.associate { it.key to it.senders }
        assertEquals(mapOf("👍" to setOf(bob)), reactors("\$evt-self"))
        assertEquals(
            mapOf("🎉" to setOf(ReportResolverFixture.OWN_USER_ID), "👀" to setOf("not-a-matrix-id")),
            reactors("\$evt-bob"),
        )
    }

    private fun reaction(id: String, sender: String, target: String, key: String) = MatrixRawTimelineEvent(
        type = "m.reaction", eventId = id, sender = sender, originServerTs = 1_700_000_000_001L,
        relationType = "m.annotation", relatesToEventId = target, reactionKey = key,
    )

    @Test fun reactionsOfHiddenSendersAreLeftOutOfVisibleMessages() {
        val f = fixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = f.roomEventsByChannel.getValue(ReportResolverFixture.CHANNEL_A) +
            listOf(
                reaction("\$r1", alice, "\$evt-bob", "👍"),
                reaction("\$r2", ReportResolverFixture.OWN_USER_ID, "\$evt-bob", "👍"),
                reaction("\$r3", alice, "\$evt-bob", "🎉"),
                reaction("\$r4", alice, "\$evt-self", "👀"),
            )
        val conversation = f.openChannelA()
        fun counts(id: String) = conversation.messages.first { it.eventId == id }.reactions.associate { it.key to it.count }
        assertEquals(mapOf("👍" to 2, "🎉" to 1), counts("\$evt-bob"))

        f.blockAlice(conversation)
        assertEquals(mapOf("👍" to 1), counts("\$evt-bob"))
        assertTrue(conversation.messages.first { it.eventId == "\$evt-bob" }.reactions.single().isSelectedByMe)
        assertTrue(counts("\$evt-self").isEmpty())

        requireNotNull(f.controller.blockedMembers).unblock(aliceMembership); f.drainAll()
        assertEquals(mapOf("👍" to 2, "🎉" to 1), counts("\$evt-bob"))
        assertEquals(mapOf("👀" to 1), counts("\$evt-self"))
    }

    @Test fun repliesLoseTheQuoteOfAHiddenMessageOnly() {
        fun message(id: String, sender: String, preview: MatrixReplyPreview? = null) = MatrixTimelineMessage(
            key = id, eventId = id, transactionId = null, sender = sender, senderDisplayName = sender, body = id,
            originServerTs = 1L, deliveryStatus = MatrixDeliveryStatus.SENT, replyToEventId = preview?.eventId, replyPreview = preview,
        )
        val quoted = message("\$1", alice)
        val reply = message("\$2", bob, MatrixReplyPreview("\$1", "Alice", "hidden words"))
        val elsewhere = message("\$3", bob, MatrixReplyPreview("\$2", "Bob", "kept"))
        val timeline = listOf(quoted, reply, elsewhere)
        assertEquals(listOf(reply.copy(replyPreview = null), elsewhere), timeline.withoutSenders(setOf(alice)))
        assertSame(timeline, timeline.withoutSenders(emptySet()))
        assertSame(timeline, timeline.withoutSenders(setOf("@nobody:acme.kodera.test")))
        assertTrue(timeline.withoutSenders(setOf(alice, bob)).isEmpty())
        assertEquals(listOf(quoted), timeline.withoutSenders(setOf(alice, bob), ownUserId = alice))
    }
}
