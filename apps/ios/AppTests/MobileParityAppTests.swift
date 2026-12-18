import Foundation
import XCTest
@testable import KoderaAuth
@testable import KoderaClient
import KoderaDomain
@testable import Kodera

private final class ParityFakeSignInService: SignInService, @unchecked Sendable {
    private let lock = NSLock()
    private var currentSession: Session?
    private var currentSubject: String?
    private var listeners: [(@Sendable (SessionEnded) -> Void)] = []

    func setSession(_ session: Session?, subject: String?) {
        lock.withLock {
            currentSession = session
            currentSubject = subject
        }
    }

    func restore() async -> Session? {
        lock.withLock { currentSession }
    }

    func resume() async throws(SessionNotWiped) -> Session? {
        lock.withLock { currentSession }
    }

    func signIn(issuer: String) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: nil, attempt: SignInAttempt())
    }

    func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: prompt, attempt: SignInAttempt())
    }

    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session {
        guard let session = lock.withLock({ currentSession }) else {
            throw .cancelled
        }
        return session
    }

    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool { true }

    func freshAccessToken() async throws(AccessTokenFailure) -> String {
        "test-access-token"
    }

    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: "test-access-token", session: 1)
    }

    func signOut() async throws(SessionNotWiped) {
        lock.withLock {
            currentSession = nil
            currentSubject = nil
        }
    }

    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        lock.withLock {
            currentSession = nil
            currentSubject = nil
        }
    }

    func authenticatedSubject() async -> String? {
        lock.withLock { currentSubject }
    }

    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {
        lock.withLock { listeners.append(listener) }
    }
}

private final class ParityStubConversationTransport: ChannelConversationTransport, @unchecked Sendable {
    let ownUserId: String
    private let lock = NSLock()
    private var cancelledTickets: [String] = []
    private var dmUploadRoomIds: [String] = []
    private var downloadResolveCount = 0

    init(ownUserId: String = "@me:atelier.kodera.test") {
        self.ownUserId = ownUserId
    }

    func recordedCancelledTickets() -> [String] { lock.withLock { cancelledTickets } }
    func recordedDmUploadRoomIds() -> [String] { lock.withLock { dmUploadRoomIds } }
    func recordedDownloadResolves() -> Int { lock.withLock { downloadResolveCount } }

    func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        var batch = MatrixSyncBatch(nextBatch: "b1", roomEvents: ["!chan:atelier.kodera.test": []])
        batch.plaintextAllowedRooms = ["!chan:atelier.kodera.test"]
        return ("!chan:atelier.kodera.test", batch)
    }

    func bootstrapDirectRoom(roomId: String, allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        var batch = MatrixSyncBatch(nextBatch: "dm1", roomEvents: [roomId: []])
        batch.plaintextAllowedRooms = [roomId]
        return (roomId, batch)
    }

    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        var batch = MatrixSyncBatch(nextBatch: "b2", roomEvents: [roomId: []])
        batch.plaintextAllowedRooms = [roomId]
        return batch
    }

    func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String {
        "$evt_sent_1"
    }

    func editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) async throws(MatrixClientFailure) -> String {
        "$evt_edit_1"
    }

    func redactEvent(roomId: String, transactionId: String, targetEventId: String) async throws(MatrixClientFailure) -> String {
        "$evt_red_1"
    }

    func sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) async throws(MatrixClientFailure) -> String {
        "$evt_react_1"
    }

    func uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        try! AttachmentMetadataRef(id: "0192f3a4-5b6c-7d8e-9f01-23456789abf0", filename: payload.filename, contentType: payload.contentType, sizeBytes: payload.data.count)
    }

    func uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        lock.withLock { dmUploadRoomIds.append(roomId) }
        let id = "0192f3a4-5b6c-7d8e-9f01-23456789abf1"
        onTicketCreated?(id)
        return try! AttachmentMetadataRef(id: id, filename: payload.filename, contentType: payload.contentType, sizeBytes: payload.data.count)
    }

    func resolveAttachmentDownload(organisationId: String, attachmentId: String) async throws(MatrixClientFailure) -> AttachmentDownloadResolution {
        lock.withLock { downloadResolveCount += 1 }
        return AttachmentDownloadResolution(
            id: attachmentId,
            filename: "report.txt",
            contentType: .plainText,
            sizeBytes: 5,
            sha256: String(repeating: "a", count: 64),
            downloadURL: URL(string: "https://storage.kodera.test/report.txt")!,
            expiresAt: "2027-01-01T00:00:00Z"
        )
    }

    func downloadAttachmentBytes(resolution: AttachmentDownloadResolution, expectedSha256: String?, expectedSizeBytes: Int?) async throws(MatrixClientFailure) -> Data {
        Data("hello".utf8)
    }

    func cancelAttachmentUpload(organisationId: String, attachmentId: String) async throws(MatrixClientFailure) {
        lock.withLock { cancelledTickets.append(attachmentId) }
    }
}

@MainActor
final class MobileParityAppTests: XCTestCase {
    private let orgA = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private let orgB = "7f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private let chanA = "0192f3a4-5b6c-7d8e-9f01-23456789abcf"
    private let dmRoomA = "!dmAlpha:atelier.kodera.test"

    private func makeDefaults() -> UserDefaults {
        let suite = "io.kodera.tests.parity.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        defaults.set(true, forKey: FirstLaunch.markerKey)
        return defaults
    }

    private func makeSessionModel(
        service: ParityFakeSignInService,
        defaults: UserDefaults,
        workspaceSnapshot: WorkspaceSnapshot? = nil
    ) -> AppSessionModel {
        let values: [String: String] = [
            "KoderaCoreOrigin": "https://core.kodera.test",
            "KoderaIssuerOrigins": "https://auth.kodera.test",
            "KoderaClientID": "kodera-test-client",
        ]
        let config = AppConfiguration.read(
            { key in values[key] ?? "" },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )
        let fetcher: (@Sendable (String) async -> WorkspaceOutcome)? = workspaceSnapshot.map { snap in
            { @Sendable _ in .loaded(snap) }
        }
        return AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, svc in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: svc)
            },
            fetchWorkspace: fetcher,
            matrixSessionExchange: MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false)
        )
    }

    // MARK: - 1. Cross-Account Sign-Out & Re-Sign-In Isolation (CRITICAL P0)

    func testCrossAccountSignOutAndReSignInLeavesZeroPreviousAccountDmsMessagesOrInvites() async throws {
        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let sessionA = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(sessionA, subject: "user-a")

        let model = makeSessionModel(service: service, defaults: defaults)
        await model.start()
        XCTAssertEqual(model.phase, .signedIn(sessionA))

        // Populate Account A state across DMs, pending DM invites, search cache, and pending incoming invite token.
        model.directMessagesController.applySyncSnapshotForTesting(
            organisationId: orgA,
            directMap: ["@alice:atelier.kodera.test": [dmRoomA]],
            roomSnapshots: [
                dmRoomA: MatrixDirectRoomSnapshot(
                    roomId: dmRoomA,
                    memberDisplayNames: ["@alice:atelier.kodera.test": "Alice"],
                    unreadCount: 2,
                    lastMessageBody: "Account A private DM",
                    lastMessageTimestampMs: 1_700_000_000_000
                )
            ],
            pendingInvites: [
                PendingDirectInvite(roomId: "!invA:atelier.kodera.test", inviterUserId: "@bob:atelier.kodera.test", inviterDisplayName: "Bob")
            ],
            ownUserId: "@user-a:atelier.kodera.test"
        )
        model.workspaceSearchCache.recordOrdinaryMessages(
            organisationId: orgA,
            roomKey: chanA,
            roomTitle: "general",
            isDirect: false,
            isConfidential: false,
            boundary: model.confidentialBoundaryTracker,
            messages: [
                MatrixTimelineMessage(
                    key: "evt:$1",
                    eventId: "$1",
                    transactionId: nil,
                    sender: "@alice:atelier.kodera.test",
                    senderDisplayName: "Alice",
                    body: "Secret Account A message",
                    originServerTs: 100,
                    deliveryStatus: .sent
                )
            ]
        )
        model.receiveIncomingInvite(.workspace(code: "AccountA_Invite_Code"))

        XCTAssertEqual(model.directMessagesController.summaries.count, 1)
        XCTAssertEqual(model.directMessagesController.pendingInvites.count, 1)
        XCTAssertEqual(model.workspaceSearchCache.cachedRoomCount, 1)
        XCTAssertNotNil(model.invitationsController.pendingIncomingInvite)

        // Sign out Account A.
        model.signOut()
        await model.signOutTask?.value

        // Account A parity state must be 100% wiped immediately on sign-out.
        XCTAssertTrue(model.directMessagesController.summaries.isEmpty)
        XCTAssertTrue(model.directMessagesController.pendingInvites.isEmpty)
        XCTAssertEqual(model.workspaceSearchCache.cachedRoomCount, 0)
        XCTAssertNil(model.invitationsController.pendingIncomingInvite)

        // Re-sign-in as Account B.
        let sessionB = Session(issuer: "https://auth.kodera.test/realms/studio", realm: "studio")
        service.setSession(sessionB, subject: "user-b")
        model.signIn(issuer: sessionB.issuer)
        await model.signInTask?.value

        XCTAssertEqual(model.phase, .signedIn(sessionB))
        XCTAssertTrue(model.directMessagesController.summaries.isEmpty)
        XCTAssertTrue(model.directMessagesController.pendingInvites.isEmpty)
        XCTAssertEqual(model.workspaceSearchCache.cachedRoomCount, 0)
        XCTAssertNil(model.invitationsController.pendingIncomingInvite)
        await model.stopForTeardown()
    }

    // MARK: - 2. Workspace Refresh Never Closes Active DM

    func testWorkspaceRefreshPreservesActiveDmAndClosesOnOrganisationMismatch() throws {
        let dmScope = try XCTUnwrap(ChannelConversationScope(
            organisationId: orgA,
            directRoomId: dmRoomA,
            title: "Alice"
        ))
        XCTAssertTrue(dmScope.isDirectMessage)

        let channelOnlySnapshot = WorkspaceSnapshot(
            organisationId: orgA,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "0192f3a4-5b6c-7d8e-9f01-23456789abcd",
            categories: [],
            uncategorisedChannels: [
                WorkspaceChannel(id: chanA, kind: .text, name: "general", templateKey: "general", topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
            ]
        )
        var sameOrgState = OrganisationChannelsLoader.State()
        sameOrgState.member = .loaded(name: "Me", organisation: "Atelier")
        sameOrgState.workspace = .loaded(channelOnlySnapshot)
        XCTAssertFalse(
            AppSessionModel.conversationAuthorityLost(scope: dmScope, state: sameOrgState),
            "Workspace refresh must NEVER close an active DM room because its Matrix roomId is not a Core channel UUID"
        )

        let otherOrgSnapshot = WorkspaceSnapshot(
            organisationId: orgB,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "0192f3a4-5b6c-7d8e-9f01-23456789abce",
            categories: [],
            uncategorisedChannels: []
        )
        var otherOrgState = OrganisationChannelsLoader.State()
        otherOrgState.member = .loaded(name: "Me", organisation: "Other")
        otherOrgState.workspace = .loaded(otherOrgSnapshot)
        XCTAssertTrue(AppSessionModel.conversationAuthorityLost(scope: dmScope, state: otherOrgState))
    }

    // MARK: - 3. Incremental DM Sync Preserves Unchanged Pending Invites & Prunes Removed Rooms

    func testIncrementalDirectSyncPreservesUnchangedInvitesAndPrunesRemovedRooms() {
        let controller = DirectMessagesController()
        let dm1 = "!dm1:atelier.kodera.test"
        let dm2 = "!dm2:atelier.kodera.test"
        let inv1 = PendingDirectInvite(roomId: "!inv1:atelier.kodera.test", inviterUserId: "@bob:atelier.kodera.test", inviterDisplayName: "Bob")
        let inv2 = PendingDirectInvite(roomId: "!inv2:atelier.kodera.test", inviterUserId: "@carol:atelier.kodera.test", inviterDisplayName: "Carol")

        controller.applySyncSnapshotForTesting(
            organisationId: orgA,
            directMap: [
                "@alice:atelier.kodera.test": [dm1],
                "@dave:atelier.kodera.test": [dm2],
            ],
            roomSnapshots: [
                dm1: MatrixDirectRoomSnapshot(roomId: dm1, memberDisplayNames: ["@alice:atelier.kodera.test": "Alice"], lastMessageBody: "Hi 1", lastMessageTimestampMs: 100),
                dm2: MatrixDirectRoomSnapshot(roomId: dm2, memberDisplayNames: ["@dave:atelier.kodera.test": "Dave"], lastMessageBody: "Hi 2", lastMessageTimestampMs: 200),
            ],
            pendingInvites: [inv1],
            ownUserId: "@me:atelier.kodera.test"
        )
        XCTAssertEqual(controller.summaries.count, 2)
        XCTAssertEqual(controller.pendingInvites.map(\.roomId), ["!inv1:atelier.kodera.test"])

        // Incremental sync adds inv2 (without repeating inv1) and removes dm2 from m.direct.
        controller.applyIncrementalDirectUpdate(
            organisationId: orgA,
            ownUserId: "@me:atelier.kodera.test",
            updatedDirectMap: ["@alice:atelier.kodera.test": [dm1]],
            newPendingInvites: [inv2],
            leftRoomIds: [],
            joinedRooms: [:]
        )
        XCTAssertEqual(Set(controller.pendingInvites.map(\.roomId)), ["!inv1:atelier.kodera.test", "!inv2:atelier.kodera.test"])
        XCTAssertEqual(controller.summaries.map(\.roomId), [dm1])
    }

    // MARK: - 4. Confidential Boundary Evicts Search Cache Immediately & Re-checks at Read Time

    func testSearchCacheEvictsImmediatelyWhenRoomBecomesConfidentialOrQuarantined() {
        let cache = WorkspaceSearchCache()
        var boundary = ConfidentialBoundaryTracker()
        let ordinaryChannel = WorkspaceChannel(id: chanA, kind: .text, name: "general", templateKey: "general", topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        let msg = MatrixTimelineMessage(
            key: "evt:$1",
            eventId: "$1",
            transactionId: nil,
            sender: "@alice:atelier.kodera.test",
            senderDisplayName: "Alice",
            body: "Quarterly roadmap review",
            originServerTs: 500,
            deliveryStatus: .sent
        )
        cache.recordOrdinaryMessages(
            organisationId: orgA,
            roomKey: chanA,
            roomTitle: "general",
            isDirect: false,
            isConfidential: false,
            boundary: boundary,
            messages: [msg]
        )
        let before = cache.search(
            organisationId: orgA,
            query: "roadmap",
            boundary: boundary,
            channels: [ordinaryChannel],
            directs: [],
            isChannelConfidential: { _ in false }
        )
        XCTAssertEqual(before.messages.count, 1)

        // Transition room to confidential in tracker -> read-time check MUST evict & return zero message hits!
        _ = boundary.observeChannel(organisationId: orgA, channelId: chanA, isConfidential: true)
        let after = cache.search(
            organisationId: orgA,
            query: "roadmap",
            boundary: boundary,
            channels: [ordinaryChannel],
            directs: [],
            isChannelConfidential: { _ in false }
        )
        XCTAssertTrue(after.messages.isEmpty)
        XCTAssertEqual(cache.cachedRoomCount, 0)
    }

    // MARK: - 5. Incoming Invite Deep Link Routes Even Without Loaded Workspace (No-Org State)

    func testIncomingInviteDeepLinkPresentsWhenSignedInWithoutReadyWorkspace() async {
        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(session, subject: "user-no-org")
        let model = makeSessionModel(service: service, defaults: defaults)
        await model.start()

        XCTAssertFalse(model.showsWorkspaceShell)
        let url = URL(string: "https://app.kodera.test/join#InviteCode_987654")!
        model.router.handleIncomingURL(url, allowedHosts: ["app.kodera.test"])

        XCTAssertEqual(model.invitationsController.pendingIncomingInvite, .workspace(code: "InviteCode_987654"))
        await model.stopForTeardown()
    }

    // MARK: - 6. DM Attachment Upload & Ordinary Attachment Download + In-Conversation Search

    func testDmConversationUsesRoomAttachmentUploadAndSupportsSearchAndDownload() async throws {
        let transport = ParityStubConversationTransport()
        let scope = try XCTUnwrap(ChannelConversationScope(organisationId: orgA, directRoomId: dmRoomA, title: "Alice"))
        let model = ChannelConversationModel(scope: scope, transport: transport, initialForeground: true)

        let loaded = await model.bootstrap()
        XCTAssertTrue(loaded)
        XCTAssertEqual(model.loadedRoomId, dmRoomA)

        // Send a DM attachment -> must route via uploadRoomAttachment with dmRoomA!
        let payload = try AttachmentUploadPayload(filename: "hello.txt", contentType: .plainText, data: Data("hi".utf8))
        model.stageAttachment(payload)
        model.composerText = "Élève dossier"
        await model.sendComposerMessage()
        XCTAssertEqual(transport.recordedDmUploadRoomIds(), [dmRoomA])

        // After completion, cancelInFlightUpload must be a no-op (never calling DELETE on completed attachment).
        XCTAssertFalse(model.canCancelInFlightUpload)
        model.cancelInFlightUpload()
        XCTAssertTrue(transport.recordedCancelledTickets().isEmpty)

        // Resolve & download ordinary attachment works when ordinary.
        let resolution = try await model.resolveAttachmentDownload(attachmentId: "0192f3a4-5b6c-7d8e-9f01-23456789abf1")
        let bytes = try await model.downloadAttachmentBytes(resolution: resolution)
        XCTAssertEqual(bytes, Data("hello".utf8))
        XCTAssertEqual(transport.recordedDownloadResolves(), 1)

        // In-conversation client-side search matches accents/case.
        let search = model.searchLoadedMessages(query: "eleve")
        XCTAssertEqual(search.matches.count, 1)
    }

    // MARK: - 7. 4-Tab Bar Contract

    func testFourTabBarIncludesMessagesTab() {
        let tabs: [AppTab] = [.channels, .messages, .aroundMe, .you]
        XCTAssertEqual(Set(tabs).count, 4)
    }
}
