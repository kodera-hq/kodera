import Foundation
import XCTest
import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// Blocking inside `AppSessionModel` and everything that shows messages. Kept out of `AppSessionModelTests`, whose
/// method list is closed by `scripts/ci/validate-app-session-results.py`.
@MainActor
final class BlockedMembersAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelId = "33333333-3333-4333-8333-333333333333"
    private let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private let issuer = "https://auth.kodera.test/realms/atelier"
    private let alice = "@alice:atelier.kodera.test"
    private let bob = "@bob:atelier.kodera.test"
    private let aliceMember = UUID(uuidString: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")!
    private let bobMember = UUID(uuidString: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")!
    private let key = UUID(uuidString: "cccccccc-cccc-4ccc-8ccc-cccccccccccc")!

    private var ownUserId: String { "@\(subject):atelier.kodera.test" }
    private var organisationId: UUID { UUID(uuidString: orgId)! }

    private struct Harness {
        let model: AppSessionModel
        let server: BlocksServer
        let channel: WorkspaceChannel
        let defaults: UserDefaults
    }

    override func tearDown() {
        BlocksProtocol.install(nil)
        super.tearDown()
    }

    private func signedIn(configure: (BlocksServer) -> Void = { _ in }) async throws -> Harness {
        let server = BlocksServer(organisationId: orgId, channelId: channelId, subject: subject)
        server.setMembers([alice: aliceMember, bob: bobMember])
        configure(server)
        BlocksProtocol.install(server)

        let suite = "io.kodera.tests.blocked-members.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
        let configuration = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        let store = InMemoryTokenStore()
        let service = KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: store,
                                          backend: BlocksAuthBackend(subject: subject))
        let model = AppSessionModel(
            configuration: configuration,
            service: service,
            store: store,
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens,
                                  protocolClass: BlocksProtocol.self, timeout: 5)
            },
            sessionVault: KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore()),
            matrixProtocolClass: BlocksProtocol.self,
            matrixSessionExchange: MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                                                               sleep: { _ in }, unit: { 0 })
        )
        addTeardownBlock { [model] in await model.stopForTeardown() }
        model.setForeground(true)
        await model.start()
        let channel = try await enter(model)
        return Harness(model: model, server: server, channel: channel, defaults: defaults)
    }

    /// Signs in and waits for the workspace, its messages and the first read of the block list.
    private func enter(_ model: AppSessionModel) async throws -> WorkspaceChannel {
        model.signIn(issuer: issuer)
        await model.signInTask?.value
        try await until("the workspace and its blocks are loaded (messages \(model.workspaceMessages), "
            + "blocks \(model.blockedMembersController.loadState))") {
            guard case .loaded = model.workspace, model.workspaceMessages == .synced else { return false }
            switch model.blockedMembersController.loadState {
            case .loaded, .failed: return true
            case .idle, .loading: return false
            }
        }
        guard case let .loaded(snapshot) = model.workspace else { throw CancellationError() }
        return try XCTUnwrap(snapshot.categories.first?.channels.first)
    }

    private func until(_ what: @autoclosure () -> String, timeout: TimeInterval = 5,
                       _ condition: () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() {
            guard Date() < deadline else {
                XCTFail("timed out: \(what())")
                throw CancellationError()
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    private func message(_ id: String, from sender: String, _ body: String, ts: Int64,
                         replyTo: String? = nil) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(type: "m.room.message", eventId: id, sender: sender, originServerTs: ts,
                               msgtype: "m.text", body: body, replyToEventId: replyTo)
    }

    private var timeline: [MatrixRawTimelineEvent] {
        [message("$1", from: alice, "First from Alice", ts: 100),
         message("$2", from: bob, "Answer to Alice", ts: 200, replyTo: "$1"),
         message("$3", from: ownUserId, "Mine", ts: 300),
         message("$4", from: alice, "Second from Alice", ts: 400)]
    }

    private func openChannel(_ harness: Harness) async throws -> ChannelConversationModel {
        harness.model.openChannel(harness.channel, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loaded = await conversation.bootstrap()
        XCTAssertTrue(loaded)
        conversation.ingestExternalEvents(timeline)
        return conversation
    }

    private func bodies(_ conversation: ChannelConversationModel) -> [String] { conversation.messages.map(\.body) }

    private let everything = ["First from Alice", "Answer to Alice", "Mine", "Second from Alice"]
    private let withoutAlice = ["Answer to Alice", "Mine"]

    private func searchHits(_ harness: Harness, _ query: String) -> [String] {
        harness.model.workspaceSearchCache.search(
            organisationId: orgId, query: query, boundary: harness.model.confidentialBoundaryTracker,
            channels: [harness.channel], directs: [], isChannelConfidential: { _ in false }
        ).messages.map(\.message.body)
    }

    // MARK: Hiding and showing

    func testBlockingFromAMessageHidesTheSenderAtOnceAndUnblockingBringsThemBack() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        XCTAssertEqual(bodies(conversation), everything)
        XCTAssertEqual(searchHits(harness, "alice").count, 3)
        let searchRevision = harness.model.searchInvalidationRevision
        let first = try XCTUnwrap(conversation.messages.first)
        try await until("the sender is verified") { harness.model.blockSubmission(for: first) != nil }
        conversation.selectReplyTarget(first)

        let submit = try XCTUnwrap(harness.model.blockSubmission(for: first))
        let result = await submit(key)
        guard case let .success(record) = result else { return XCTFail("\(result)") }
        XCTAssertEqual(record.membershipId, aliceMember)
        XCTAssertEqual(harness.model.blockedMembers, [record])
        XCTAssertEqual(harness.server.blockKeys, [key.uuidString.lowercased()])
        // No reload in between: the open conversation, its quotes, its reply target and both searches follow.
        XCTAssertEqual(bodies(conversation), withoutAlice)
        XCTAssertNil(conversation.messages.first?.replyPreview, "a quote would still show the hidden text")
        XCTAssertNil(conversation.activeReplyTarget)
        XCTAssertTrue(conversation.searchLoadedMessages(query: "second").matches.isEmpty)
        XCTAssertEqual(searchHits(harness, "alice"), ["Answer to Alice"])
        XCTAssertGreaterThan(harness.model.searchInvalidationRevision, searchRevision, "an open search starts over")
        // What arrives later is hidden too.
        conversation.ingestExternalEvents([message("$5", from: alice, "Third from Alice", ts: 500)])
        XCTAssertEqual(bodies(conversation), withoutAlice)

        let unblocked = await harness.model.unblockUser(membershipId: aliceMember)
        guard case .success = unblocked else { return XCTFail("\(unblocked)") }
        XCTAssertTrue(harness.model.blockedMembers.isEmpty)
        XCTAssertEqual(bodies(conversation), everything + ["Third from Alice"])
        XCTAssertEqual(conversation.messages[1].replyPreview?.bodyExcerpt, "First from Alice")
        XCTAssertEqual(searchHits(harness, "third"), ["Third from Alice"])
    }

    func testABlockWithoutAUserIdIsMatchedThroughTheVerifiedMembership() async throws {
        let harness = try await signedIn { $0.setGivesUserIds(false) }
        let conversation = try await openChannel(harness)
        let first = try XCTUnwrap(conversation.messages.first)
        try await until("the sender is verified") { harness.model.blockSubmission(for: first) != nil }

        // The settings path knows only the membership; the resolved senders make the link.
        let result = await harness.model.blockUser(membershipId: aliceMember, idempotencyKey: key)
        guard case let .success(record) = result else { return XCTFail("\(result)") }
        XCTAssertNil(record.matrixUserId)
        XCTAssertEqual(bodies(conversation), withoutAlice)

        // The link outlives the conversation it was made in: the next one never shows the sender.
        harness.model.closeChannel()
        harness.server.setResolveStatus(503)
        let reopened = try await openChannel(harness)
        XCTAssertEqual(bodies(reopened), withoutAlice)

        let unblocked = await harness.model.unblockUser(membershipId: aliceMember)
        guard case .success = unblocked else { return XCTFail("\(unblocked)") }
        XCTAssertEqual(bodies(reopened), everything)
    }

    func testAListedBlockWithoutAUserIdHidesTheSenderOnceVerified() async throws {
        let harness = try await signedIn { [aliceMember] server in
            server.setGivesUserIds(false)
            server.setBlocked([aliceMember])
        }
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])
        let conversation = try await openChannel(harness)
        try await until("the verified sender is hidden") { bodies(conversation) == withoutAlice }
    }

    func testTheListIsReadPageByPageBeforeAnyChannelOpens() async throws {
        let harness = try await signedIn { [aliceMember, bobMember] server in
            server.setBlocked([bobMember, aliceMember])
            server.setPageSize(1)
        }
        XCTAssertEqual(harness.model.blockedMembersController.loadState, .loaded)
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [bobMember, aliceMember])
        XCTAssertEqual(harness.server.listCalls, 2)
        let conversation = try await openChannel(harness)
        XCTAssertEqual(bodies(conversation), ["Mine"])
    }

    func testTheMembersOwnMessagesAreNeverHidden() {
        let own = MatrixTimelineMessage(key: "1", eventId: "$1", transactionId: nil, sender: ownUserId,
                                        senderDisplayName: "Me", body: "Mine", originServerTs: 1, deliveryStatus: .sent)
        XCTAssertEqual(ChannelConversationModel.visibleMessages([own], blockedSenders: [ownUserId], ownUserId: ownUserId),
                       [own])
    }

    func testDirectConversationPreviewsFollowTheBlocks() {
        let controller = DirectMessagesController()
        let room = "!direct:atelier.kodera.test"
        controller.setBlockedSenders([alice])
        controller.applySyncSnapshotForTesting(
            organisationId: orgId, directMap: [alice: [room]],
            roomSnapshots: [room: MatrixDirectRoomSnapshot(roomId: room, unreadCount: 1, lastMessageBody: "Hello",
                                                           lastMessageSender: alice, lastMessageTimestampMs: 1)],
            pendingInvites: [], ownUserId: ownUserId)
        XCTAssertEqual(controller.summaries.map(\.roomId), [room])
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt)
        controller.setBlockedSenders([])
        XCTAssertEqual(controller.summaries.first?.lastMessageExcerpt, "Hello")
        controller.setBlockedSenders([bob])
        XCTAssertEqual(controller.summaries.first?.lastMessageExcerpt, "Hello")
        controller.setBlockedSenders([alice])
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt)
    }

    func testADirectPreviewOfAReplyNeverRepeatsTheQuotedSender() {
        let room = "!direct:atelier.kodera.test"
        for (body, expected) in [
            ("> <\(alice)> Hidden text\n> second hidden line\n\nMy answer", "My answer" as String?),
            ("> <\(alice)> Hidden text", nil),
            ("* > <\(alice)> Hidden text\n> second hidden line\n\nMy edited answer", "My edited answer"),
            ("* > <\(alice)> Hidden text", nil),
            ("Plain > text", "Plain > text")
        ] {
            let controller = DirectMessagesController()
            controller.setBlockedSenders([alice])
            controller.applySyncSnapshotForTesting(
                organisationId: orgId, directMap: [bob: [room]],
                roomSnapshots: [room: MatrixDirectRoomSnapshot(roomId: room, lastMessageBody: body,
                                                               lastMessageSender: bob, lastMessageTimestampMs: 1)],
                pendingInvites: [], ownUserId: ownUserId)
            XCTAssertEqual(controller.summaries.map(\.roomId), [room])
            XCTAssertEqual(controller.summaries.first?.lastMessageExcerpt, expected, body)
        }
    }

    func testAPartialDirectUpdateNeverShowsTheBlockedSendersTextUnderAnotherSender() {
        let room = "!direct:atelier.kodera.test"
        let controller = DirectMessagesController()
        func update(_ snapshot: MatrixDirectRoomSnapshot) {
            controller.applyIncrementalDirectUpdate(organisationId: orgId, ownUserId: ownUserId, updatedDirectMap: nil,
                                                    newPendingInvites: [], leftRoomIds: [], joinedRooms: [room: snapshot])
        }
        controller.setBlockedSenders([alice])
        controller.applySyncSnapshotForTesting(
            organisationId: orgId, directMap: [alice: [room]],
            roomSnapshots: [room: MatrixDirectRoomSnapshot(roomId: room, lastMessageBody: "Hidden text",
                                                           lastMessageSender: alice, lastMessageTimestampMs: 1)],
            pendingInvites: [], ownUserId: ownUserId)
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt)

        // No message in the update: the known one stays, and stays hidden.
        update(MatrixDirectRoomSnapshot(roomId: room, unreadCount: 2))
        XCTAssertEqual(controller.summaries.first?.unread, 2)
        XCTAssertEqual(controller.summaries.first?.lastMessageTimestampMs, 1)
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt)
        controller.setBlockedSenders([])
        XCTAssertEqual(controller.summaries.first?.lastMessageExcerpt, "Hidden text")
        controller.setBlockedSenders([alice])

        // A message without text from somebody else replaces it whole.
        update(MatrixDirectRoomSnapshot(roomId: room, lastMessageSender: bob, lastMessageTimestampMs: 2))
        XCTAssertEqual(controller.summaries.first?.lastMessageTimestampMs, 2)
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt)
        controller.setBlockedSenders([])
        XCTAssertNil(controller.summaries.first?.lastMessageExcerpt, "the text is gone, not only hidden")

        controller.setBlockedSenders([alice])
        update(MatrixDirectRoomSnapshot(roomId: room, lastMessageBody: "From Bob", lastMessageSender: bob,
                                        lastMessageTimestampMs: 3))
        XCTAssertEqual(controller.summaries.first?.lastMessageExcerpt, "From Bob")
    }

    func testAnEditedReplyNeverRepeatsTheQuotedSenderInTheConversation() async throws {
        let harness = try await signedIn { [aliceMember] in $0.setBlocked([aliceMember]) }
        let conversation = try await openChannel(harness)
        XCTAssertEqual(bodies(conversation), withoutAlice)
        conversation.ingestExternalEvents([MatrixRawTimelineEvent(
            type: "m.room.message", eventId: "$edit", sender: bob, originServerTs: 500, msgtype: "m.text",
            body: "* > <\(alice)> First from Alice\n\nEdited answer", relationType: "m.replace", relatesToEventId: "$2")])
        XCTAssertEqual(bodies(conversation), ["Edited answer", "Mine"])
        XCTAssertTrue(searchHits(harness, "first from").isEmpty)
    }

    func testUnnamedMembersWhoJoinedTogetherHaveDistinctLabels() throws {
        // Two UUIDv7 of the same millisecond: only the random end differs.
        let first = try XCTUnwrap(UUID(uuidString: "01977F3A-5B6C-7D8E-9F01-23456789AB01"))
        let second = try XCTUnwrap(UUID(uuidString: "01977F3A-5B6C-7A1B-8C2D-3E4F5A6B7C8D"))
        XCTAssertTrue(BlockedUsersSheet.unnamedLabel(for: first).hasSuffix(" (6789ab01)"))
        XCTAssertTrue(BlockedUsersSheet.unnamedLabel(for: second).hasSuffix(" (5a6b7c8d)"))
    }

    // MARK: Refusals and repeats

    func testARefusedOrUnansweredBlockChangesNothing() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        for (status, expected) in [(403, CoreSafetyError.forbidden), (404, .notFound), (422, .rejected),
                                   (503, .unavailable)] {
            harness.server.setBlockStatus(status)
            let result = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
            XCTAssertEqual(result, .failure(expected))
            XCTAssertTrue(harness.model.blockedMembers.isEmpty)
            XCTAssertEqual(bodies(conversation), everything)
        }
        // An answer about somebody else confirms nothing.
        harness.server.setBlockStatus(201)
        harness.server.setAnswersAbout(bobMember)
        let mismatch = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        XCTAssertEqual(mismatch, .failure(.protocolViolation))
        XCTAssertEqual(bodies(conversation), everything)
        guard case .signedIn = harness.model.phase else { return XCTFail("a refusal never ends the session") }
    }

    func testBlockingTwiceKeepsOneRecordAndAFailedUnblockKeepsTheMemberHidden() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        for _ in 0..<2 {
            let result = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
            guard case .success = result else { return XCTFail("\(result)") }
        }
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])

        harness.server.setUnblockStatus(503)
        let failed = await harness.model.unblockUser(membershipId: aliceMember)
        guard case .failure(.unavailable) = failed else { return XCTFail("\(failed)") }
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])
        XCTAssertEqual(bodies(conversation), withoutAlice)

        // The lost answer has the list read again; it still names the member.
        await harness.model.blockedMembersController.loadTask?.value
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])

        // Already unblocked elsewhere: the server says so, and the messages come back.
        harness.server.setBlocked([])
        harness.server.setUnblockStatus(404)
        let gone = await harness.model.unblockUser(membershipId: aliceMember)
        guard case .success = gone else { return XCTFail("\(gone)") }
        XCTAssertEqual(bodies(conversation), everything)
        let again = await harness.model.unblockUser(membershipId: aliceMember)
        guard case .failure(.notFound) = again else { return XCTFail("\(again)") }
    }

    func testBlockingIsOfferedOnlyForAnotherVerifiedMember() async throws {
        let harness = try await signedIn { [alice, aliceMember] in $0.setMembers([alice: aliceMember]) }
        let conversation = try await openChannel(harness)
        let byId = Dictionary(uniqueKeysWithValues: conversation.messages.compactMap { item in
            item.eventId.map { ($0, item) }
        })
        try await until("the sender is verified") {
            byId["$1"].map { harness.model.blockSubmission(for: $0) != nil } ?? false
        }
        XCTAssertNil(harness.model.blockSubmission(for: try XCTUnwrap(byId["$2"])), "an unverified sender")
        XCTAssertNil(harness.model.blockSubmission(for: try XCTUnwrap(byId["$3"])), "the member's own message")
    }

    // MARK: Reading the list

    func testAnOlderServerMeansNobodyIsBlocked() async throws {
        let harness = try await signedIn { $0.setListStatus(404) }
        XCTAssertEqual(harness.model.blockedMembersController.loadState, .loaded)
        XCTAssertTrue(harness.model.blockedMembers.isEmpty)
        let conversation = try await openChannel(harness)
        XCTAssertEqual(bodies(conversation), everything)
        guard case .signedIn = harness.model.phase else { return XCTFail("the session goes on") }
    }

    func testAFailedReadKeepsHidingAndReturningToTheAppReadsAgain() async throws {
        let harness = try await signedIn { [aliceMember] in $0.setBlocked([aliceMember]) }
        let conversation = try await openChannel(harness)
        XCTAssertEqual(bodies(conversation), withoutAlice)
        harness.server.setListStatus(503)
        await harness.model.refreshBlockedMembers()?.value
        XCTAssertEqual(harness.model.blockedMembersController.loadState, .failed(.unavailable))
        XCTAssertEqual(bodies(conversation), withoutAlice)

        // Unblocked on another device while the app was in the background.
        harness.server.setListStatus(200)
        harness.server.setBlocked([])
        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await until("the list is read again") {
            harness.model.blockedMembers.isEmpty && harness.model.blockedMembersController.loadState == .loaded
        }
        XCTAssertEqual(bodies(try XCTUnwrap(harness.model.activeConversation)), everything)
    }

    func testAReadOvertakenByABlockIsReadAgain() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        harness.server.holdNextList()
        let read = try XCTUnwrap(harness.model.refreshBlockedMembers())
        try await until("the old list is on its way") { harness.server.isHoldingList }
        let result = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        guard case .success = result else { return XCTFail("\(result)") }
        harness.server.releaseList()
        await read.value
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])
        XCTAssertEqual(bodies(conversation), withoutAlice)
    }

    func testAReadOvertakenByABlockWhoseAnswerWasLostIsReadAgain() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        harness.server.holdNextList()
        let read = try XCTUnwrap(harness.model.refreshBlockedMembers())
        try await until("the old list is on its way") { harness.server.isHoldingList }
        // The server accepts the block, but its answer never says so.
        harness.server.setBlocked([aliceMember])
        harness.server.setBlockStatus(503)
        let result = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        XCTAssertEqual(result, .failure(.unavailable))
        harness.server.releaseList()
        await read.value
        XCTAssertEqual(harness.model.blockedMembersController.loadState, .loaded)
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])
        XCTAssertEqual(bodies(conversation), withoutAlice)
    }

    func testAMissingListKeepsHidingOnceTheServerIsKnownToOfferBlocking() async throws {
        let harness = try await signedIn { [aliceMember] in $0.setBlocked([aliceMember]) }
        let conversation = try await openChannel(harness)
        harness.server.setListStatus(404)
        await harness.model.refreshBlockedMembers()?.value
        XCTAssertEqual(harness.model.blockedMembersController.loadState, .failed(.notFound))
        XCTAssertEqual(harness.model.blockedMembers.map(\.membershipId), [aliceMember])
        XCTAssertEqual(bodies(conversation), withoutAlice)

        // An empty list is enough to know it, until the controller is reset.
        let controller = BlockedMembersController()
        let requester = try unusedRequester()
        let missing: BlockedMembersController.PageReader = { _, _, _ in .failure(.notFound) }
        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, _ in
            .success(BlockedMembersPage(items: [], hasMore: false, nextCursor: nil))
        }, onSessionEnded: { _ in }).value
        await controller.refresh(organisationId: organisationId, requester: requester, reader: missing,
                                 onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .failed(.notFound))
        controller.reset()
        await controller.refresh(organisationId: organisationId, requester: requester, reader: missing,
                                 onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .loaded)
    }

    func testAnIncompleteReadWithoutAUserIdKeepsTheKnownSenderHidden() async throws {
        let controller = BlockedMembersController()
        let requester = try unusedRequester()
        let known = BlockedMemberRecord(id: key, membershipId: aliceMember, matrixUserId: alice, createdAt: Date())
        let bare = BlockedMemberRecord(id: key, membershipId: aliceMember, matrixUserId: nil, createdAt: Date())
        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, _ in
            .success(BlockedMembersPage(items: [known], hasMore: false, nextCursor: nil))
        }, onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.blockedSenders, [alice])

        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, cursor in
            cursor == nil ? .success(BlockedMembersPage(items: [bare], hasMore: true, nextCursor: "2"))
                : .failure(.unavailable)
        }, onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .failed(.unavailable))
        XCTAssertEqual(controller.members.map(\.matrixUserId), [alice])
        XCTAssertEqual(controller.blockedSenders, [alice])

        // A complete list that leaves the user ID out still names the member as blocked.
        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, _ in
            .success(BlockedMembersPage(items: [bare], hasMore: false, nextCursor: nil))
        }, onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .loaded)
        XCTAssertEqual(controller.blockedSenders, [alice])
    }

    func testACancelledReadIsNotJoinedByTheNextOne() async throws {
        let controller = BlockedMembersController()
        let requester = try unusedRequester()
        let record = BlockedMemberRecord(id: key, membershipId: aliceMember, matrixUserId: alice, createdAt: Date())
        let reader: BlockedMembersController.PageReader = { _, _, _ in
            .success(BlockedMembersPage(items: [record], hasMore: false, nextCursor: nil))
        }
        let cancelled = controller.refresh(organisationId: organisationId, requester: requester, reader: reader,
                                           onSessionEnded: { _ in })
        cancelled.cancel()
        await cancelled.value
        XCTAssertNil(controller.loadTask)
        XCTAssertEqual(controller.loadState, .failed(.unavailable))
        await controller.refresh(organisationId: organisationId, requester: requester, reader: reader,
                                 onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .loaded)
        XCTAssertEqual(controller.blockedSenders, [alice])
    }

    private func unusedRequester() throws -> CoreRequester {
        try CoreRequester(coreApiOrigin: "https://api.kodera.test", loopback: .refuse,
                          tokens: KoderaSignInService.unusedForTests(), protocolClass: BlocksProtocol.self, timeout: 5)
    }

    func testAnIncompleteReadOnlyAddsAndARepeatedCursorStops() async throws {
        let controller = BlockedMembersController()
        let requester = try unusedRequester()
        let aliceRecord = BlockedMemberRecord(id: key, membershipId: aliceMember, matrixUserId: alice, createdAt: Date())
        let bobRecord = BlockedMemberRecord(id: key, membershipId: bobMember, matrixUserId: bob, createdAt: Date())
        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, _ in
            .success(BlockedMembersPage(items: [aliceRecord], hasMore: false, nextCursor: nil))
        }, onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.blockedSenders, [alice])
        await controller.refresh(organisationId: organisationId, requester: requester, reader: { _, _, _ in
            .success(BlockedMembersPage(items: [bobRecord], hasMore: true, nextCursor: "same"))
        }, onSessionEnded: { _ in }).value
        XCTAssertEqual(controller.loadState, .failed(.protocolViolation))
        XCTAssertEqual(controller.blockedSenders, [alice, bob])
        // Another organisation starts from nothing.
        await controller.refresh(organisationId: key, requester: requester, reader: { _, _, _ in
            .failure(.unavailable)
        }, onSessionEnded: { _ in }).value
        XCTAssertTrue(controller.members.isEmpty)
        XCTAssertTrue(controller.blockedSenders.isEmpty)
    }

    // MARK: Session boundaries

    func testSignOutForgetsEveryBlockAndTheNextSessionStartsFromTheServer() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        let blocked = await harness.model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        guard case .success = blocked else { return XCTFail("\(blocked)") }
        XCTAssertEqual(bodies(conversation), withoutAlice)
        let oldActions = try XCTUnwrap(harness.model.blockedUsersActions)

        harness.model.signOut()
        XCTAssertTrue(harness.model.blockedMembers.isEmpty)
        XCTAssertTrue(harness.model.blockedMembersController.blockedSenders.isEmpty)
        XCTAssertNil(harness.model.blockedMembersController.organisationId)
        XCTAssertNil(harness.model.blockedUsersActions)
        XCTAssertTrue(conversation.messages.isEmpty)
        let late = await harness.model.blockUser(membershipId: bobMember, sender: bob, idempotencyKey: key)
        XCTAssertEqual(late, .failure(.unavailable))
        await harness.model.signOutTask?.value
        XCTAssertEqual(harness.model.phase, .signedOut)
        let stored = String(describing: harness.defaults.dictionaryRepresentation())
        XCTAssertFalse(stored.contains(aliceMember.uuidString.lowercased()))
        XCTAssertFalse(stored.contains(alice))

        // The next account blocked nobody: nothing of the previous one hides anything here.
        harness.server.setBlocked([])
        let channel = try await enter(harness.model)
        XCTAssertTrue(harness.model.blockedMembers.isEmpty)
        let next = try await openChannel(Harness(model: harness.model, server: harness.server, channel: channel,
                                                 defaults: harness.defaults))
        XCTAssertEqual(bodies(next), everything)
        // A sheet left from the previous session acts for nobody.
        let stale = await oldActions.unblock(aliceMember)
        guard case .failure(.unavailable) = stale else { return XCTFail("\(stale)") }
    }

    func testAnAnswerThatArrivesAfterSignOutChangesNothing() async throws {
        let harness = try await signedIn()
        harness.server.holdNextBlock()
        let model = harness.model
        let (aliceMember, alice, key) = (aliceMember, alice, key)
        let block = Task { @MainActor in
            await model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        }
        try await until("the block is on its way") { harness.server.isHoldingBlock }
        model.signOut()
        harness.server.releaseBlock()
        let result = await block.value
        XCTAssertEqual(result, .failure(.unavailable))
        XCTAssertTrue(model.blockedMembers.isEmpty)
        XCTAssertTrue(model.blockedMembersController.blockedSenders.isEmpty)
        await model.signOutTask?.value
    }

    func testClosingTheSheetDoesNotLoseABlockOnItsWay() async throws {
        let harness = try await signedIn()
        let conversation = try await openChannel(harness)
        harness.server.holdNextBlock()
        let model = harness.model
        let (aliceMember, alice, key) = (aliceMember, alice, key)
        let sheet = Task { @MainActor in
            await model.blockUser(membershipId: aliceMember, sender: alice, idempotencyKey: key)
        }
        try await until("the block is on its way") { harness.server.isHoldingBlock }
        sheet.cancel()
        harness.server.releaseBlock()
        _ = await sheet.value
        XCTAssertEqual(model.blockedMembers.map(\.membershipId), [aliceMember])
        XCTAssertEqual(bodies(conversation), withoutAlice)
    }

    func testASecondRefusalOfTheListEndsTheSession() async throws {
        let harness = try await signedIn { [aliceMember] in $0.setBlocked([aliceMember]) }
        harness.server.setListStatus(401)
        await harness.model.refreshBlockedMembers()?.value
        try await until("the session ends") { harness.model.phase == .signedOut }
        XCTAssertTrue(harness.model.blockedMembers.isEmpty)
    }
}

// MARK: - Test doubles

private extension KoderaSignInService {
    /// Satisfies `CoreRequester` where the page reader is injected and no token is ever asked for.
    static func unusedForTests() throws -> KoderaSignInService {
        let configuration = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        return KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: InMemoryTokenStore(),
                                   backend: BlocksAuthBackend(subject: "unused"))
    }
}

private actor BlocksAuthBackend: AuthorizationBackend {
    let subject: String

    init(subject: String) { self.subject = subject }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        StoredGrant(issuer: issuer.issuer, archive: Data("grant".utf8), subject: subject)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        FreshToken(accessToken: forceRefresh ? "core-token-refreshed" : "core-token", grant: grant,
                   idToken: forceRefresh ? "id-token" : nil)
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}

    nonisolated func authenticatedSubject(for grant: StoredGrant) -> String? { grant.subject ?? subject }
}

/// Core's block list, in the order it returns it, and what the test wants it to answer.
private final class BlocksServer: @unchecked Sendable {
    typealias Send = @Sendable () -> Void

    let organisationId: String
    let channelId: String
    let subject: String
    let host = "atelier.kodera.test"

    private let lock = NSLock()
    private var members: [String: UUID] = [:]
    private var blocked: [UUID] = []
    private var givesUserIds = true
    private var pageSize = 100
    private var listStatus = 200
    private var blockStatus = 201
    private var unblockStatus = 204
    private var resolveStatus = 200
    private var answersAbout: UUID?
    private var lists = 0
    private var keys: [String] = []
    private var syncs = 0
    private var holdsList = false
    private var holdsBlock = false
    private var heldList: Send?
    private var heldBlock: Send?

    init(organisationId: String, channelId: String, subject: String) {
        self.organisationId = organisationId
        self.channelId = channelId
        self.subject = subject
    }

    var listCalls: Int { lock.withLock { lists } }
    var blockKeys: [String] { lock.withLock { keys } }
    var isHoldingList: Bool { lock.withLock { heldList != nil } }
    var isHoldingBlock: Bool { lock.withLock { heldBlock != nil } }

    func setMembers(_ value: [String: UUID]) { lock.withLock { members = value } }
    func setBlocked(_ value: [UUID]) { lock.withLock { blocked = value } }
    func setGivesUserIds(_ value: Bool) { lock.withLock { givesUserIds = value } }
    func setPageSize(_ value: Int) { lock.withLock { pageSize = value } }
    func setListStatus(_ value: Int) { lock.withLock { listStatus = value } }
    func setBlockStatus(_ value: Int) { lock.withLock { blockStatus = value } }
    func setUnblockStatus(_ value: Int) { lock.withLock { unblockStatus = value } }
    func setResolveStatus(_ value: Int) { lock.withLock { resolveStatus = value } }
    func setAnswersAbout(_ value: UUID) { lock.withLock { answersAbout = value } }
    func holdNextList() { lock.withLock { holdsList = true } }
    func holdNextBlock() { lock.withLock { holdsBlock = true } }

    func releaseList() {
        let send: Send? = lock.withLock {
            defer { heldList = nil }
            return heldList
        }
        send?()
    }

    func releaseBlock() {
        let send: Send? = lock.withLock {
            defer { heldBlock = nil }
            return heldBlock
        }
        send?()
    }

    func nextSync() -> Int { lock.withLock { syncs += 1; return syncs } }

    /// The answer is decided when the request arrives; holding only delays it.
    func deliverList(_ send: @escaping Send) {
        let now = lock.withLock {
            guard holdsList else { return true }
            holdsList = false
            heldList = send
            return false
        }
        if now { send() }
    }

    func deliverBlock(_ send: @escaping Send) {
        let now = lock.withLock {
            guard holdsBlock else { return true }
            holdsBlock = false
            heldBlock = send
            return false
        }
        if now { send() }
    }

    private func record(_ membershipId: UUID) -> [String: Any] {
        let id = membershipId.uuidString.lowercased()
        let userId = members.first(where: { $0.value == membershipId })?.key
        var record: [String: Any] = ["id": id, "membershipId": id, "matrixUserId": NSNull(),
                                     "createdAt": "2026-06-01T00:00:00Z"]
        if givesUserIds, let userId { record["matrixUserId"] = userId }
        return record
    }

    func list(cursor: String?) -> (Int, [String: Any]) {
        lock.withLock {
            lists += 1
            guard listStatus == 200 else { return (listStatus, [:]) }
            let start = cursor.flatMap { Int($0) } ?? 0
            let end = min(start + pageSize, blocked.count)
            let more = end < blocked.count
            var page: [String: Any] = ["data": blocked[min(start, end)..<end].map { record($0) }, "has_more": more,
                                       "next_cursor": NSNull()]
            if more { page["next_cursor"] = String(end) }
            return (200, page)
        }
    }

    func block(_ membershipId: UUID, key: String?) -> (Int, [String: Any]) {
        lock.withLock {
            if let key { keys.append(key) }
            guard blockStatus == 201 else { return (blockStatus, [:]) }
            if let answersAbout { return (201, record(answersAbout)) }
            let existing = blocked.contains(membershipId)
            if !existing { blocked.insert(membershipId, at: 0) }
            return (existing ? 200 : 201, record(membershipId))
        }
    }

    func unblock(_ membershipId: UUID?) -> Int {
        lock.withLock {
            guard unblockStatus == 204 else { return unblockStatus }
            guard let index = blocked.firstIndex(where: { $0 == membershipId }) else { return 404 }
            blocked.remove(at: index)
            return 204
        }
    }

    func resolve(_ userIds: [String]) -> (Int, [String: String]) {
        lock.withLock {
            var found: [String: String] = [:]
            for userId in userIds { found[userId] = members[userId]?.uuidString.lowercased() }
            return (resolveStatus, found)
        }
    }
}

private final class BlocksProtocol: URLProtocol, @unchecked Sendable {
    private static let lock = NSLock()
    private nonisolated(unsafe) static var server: BlocksServer?

    static func install(_ value: BlocksServer?) { lock.withLock { server = value } }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let server = Self.lock.withLock({ Self.server }), let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        let method = request.httpMethod ?? "GET"
        let organisation = "/api/v1/organisations/\(server.organisationId)"
        let blocks = organisation + "/workspace/blocks"
        let room = "!general:\(server.host)"
        var status = 200
        var body = "{}"

        switch (method, url.path) {
        case ("GET", blocks):
            let cursor = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
                .first { $0.name == "cursor" }?.value
            let (status, page) = server.list(cursor: cursor)
            let reply = Reply(self, url: url, status: status, body: Self.json(page))
            server.deliverList { reply.send() }
            return
        case ("POST", blocks):
            let sent = Self.object(request)["membershipId"] as? String
            let (status, record) = server.block(sent.flatMap { UUID(uuidString: $0) } ?? UUID(),
                                                key: request.value(forHTTPHeaderField: "Idempotency-Key"))
            let reply = Reply(self, url: url, status: status, body: Self.json(record))
            server.deliverBlock { reply.send() }
            return
        case ("DELETE", _) where url.path.hasPrefix(blocks + "/"):
            status = server.unblock(UUID(uuidString: url.lastPathComponent))
            if status == 204 { body = "" }
        case ("POST", organisation + "/workspace/reports/resolve-senders"):
            let sent = Self.object(request)
            let (resolved, members) = server.resolve(sent["matrixUserIds"] as? [String] ?? [])
            status = resolved
            body = String(decoding: Self.json(["channelId": sent["channelId"] ?? "", "members": members]), as: UTF8.self)
        case ("GET", "/api/v1/me"):
            body = #"{"id":"22222222-2222-4222-8222-222222222222","email":"m@kodera.test","display_name":"M","organisations":[{"organisation":{"id":"\#(server.organisationId)","slug":"atelier","name":"Atelier","realm":"atelier"},"role":"org_member","state":"active"}]}"#
        case ("GET", organisation + "/workspace"):
            body = #"{"organisation_id":"\#(server.organisationId)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"99999999-9999-4999-8999-999999999999","categories":[{"id":"88888888-8888-4888-8888-888888888888","name":"General","template_key":null,"channels":[{"id":"\#(server.channelId)","kind":"text","name":"general","template_key":"general","topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}],"uncategorised_channels":[]}"#
        case ("GET", organisation + "/tenants"):
            body = #"{"data":[{"id":"44444444-4444-4444-8444-444444444444","slug":"atelier","status":"active","created_at":"2026-06-01T00:00:00Z","matrix_session_exchange":true,"matrix_session_exchange_url":"https://\#(server.host)/_kodera/matrix/session"}],"has_more":false,"next_cursor":null}"#
        case ("POST", "/_kodera/matrix/session"):
            body = #"{"user_id":"@\#(server.subject):\#(server.host)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged","refresh_token":"mar_exchanged","expires_in_ms":300000}"#
        case ("POST", "/_matrix/client/v3/refresh"):
            body = #"{"access_token":"mat_refreshed"}"#
        case ("GET", _) where url.path.hasPrefix("/_matrix/client/v3/directory/room/"):
            body = #"{"room_id":"\#(room)"}"#
        case ("POST", _) where url.path.hasSuffix("/join"):
            body = #"{"room_id":"\#(room)"}"#
        case ("GET", "/_matrix/client/v3/sync"):
            body = #"{"next_batch":"s\#(server.nextSync())","rooms":{"join":{"\#(room)":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#
        case ("POST", "/_kodera/matrix/session/sign-out"):
            // Only a 204 settles the sign-out; until then the next sign-in may not exchange a new session.
            status = 204
            body = ""
        case ("POST", "/_matrix/client/v3/logout"):
            break
        default:
            status = 404
        }
        Reply(self, url: url, status: status, body: Data(body.utf8)).send()
    }

    private static func json(_ value: [String: Any]) -> Data {
        (try? JSONSerialization.data(withJSONObject: value)) ?? Data("{}".utf8)
    }

    private static func object(_ request: URLRequest) -> [String: Any] {
        var data = request.httpBody ?? Data()
        if data.isEmpty, let stream = request.httpBodyStream {
            stream.open()
            defer { stream.close() }
            var buffer = [UInt8](repeating: 0, count: 4096)
            while stream.hasBytesAvailable {
                let count = stream.read(&buffer, maxLength: buffer.count)
                if count <= 0 { break }
                data.append(buffer, count: count)
            }
        }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }

    private final class Reply: @unchecked Sendable {
        let load: URLProtocol
        let url: URL
        let status: Int
        let body: Data

        init(_ load: URLProtocol, url: URL, status: Int, body: Data) {
            self.load = load
            self.url = url
            self.status = status
            self.body = body
        }

        func send() {
            let contentType = (200...299).contains(status) ? "application/json" : "application/problem+json"
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                           headerFields: ["Content-Type": contentType, "Cache-Control": "no-store"])!
            load.client?.urlProtocol(load, didReceive: response, cacheStoragePolicy: .notAllowed)
            load.client?.urlProtocol(load, didLoad: body)
            load.client?.urlProtocolDidFinishLoading(load)
        }
    }
}
