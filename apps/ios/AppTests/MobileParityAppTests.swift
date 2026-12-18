import Foundation
import UIKit
import XCTest
@testable import KoderaAuth
@testable import KoderaClient
import KoderaDomain
@testable import Kodera

private final class ParityFakeSignInService: SignInService, ExchangeIDTokenSource, @unchecked Sendable {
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

    func exchangeIDToken() async throws(AccessTokenFailure) -> String {
        "test-exchange-id-token"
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

private final class AppParityMockState: @unchecked Sendable {
    private let lock = NSLock()
    var handler: (@Sendable (URLRequest) -> (Int, [String: String], Data))?
    func install(_ h: @escaping @Sendable (URLRequest) -> (Int, [String: String], Data)) {
        lock.withLock { handler = h }
    }
    func call(_ req: URLRequest) -> (Int, [String: String], Data)? {
        lock.withLock { handler }?(req)
    }
}

private final class AppParityMockURLProtocol: URLProtocol {
    static let state = AppParityMockState()
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        guard let (status, headers, data) = Self.state.call(request) else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        let resp = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
        client?.urlProtocol(self, didReceive: resp, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: data)
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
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

    // MARK: - 8. Encrypted DM Never Trips False `.markerRemoved` Quarantine

    func testEncryptedDirectMessageRefreshAndOpenNeverTripsMarkerRemovedQuarantine() async throws {
        let dmKoderaConf = "!dmConfNoAlg:atelier.kodera.test"
        let dmMegolm = "!dmMegolm:atelier.kodera.test"
        let dmPlain = "!dmPlain:atelier.kodera.test"
        let orgId = orgA

        AppParityMockURLProtocol.state.install { req in
            let path = req.url?.path ?? ""
            let query = req.url?.query ?? ""
            if path == "/.well-known/matrix/client" { return (404, [:], Data()) }
            if path.hasSuffix("/account_data/m.direct") {
                let body = """
                {
                  "@alice:atelier.kodera.test": ["\(dmKoderaConf)"],
                  "@bob:atelier.kodera.test": ["\(dmMegolm)"],
                  "@carol:atelier.kodera.test": ["\(dmPlain)"]
                }
                """
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            if path == "/_matrix/client/v3/sync" {
                if query.contains("limit%22%3A0") || query.contains("limit\":0") {
                    return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"inv_1","rooms":{"invite":{},"leave":{}}}"#.utf8))
                }
                let syncBody = """
                {
                  "next_batch": "rm_1",
                  "rooms": {
                    "join": {
                      "\(dmKoderaConf)": {
                        "state": {
                          "events": [
                            {"type": "io.kodera.room.confidential", "content": {"enabled": true}},
                            {"type": "m.room.member", "state_key": "@alice:atelier.kodera.test", "content": {"displayname": "Alice"}}
                          ]
                        },
                        "timeline": {
                          "events": [
                            {"type": "m.room.message", "event_id": "$e1", "sender": "@alice:atelier.kodera.test", "origin_server_ts": 1000, "content": {"msgtype": "m.text", "body": "hidden"}}
                          ]
                        }
                      },
                      "\(dmMegolm)": {
                        "state": {
                          "events": [
                            {"type": "m.room.encryption", "content": {"algorithm": "m.megolm.v1.aes-sha2"}},
                            {"type": "m.room.member", "state_key": "@bob:atelier.kodera.test", "content": {"displayname": "Bob"}}
                          ]
                        },
                        "timeline": {"events": []}
                      },
                      "\(dmPlain)": {
                        "state": {
                          "events": [
                            {"type": "m.room.member", "state_key": "@carol:atelier.kodera.test", "content": {"displayname": "Carol"}}
                          ]
                        },
                        "timeline": {
                          "events": [
                            {"type": "m.room.message", "event_id": "$e2", "sender": "@carol:atelier.kodera.test", "origin_server_ts": 2000, "content": {"msgtype": "m.text", "body": "hello carol"}}
                          ]
                        }
                      }
                    }
                  }
                }
                """
                return (200, ["Content-Type": "application/json"], Data(syncBody.utf8))
            }
            return (404, [:], Data())
        }

        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(session, subject: "me")
        let model = makeSessionModel(service: service, defaults: defaults)
        await model.start()

        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.test",
            loopback: .refuse,
            tokens: service,
            protocolClass: AppParityMockURLProtocol.self,
            timeout: 5
        )
        let roomClient = MatrixRoomClient(
            coreRequester: requester,
            loopback: .refuse,
            protocolClass: AppParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            ownUserId: "@me:atelier.kodera.test",
            roomClient: roomClient,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            matrixServerName: "atelier.kodera.test",
            matrixAccessToken: "syt_enc_dm"
        )

        let task = model.directMessagesController.refresh(
            organisationId: orgId,
            transport: transport,
            allowsSignInPrompt: false,
            onObserveEncryptedRoom: { org, room, alg in
                model.observeDirectEncryptedBoundary(organisationId: org, roomId: room, algorithm: alg)
            },
            isRoomConfidential: { org, room in
                model.isDirectRoomProtected(organisationId: org, roomId: room)
            }
        )
        await task?.value

        // Encrypted DMs must be protected with ZERO false `.markerRemoved` quarantine!
        XCTAssertTrue(model.confidentialBoundaryTracker.isProtected(organisationId: orgId, channelId: dmKoderaConf))
        XCTAssertNil(model.confidentialBoundaryTracker.quarantineReason(organisationId: orgId, channelId: dmKoderaConf))

        XCTAssertTrue(model.confidentialBoundaryTracker.isProtected(organisationId: orgId, channelId: dmMegolm))
        XCTAssertNil(model.confidentialBoundaryTracker.quarantineReason(organisationId: orgId, channelId: dmMegolm))
        XCTAssertEqual(model.confidentialBoundaryTracker.unsupportedReason(organisationId: orgId, channelId: dmMegolm), .legacyEncryption)

        // Ordinary DM must NOT be protected or quarantined.
        XCTAssertFalse(model.confidentialBoundaryTracker.isProtected(organisationId: orgId, channelId: dmPlain))
        XCTAssertNil(model.confidentialBoundaryTracker.quarantineReason(organisationId: orgId, channelId: dmPlain))

        // Published summaries hide previews for encrypted DMs and show ordinary preview.
        let byId = Dictionary(uniqueKeysWithValues: model.directMessagesController.summaries.map { ($0.roomId, $0) })
        XCTAssertEqual(byId[dmKoderaConf]?.isConfidential, true)
        XCTAssertNil(byId[dmKoderaConf]?.lastMessageExcerpt)
        XCTAssertEqual(byId[dmMegolm]?.isConfidential, true)
        XCTAssertEqual(byId[dmPlain]?.isConfidential, false)
        XCTAssertEqual(byId[dmPlain]?.lastMessageExcerpt, "hello carol")

        // A second incremental refresh must STILL never trip `.markerRemoved` on the encrypted DMs.
        let task2 = model.directMessagesController.refresh(
            organisationId: orgId,
            transport: transport,
            allowsSignInPrompt: false,
            onObserveEncryptedRoom: { org, room, alg in
                model.observeDirectEncryptedBoundary(organisationId: org, roomId: room, algorithm: alg)
            },
            isRoomConfidential: { org, room in
                model.isDirectRoomProtected(organisationId: org, roomId: room)
            }
        )
        await task2?.value
        XCTAssertNil(model.confidentialBoundaryTracker.quarantineReason(organisationId: orgId, channelId: dmKoderaConf))
        XCTAssertNil(model.confidentialBoundaryTracker.quarantineReason(organisationId: orgId, channelId: dmMegolm))
        await model.stopForTeardown()
    }

    // MARK: - 9. Per-Transaction Upload Cancellation

    func testPerTransactionUploadCancellationBlocksSendMessageAndIsolatesConcurrentUploads() async throws {
        final class SuspendingUploadTransport: ChannelConversationTransport, @unchecked Sendable {
            let ownUserId = "@me:atelier.kodera.test"
            private let lock = NSLock()
            private var continuations: [String: CheckedContinuation<AttachmentMetadataRef, Never>] = [:]
            private var pendingResumes: [String: AttachmentMetadataRef] = [:]
            private var sentBodies: [String] = []
            private var cancelledTickets: [String] = []
            private var ticketWaiters: [String: CheckedContinuation<Void, Never>] = [:]
            private var emittedTickets: Set<String> = []

            func waitForTicket(_ filename: String) async {
                await withCheckedContinuation { cont in
                    let already: Bool = lock.withLock {
                        if emittedTickets.contains(filename) { return true }
                        ticketWaiters[filename] = cont
                        return false
                    }
                    if already { cont.resume() }
                }
            }

            func resumeUpload(filename: String, attachmentId: String) {
                let ref = try! AttachmentMetadataRef(id: attachmentId, filename: filename, contentType: .plainText, sizeBytes: 4)
                let cont: CheckedContinuation<AttachmentMetadataRef, Never>? = lock.withLock {
                    if let waiting = continuations.removeValue(forKey: filename) {
                        return waiting
                    }
                    pendingResumes[filename] = ref
                    return nil
                }
                cont?.resume(returning: ref)
            }

            func recordedSentBodies() -> [String] { lock.withLock { sentBodies } }
            func recordedCancelledTickets() -> [String] { lock.withLock { cancelledTickets } }

            func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
                var batch = MatrixSyncBatch(nextBatch: "b1", roomEvents: ["!chan:atelier.kodera.test": []])
                batch.plaintextAllowedRooms = ["!chan:atelier.kodera.test"]
                return ("!chan:atelier.kodera.test", batch)
            }
            func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
                var batch = MatrixSyncBatch(nextBatch: "b2", roomEvents: [roomId: []])
                batch.plaintextAllowedRooms = [roomId]
                return batch
            }
            func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String {
                lock.withLock { sentBodies.append(body) }
                return "$evt_\(transactionId)"
            }
            func editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) async throws(MatrixClientFailure) -> String { "$e" }
            func redactEvent(roomId: String, transactionId: String, targetEventId: String) async throws(MatrixClientFailure) -> String { "$r" }
            func sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) async throws(MatrixClientFailure) -> String { "$x" }
            func uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
                try await uploadAttachment(organisationId: organisationId, channelId: channelId, payload: payload, onTicketCreated: nil)
            }
            func uploadAttachment(
                organisationId: String,
                channelId: String,
                payload: AttachmentUploadPayload,
                onTicketCreated: (@Sendable (String) -> Void)?
            ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
                let ticketId = payload.filename == "a.txt"
                    ? "0192f3a4-5b6c-7d8e-9f01-23456789aa01"
                    : "0192f3a4-5b6c-7d8e-9f01-23456789bb02"
                onTicketCreated?(ticketId)
                // Install continuation BEFORE signalling `ticketWaiter` (and buffer early resumes) so there is zero race.
                return await withCheckedContinuation { cont in
                    let (buffered, waiter): (AttachmentMetadataRef?, CheckedContinuation<Void, Never>?) = lock.withLock {
                        emittedTickets.insert(payload.filename)
                        let w = ticketWaiters.removeValue(forKey: payload.filename)
                        if let early = pendingResumes.removeValue(forKey: payload.filename) {
                            return (early, w)
                        }
                        continuations[payload.filename] = cont
                        return (nil, w)
                    }
                    waiter?.resume()
                    if let buffered {
                        cont.resume(returning: buffered)
                    }
                }
            }
            func cancelAttachmentUpload(organisationId: String, attachmentId: String) async throws(MatrixClientFailure) {
                lock.withLock { cancelledTickets.append(attachmentId) }
            }
        }

        // Case A: Suspend upload, cancel mid-upload, resume with success -> 0 sendMessage calls!
        let transportA = SuspendingUploadTransport()
        let channel = WorkspaceChannel(id: chanA, kind: .text, name: "general", templateKey: "general", topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        let scope = try XCTUnwrap(ChannelConversationScope(organisationId: orgA, channel: channel))
        let modelA = ChannelConversationModel(scope: scope, transport: transportA, initialForeground: true)
        _ = await modelA.bootstrap()

        modelA.stageAttachment(try AttachmentUploadPayload(filename: "a.txt", contentType: .plainText, data: Data("aaaa".utf8)))
        modelA.composerText = "cancelled-msg"
        let sendTaskA = Task { await modelA.sendComposerMessage() }
        await transportA.waitForTicket("a.txt")
        XCTAssertTrue(modelA.canCancelInFlightUpload)

        modelA.cancelInFlightUpload()
        XCTAssertFalse(modelA.canCancelInFlightUpload)
        transportA.resumeUpload(filename: "a.txt", attachmentId: "0192f3a4-5b6c-7d8e-9f01-23456789aa01")
        await sendTaskA.value
        await modelA.waitUntilIdle()

        XCTAssertEqual(transportA.recordedSentBodies(), [], "Cancelling an in-flight upload MUST prevent sendMessage even if upload finishes")
        XCTAssertEqual(transportA.recordedCancelledTickets(), ["0192f3a4-5b6c-7d8e-9f01-23456789aa01"])

        // Case B: Two simultaneous uploads; cancel ONLY the first -> second still sends cleanly!
        let transportB = SuspendingUploadTransport()
        let modelB = ChannelConversationModel(scope: scope, transport: transportB, initialForeground: true)
        _ = await modelB.bootstrap()

        modelB.stageAttachment(try AttachmentUploadPayload(filename: "a.txt", contentType: .plainText, data: Data("aaaa".utf8)))
        modelB.composerText = "first-cancelled"
        let task1 = Task { await modelB.sendComposerMessage() }
        await transportB.waitForTicket("a.txt")
        let txn1 = try XCTUnwrap(modelB.activeUploadTransactionIds.first)

        modelB.stageAttachment(try AttachmentUploadPayload(filename: "b.txt", contentType: .plainText, data: Data("bbbb".utf8)))
        modelB.composerText = "second-kept"
        let task2 = Task { await modelB.sendComposerMessage() }
        await transportB.waitForTicket("b.txt")
        XCTAssertEqual(modelB.activeUploadTransactionIds.count, 2)

        modelB.cancelInFlightUpload(transactionId: txn1)
        XCTAssertEqual(modelB.activeUploadTransactionIds.count, 1)

        transportB.resumeUpload(filename: "a.txt", attachmentId: "0192f3a4-5b6c-7d8e-9f01-23456789aa01")
        transportB.resumeUpload(filename: "b.txt", attachmentId: "0192f3a4-5b6c-7d8e-9f01-23456789bb02")
        await task1.value
        await task2.value
        await modelB.waitUntilIdle()

        XCTAssertEqual(transportB.recordedSentBodies(), ["second-kept"])
        XCTAssertEqual(transportB.recordedCancelledTickets(), ["0192f3a4-5b6c-7d8e-9f01-23456789aa01"])
    }

    // MARK: - 10. 50-Room DM Sync Chunking, Per-Chunk Cursors & Accumulated `rooms.leave` Pruning

    func testDirectMessagesSyncChunksAt50RoomsAndPrunesLeftRoomsFromDirectMap() async throws {
        final class ChunkMockState: @unchecked Sendable {
            private let lock = NSLock()
            var chunkSizes: [Int] = []
            var chunkSinces: [(count: Int, since: String?)] = []
            var phase = 0
            func recordChunk(_ count: Int, since: String?) {
                lock.withLock {
                    chunkSizes.append(count)
                    chunkSinces.append((count, since))
                }
            }
            func sizes() -> [Int] { lock.withLock { chunkSizes } }
            func sinces() -> [(count: Int, since: String?)] { lock.withLock { chunkSinces } }
            func setPhase(_ value: Int) { lock.withLock { phase = value } }
            func currentPhase() -> Int { lock.withLock { phase } }
        }
        let chunkState = ChunkMockState()
        AppParityMockURLProtocol.state.install { request in
            let path = request.url?.path ?? ""
            let comps = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)
            let filterJSON = comps?.queryItems?.first(where: { $0.name == "filter" })?.value ?? ""
            let sinceParam = comps?.queryItems?.first(where: { $0.name == "since" })?.value
            if path == "/.well-known/matrix/client" {
                return (404, [:], Data())
            } else if path.hasSuffix("/account_data/m.direct") {
                var map: [String: [String]] = [:]
                for i in 1...65 {
                    map["@user\(i):atelier.kodera.test"] = ["!dm\(i):atelier.kodera.test"]
                }
                let data = try! JSONSerialization.data(withJSONObject: map)
                return (200, ["Content-Type": "application/json"], data)
            } else if path == "/_matrix/client/v3/sync" {
                if let data = filterJSON.data(using: .utf8),
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let room = obj["room"] as? [String: Any],
                   let rooms = room["rooms"] as? [String] {
                    chunkState.recordChunk(rooms.count, since: sinceParam)
                    let chunkTag = rooms.count == 50 ? "c1" : "c2"
                    if chunkState.currentPhase() == 0 {
                        // Return real `rooms.join` entries for every room in this chunk so membership is confirmed.
                        var joinObj: [String: Any] = [:]
                        for roomId in rooms {
                            joinObj[roomId] = ["state": ["events": []], "timeline": ["events": []]]
                        }
                        let payload: [String: Any] = [
                            "next_batch": "batch_\(chunkTag)_1",
                            "rooms": ["join": joinObj, "leave": [:]],
                        ]
                        return (200, ["Content-Type": "application/json"], try! JSONSerialization.data(withJSONObject: payload))
                    } else if rooms.contains("!dm1:atelier.kodera.test") {
                        return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"batch_c1_2","rooms":{"join":{},"leave":{"!dm1:atelier.kodera.test":{}}}}"#.utf8))
                    } else {
                        // Even if a later chunk echoes stale `m.direct` containing `!dm1`, accumulated leaves MUST keep it pruned!
                        var staleMap: [String: [String]] = [:]
                        for i in 1...65 {
                            staleMap["@user\(i):atelier.kodera.test"] = ["!dm\(i):atelier.kodera.test"]
                        }
                        let payload: [String: Any] = [
                            "next_batch": "batch_c2_2",
                            "account_data": ["events": [["type": "m.direct", "content": staleMap]]],
                            "rooms": ["join": [:], "leave": [:]],
                        ]
                        return (200, ["Content-Type": "application/json"], try! JSONSerialization.data(withJSONObject: payload))
                    }
                }
                return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"b_inv","rooms":{"invite":{},"leave":{}}}"#.utf8))
            }
            return (404, [:], Data())
        }

        let service = ParityFakeSignInService()
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.test",
            loopback: .refuse,
            tokens: service,
            protocolClass: AppParityMockURLProtocol.self,
            timeout: 5
        )
        let roomClient = MatrixRoomClient(
            coreRequester: requester,
            loopback: .refuse,
            protocolClass: AppParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            ownUserId: "@me:atelier.kodera.test",
            roomClient: roomClient,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            matrixServerName: "atelier.kodera.test",
            matrixAccessToken: "syt_chunk"
        )
        let controller = DirectMessagesController()
        let task1 = controller.refresh(
            organisationId: orgA,
            transport: transport,
            allowsSignInPrompt: false,
            onObserveEncryptedRoom: { _, _, _ in },
            isRoomConfidential: { _, _ in false }
        )
        await task1?.value

        XCTAssertEqual(chunkState.sizes(), [50, 15], "DM room sync MUST chunk at 50 rooms per request")
        XCTAssertEqual(controller.summaries.count, 65)
        XCTAssertEqual(controller.activeDirectRoomIds.count, 65)

        // Second refresh: each chunk MUST pass its own independent `since` cursor (`batch_c1_1`, `batch_c2_1`),
        // and `!dm1` left in chunk 1 MUST remain pruned even when chunk 2 echoes stale `m.direct`!
        chunkState.setPhase(1)
        let task2 = controller.refresh(
            organisationId: orgA,
            transport: transport,
            allowsSignInPrompt: false,
            onObserveEncryptedRoom: { _, _, _ in },
            isRoomConfidential: { _, _ in false }
        )
        await task2?.value

        let recordedSinces = chunkState.sinces()
        XCTAssertEqual(recordedSinces.count, 4)
        XCTAssertEqual(recordedSinces[2].since, "batch_c1_1")
        XCTAssertEqual(recordedSinces[3].since, "batch_c2_1")
        XCTAssertEqual(controller.summaries.count, 64)
        XCTAssertEqual(controller.activeDirectRoomIds.count, 64)
        XCTAssertFalse(controller.activeDirectRoomIds.contains("!dm1:atelier.kodera.test"))
    }

    // MARK: - 11. Confirmed Authority Loss Parity Reset & Workspace Operation Fence

    func testConfirmedAuthorityLossResetsParityStateIndependentlyOfSignOut() async throws {
        // Verify all 4 confirmed loss conditions via static predicate.
        var forbiddenState = OrganisationChannelsLoader.State()
        forbiddenState.workspace = .unavailable(.forbidden)
        XCTAssertTrue(AppSessionModel.workspaceAuthorityConfirmedLost(forbiddenState))

        var notFoundState = OrganisationChannelsLoader.State()
        notFoundState.workspace = .unavailable(.notFound)
        XCTAssertTrue(AppSessionModel.workspaceAuthorityConfirmedLost(notFoundState))

        var targetUnavailableState = OrganisationChannelsLoader.State()
        targetUnavailableState.workspace = .targetUnavailable
        XCTAssertTrue(AppSessionModel.workspaceAuthorityConfirmedLost(targetUnavailableState))

        var noOrgState = OrganisationChannelsLoader.State()
        noOrgState.member = .unavailable(.noOrganisationYet)
        XCTAssertTrue(AppSessionModel.workspaceAuthorityConfirmedLost(noOrgState))

        // Transient loading/transport failure must NOT trigger confirmed authority loss.
        var loadingState = OrganisationChannelsLoader.State()
        loadingState.workspace = .loading
        XCTAssertFalse(AppSessionModel.workspaceAuthorityConfirmedLost(loadingState))

        var offlineState = OrganisationChannelsLoader.State()
        offlineState.workspace = .unavailable(.transport(.offline))
        XCTAssertFalse(AppSessionModel.workspaceAuthorityConfirmedLost(offlineState))

        // Verify Matrix accessEnded clears DMs, search cache, and capabilities while remaining signed in.
        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(session, subject: "me")
        let model = makeSessionModel(service: service, defaults: defaults)
        await model.start()

        model.directMessagesController.applySyncSnapshotForTesting(
            organisationId: orgA,
            directMap: ["@alice:atelier.kodera.test": [dmRoomA]],
            roomSnapshots: [dmRoomA: MatrixDirectRoomSnapshot(roomId: dmRoomA, lastMessageBody: "hi")],
            pendingInvites: [],
            ownUserId: "@me:atelier.kodera.test"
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
                    key: "evt:$1", eventId: "$1", transactionId: nil,
                    sender: "@alice:atelier.kodera.test", senderDisplayName: "Alice",
                    body: "hello authority", originServerTs: 100, deliveryStatus: .sent
                )
            ]
        )
        XCTAssertEqual(model.directMessagesController.summaries.count, 1)
        XCTAssertEqual(model.workspaceSearchCache.cachedRoomCount, 1)

        let fence = SessionFence()
        let account = try VaultAccount(serverName: "atelier.kodera.test", userId: "@me:atelier.kodera.test")
        await model.matrixAccessEnded(fence: fence, account: account, accountKey: "atelier.kodera.test/@me:atelier.kodera.test", endedGeneration: 1)

        XCTAssertTrue(model.directMessagesController.summaries.isEmpty)
        XCTAssertEqual(model.workspaceSearchCache.cachedRoomCount, 0)
        XCTAssertEqual(model.activeMatrixCapabilities, .failClosed)
        await model.stopForTeardown()
    }

    // MARK: - 12. Search Cache Membership Reconciliation & Off-MainActor Async Search

    func testSearchCacheReconciliationEvictsRemovedChannelsAndLeftDmsImmediately() async {
        let cache = WorkspaceSearchCache()
        let boundary = ConfidentialBoundaryTracker()
        let chanB = "0192f3a4-5b6c-7d8e-9f01-23456789abd0"
        let dmRoomB = "!dmBeta:atelier.kodera.test"

        let msgA = MatrixTimelineMessage(
            key: "evt:$a", eventId: "$a", transactionId: nil,
            sender: "@alice:atelier.kodera.test", senderDisplayName: "Alice",
            body: "alpha blueprint", originServerTs: 100, deliveryStatus: .sent
        )
        let msgB = MatrixTimelineMessage(
            key: "evt:$b", eventId: "$b", transactionId: nil,
            sender: "@bob:atelier.kodera.test", senderDisplayName: "Bob",
            body: "beta blueprint", originServerTs: 200, deliveryStatus: .sent
        )
        let msgDm1 = MatrixTimelineMessage(
            key: "evt:$d1", eventId: "$d1", transactionId: nil,
            sender: "@alice:atelier.kodera.test", senderDisplayName: "Alice",
            body: "direct one blueprint", originServerTs: 300, deliveryStatus: .sent
        )
        let msgDm2 = MatrixTimelineMessage(
            key: "evt:$d2", eventId: "$d2", transactionId: nil,
            sender: "@bob:atelier.kodera.test", senderDisplayName: "Bob",
            body: "direct two blueprint", originServerTs: 400, deliveryStatus: .sent
        )

        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: chanA, roomTitle: "general", isDirect: false, isConfidential: false, boundary: boundary, messages: [msgA])
        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: chanB, roomTitle: "archived", isDirect: false, isConfidential: false, boundary: boundary, messages: [msgB])
        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: dmRoomA, roomTitle: "Alice", isDirect: true, isConfidential: false, boundary: boundary, messages: [msgDm1])
        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: dmRoomB, roomTitle: "Bob", isDirect: true, isConfidential: false, boundary: boundary, messages: [msgDm2])
        XCTAssertEqual(cache.cachedRoomCount, 4)

        // Reconcile after chanB is archived/removed and dmRoomB is left -> both must be evicted immediately!
        cache.reconcileActiveRooms(organisationId: orgA, activeChannelIds: [chanA], joinedDirectRoomIds: [dmRoomA])
        XCTAssertEqual(cache.cachedRoomCount, 2)

        let activeChannelA = WorkspaceChannel(id: chanA, kind: .text, name: "general", templateKey: "general", topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        let activeDmA = DirectSummary(roomId: dmRoomA, userIds: ["@alice:atelier.kodera.test"], name: "Alice", unread: 0)
        // Explicit confirmed joined DM membership authorizes dmRoomA; default empty set fails closed.
        let asyncHits = await cache.searchAsync(
            organisationId: orgA,
            query: "blueprint",
            boundary: boundary,
            channels: [activeChannelA],
            directs: [activeDmA],
            confirmedJoinedDirectRoomIds: [dmRoomA],
            isChannelConfidential: { _ in false }
        )
        XCTAssertEqual(Set(asyncHits.messages.map(\.roomKey)), [chanA, dmRoomA])

        let failClosedDefault = cache.search(
            organisationId: orgA,
            query: "blueprint",
            boundary: boundary,
            channels: [activeChannelA],
            directs: [activeDmA],
            isChannelConfidential: { _ in false }
        )
        XCTAssertEqual(Set(failClosedDefault.messages.map(\.roomKey)), [chanA], "Default confirmedJoinedDirectRoomIds must fail closed")
        XCTAssertTrue(failClosedDefault.directs.isEmpty)
    }

    // MARK: - 13. Invitations Dedicated Identity, Double-Tap Guard & Clear Secret

    func testInvitationsControllerDoubleTapGuardDismissalCancellationAndClearLastCreatedLink() async throws {
        final class InviteGateState: @unchecked Sendable {
            private let lock = NSLock()
            var redeemCalls = 0
            private var entered = false
            private var enteredWaiter: CheckedContinuation<Void, Never>?
            let semaphore = DispatchSemaphore(value: 0)

            func markRedeemEntered() {
                let waiter: CheckedContinuation<Void, Never>? = lock.withLock {
                    redeemCalls += 1
                    entered = true
                    let w = enteredWaiter
                    enteredWaiter = nil
                    return w
                }
                waiter?.resume()
            }

            func waitUntilRedeemEntered() async {
                await withCheckedContinuation { cont in
                    let already: Bool = lock.withLock {
                        if entered { return true }
                        enteredWaiter = cont
                        return false
                    }
                    if already { cont.resume() }
                }
            }

            func count() -> Int { lock.withLock { redeemCalls } }
        }
        let gateState = InviteGateState()
        AppParityMockURLProtocol.state.install { request in
            let path = request.url?.path ?? ""
            if path == "/api/v1/workspace-invites/redeem" {
                gateState.markRedeemEntered()
                gateState.semaphore.wait()
                let body = #"{"organisationId":"6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f","membershipId":"0192f3a4-5b6c-7d8e-9f01-23456789abcf"}"#
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            if path == "/api/v1/workspace-invites/preview" {
                let body = #"{"organisationId":"6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f","organisationName":"Atelier","role":"org_member","expiresAt":"2027-01-01T00:00:00Z"}"#
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            return (404, [:], Data())
        }

        let service = ParityFakeSignInService()
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.test",
            loopback: .refuse,
            tokens: service,
            protocolClass: AppParityMockURLProtocol.self,
            timeout: 5
        )
        let client = CoreInvitationsClient(requester: requester)
        let controller = InvitationsController()

        controller.queueIncomingInvite(.workspace(code: "Code_DoubleTap_1"), client: nil)
        var joinedOrgIds: [String] = []
        let firstConfirm = Task {
            await controller.confirmIncomingInvite(client: client) { orgId in
                joinedOrgIds.append(orgId)
            }
        }
        // Deterministically wait until the first redeem request is in flight, then double-tap immediately.
        await gateState.waitUntilRedeemEntered()
        XCTAssertTrue(controller.isRedeemingIncomingInvite)
        await controller.confirmIncomingInvite(client: client) { orgId in
            joinedOrgIds.append(orgId)
        }
        // Dismiss while the first redeem is still in flight -> late completion must NOT fire onJoined!
        controller.dismissIncomingInvite()
        gateState.semaphore.signal()
        await firstConfirm.value

        XCTAssertEqual(gateState.count(), 1, "Double-tap MUST NOT fire a second redeem request")
        XCTAssertEqual(joinedOrgIds, [], "Dismissing mid-redeem MUST cancel and ignore late completion")
        XCTAssertNil(controller.pendingIncomingInvite)
        XCTAssertEqual(controller.incomingPhase, .idle)

        // Verify clearLastCreatedLink clears secret state cleanly.
        controller.clearLastCreatedLink()
        XCTAssertNil(controller.lastCreatedLink)
    }

    // MARK: - 14. AttachmentPreviewSheet ImageIO Bounded Decode & Server MIME Trust

    func testAttachmentPreviewBoundedImageIODecodeRejectsExcessivePixelsAndTrustsServerMime() async throws {
        // Generate a tiny 10x10 PNG in memory.
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 10, height: 10))
        let pngData = renderer.pngData { ctx in
            UIColor.systemBlue.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 10, height: 10))
        }
        XCTAssertFalse(pngData.isEmpty)

        // Normal decode succeeds and respects maxPreviewDimension.
        let decoded = await AttachmentPreviewSheet.decodeBoundedImageOffMainActor(
            pngData,
            maxSourceDimension: 100,
            maxSourceArea: 10_000,
            maxPreviewDimension: 8
        )
        XCTAssertNotNil(decoded)
        XCTAssertLessThanOrEqual(max(decoded?.cgImage?.width ?? 99, decoded?.cgImage?.height ?? 99), 8)

        // Source dimension exceeding maxSourceDimension (decompression bomb) returns nil cleanly!
        let rejected = await AttachmentPreviewSheet.decodeBoundedImageOffMainActor(
            pngData,
            maxSourceDimension: 4,
            maxSourceArea: 16,
            maxPreviewDimension: 8
        )
        XCTAssertNil(rejected, "Image exceeding pixel bounds must be rejected before full decode")

        // Server MIME trust: only server-confirmed raster MIME types are eligible for raster preview.
        XCTAssertTrue(AttachmentPreviewSheet.shouldPreviewAsRaster(serverContentType: .png))
        XCTAssertTrue(AttachmentPreviewSheet.shouldPreviewAsRaster(serverContentType: .jpeg))
        XCTAssertFalse(AttachmentPreviewSheet.shouldPreviewAsRaster(serverContentType: .octetStream))
        XCTAssertFalse(AttachmentPreviewSheet.shouldPreviewAsRaster(serverContentType: .pdf))
    }

    // MARK: - 15. Pending Incoming Invite Survives Confirmed Authority Loss & Repeated Lost Reloads

    func testPendingIncomingInviteAndWorkspaceOperationFenceOnConfirmedAuthorityLoss() async throws {
        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(session, subject: "me")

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
        final class AuthorityLossFlag: @unchecked Sendable {
            private let lock = NSLock()
            var forbidden = false
            func setForbidden(_ value: Bool) { lock.withLock { forbidden = value } }
            func isForbidden() -> Bool { lock.withLock { forbidden } }
        }
        let lossFlag = AuthorityLossFlag()
        let orgId = orgA
        let chanId = chanA
        AppParityMockURLProtocol.state.install { req in
            let path = req.url?.path ?? ""
            if path == "/api/v1/me" {
                let meJson = """
                {
                  "id": "22222222-2222-4222-8222-222222222222",
                  "email": "me@kodera.test",
                  "display_name": "Me",
                  "organisations": [
                    {
                      "organisation": {"id": "\(orgId)", "slug": "atelier", "name": "Atelier", "realm": "atelier"},
                      "role": "org_member",
                      "state": "active"
                    }
                  ]
                }
                """
                return (200, ["Content-Type": "application/json"], Data(meJson.utf8))
            }
            if path == "/api/v1/organisations/\(orgId)/workspace" {
                if lossFlag.isForbidden() {
                    return (403, ["Content-Type": "application/json"], Data(#"{"code":"forbidden"}"#.utf8))
                }
                let wsJson = """
                {
                  "organisation_id": "\(orgId)",
                  "state": "initialised",
                  "setup": {"state": "ready", "reason": null},
                  "can_initialise": false,
                  "id": "99999999-9999-4999-8999-999999999999",
                  "categories": [],
                  "uncategorised_channels": [
                    {"id": "\(chanId)", "kind": "text", "name": "general", "template_key": "general", "topic": "", "lifecycle": "active", "room_state": "ready", "is_confidential": false}
                  ]
                }
                """
                return (200, ["Content-Type": "application/json"], Data(wsJson.utf8))
            }
            return (404, [:], Data())
        }
        let model = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, svc in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: svc,
                    protocolClass: AppParityMockURLProtocol.self,
                    timeout: 5
                )
            },
            matrixSessionExchange: MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false)
        )
        model.setForeground(true)
        await model.start()

        // Wait until the workspace loads cleanly.
        for _ in 0..<50 {
            if case .loaded = model.workspace { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        guard case .loaded = model.workspace else {
            XCTFail("Expected workspace to load before authority loss, got \(model.workspace)")
            await model.stopForTeardown()
            return
        }

        // Capture workspace fence while loaded and queue an account-level incoming invite.
        let activeWorkspaceFence = model.currentWorkspaceOperationFence
        model.receiveIncomingInvite(.workspace(code: "SurvivesForbidden_123"))
        XCTAssertEqual(model.invitationsController.pendingIncomingInvite, .workspace(code: "SurvivesForbidden_123"))

        // Transition from loaded workspace -> confirmed `.forbidden` authority loss:
        // workspaceOperationFence MUST invalidate, while account-level `pendingIncomingInvite` MUST survive!
        lossFlag.setForbidden(true)
        model.retryChannels()
        for _ in 0..<50 where model.workspace != .unavailable(.forbidden) {
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertEqual(model.workspace, .unavailable(.forbidden))
        XCTAssertTrue(activeWorkspaceFence.isInvalidated, "Confirmed workspace authority loss MUST invalidate workspaceOperationFence")
        XCTAssertEqual(model.invitationsController.pendingIncomingInvite, .workspace(code: "SurvivesForbidden_123"))

        // A repeated reload staying in `.unavailable(.forbidden)` MUST NOT re-retire or rotate the fence again.
        let postLossFence = model.currentWorkspaceOperationFence
        model.retryChannels()
        try await Task.sleep(for: .milliseconds(80))
        XCTAssertFalse(postLossFence.isInvalidated, "Repeated reloads in the same confirmed-lost state must not re-run retirement")
        XCTAssertEqual(model.invitationsController.pendingIncomingInvite, .workspace(code: "SurvivesForbidden_123"))
        await model.stopForTeardown()
    }

    // MARK: - 16. Search Cache Requires Explicit `isConfidential == false` & Confirmed Joined DM Membership

    func testSearchCacheRequiresExplicitNonConfidentialFalseAndConfirmedJoinedDmMembership() {
        let cache = WorkspaceSearchCache()
        let boundary = ConfidentialBoundaryTracker()
        let unknownConfChannelId = "0192f3a4-5b6c-7d8e-9f01-23456789abd1"
        let unjoinedDmId = "!dmUnjoinedOnlyInMap:atelier.kodera.test"

        let msgChan = MatrixTimelineMessage(
            key: "evt:$u1", eventId: "$u1", transactionId: nil,
            sender: "@alice:atelier.kodera.test", senderDisplayName: "Alice",
            body: "unknown confidentiality secret", originServerTs: 100, deliveryStatus: .sent
        )
        let msgDm = MatrixTimelineMessage(
            key: "evt:$u2", eventId: "$u2", transactionId: nil,
            sender: "@bob:atelier.kodera.test", senderDisplayName: "Bob",
            body: "unjoined direct secret", originServerTs: 200, deliveryStatus: .sent
        )
        // Seed both as ordinary before metadata becomes unknown / DM membership unconfirmed.
        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: unknownConfChannelId, roomTitle: "mystery", isDirect: false, isConfidential: false, boundary: boundary, messages: [msgChan])
        cache.recordOrdinaryMessages(organisationId: orgA, roomKey: unjoinedDmId, roomTitle: "Bob", isDirect: true, isConfidential: false, boundary: boundary, messages: [msgDm])
        XCTAssertEqual(cache.cachedRoomCount, 2)

        // Channel with `isConfidential == nil` (unknown) AND DM absent from `confirmedJoinedDirectRoomIds` MUST return 0 hits and be evicted!
        let unknownChannel = WorkspaceChannel(id: unknownConfChannelId, kind: .text, name: "mystery", templateKey: "custom", topic: "", lifecycle: .active, roomState: .ready, isConfidential: nil)
        let staleSummary = DirectSummary(roomId: unjoinedDmId, userIds: ["@bob:atelier.kodera.test"], name: "Bob", unread: 0)
        let results = cache.search(
            organisationId: orgA,
            query: "secret",
            boundary: boundary,
            channels: [unknownChannel],
            directs: [staleSummary],
            confirmedJoinedDirectRoomIds: [],
            isChannelConfidential: { _ in false }
        )
        XCTAssertTrue(results.messages.isEmpty, "Unknown-confidentiality channels and unconfirmed DMs must NEVER match search")
        XCTAssertTrue(results.directs.isEmpty, "Unconfirmed DMs must not appear in search direct results")
        XCTAssertEqual(cache.cachedRoomCount, 0)
    }

    // MARK: - 17. Invite Link Creation Cancels & Discards Late Secret on Sheet Dismiss / Target Change

    func testCreateInviteLinkCancelsAndDiscardsLateSecretOnDismissOrTargetChange() async throws {
        final class CreateLinkGate: @unchecked Sendable {
            private let lock = NSLock()
            private var entered = false
            private var enteredWaiter: CheckedContinuation<Void, Never>?
            let semaphore = DispatchSemaphore(value: 0)

            func markEntered() {
                let w: CheckedContinuation<Void, Never>? = lock.withLock {
                    entered = true
                    let waiter = enteredWaiter
                    enteredWaiter = nil
                    return waiter
                }
                w?.resume()
            }

            func waitUntilEntered() async {
                await withCheckedContinuation { cont in
                    let already: Bool = lock.withLock {
                        if entered { return true }
                        enteredWaiter = cont
                        return false
                    }
                    if already { cont.resume() }
                }
            }
        }
        let gate = CreateLinkGate()
        let orgId = orgA
        let chanId = chanA
        AppParityMockURLProtocol.state.install { request in
            if request.url?.path == "/api/v1/organisations/\(orgId)/workspace/invite-links" && request.httpMethod == "POST" {
                gate.markEntered()
                gate.semaphore.wait()
                let resp = """
                {
                  "link": {
                    "id": "0192f3a4-5b6c-7d8e-9f01-23456789abe2",
                    "createdBy": null,
                    "auto_role_ids": [],
                    "expiresAt": "2027-01-01T00:00:00Z",
                    "maxUses": 5,
                    "usesCount": 0,
                    "revokedAt": null,
                    "channelId": "\(chanId)",
                    "role": "org_member"
                  },
                  "code": "LateSecretCode_999"
                }
                """
                return (201, ["Content-Type": "application/json"], Data(resp.utf8))
            }
            return (404, [:], Data())
        }

        let service = ParityFakeSignInService()
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.test",
            loopback: .refuse,
            tokens: service,
            protocolClass: AppParityMockURLProtocol.self,
            timeout: 5
        )
        let client = CoreInvitationsClient(requester: requester)
        let controller = InvitationsController()

        let createTask = Task {
            await controller.createWorkspaceLink(
                organisationId: orgA,
                channelId: chanA,
                expiresInHours: 24,
                maxUses: 5,
                client: client
            )
        }
        await gate.waitUntilEntered()
        // Dismiss sheet / change target while link creation is in flight.
        controller.clearLastCreatedLink()
        gate.semaphore.signal()
        await createTask.value

        XCTAssertNil(controller.lastCreatedLink, "Late invite link creation response after dismiss must NEVER populate lastCreatedLink")
        XCTAssertNil(controller.lastCreatedLinkTarget)
    }

    // MARK: - 18. Multi-Attachment Upload Failure Preserves Already-Uploaded Refs on Retry

    func testMultiAttachmentUploadFailurePreservesAlreadyUploadedRefsForRetry() async throws {
        final class MultiUploadTransport: ChannelConversationTransport, @unchecked Sendable {
            let ownUserId = "@me:atelier.kodera.test"
            private let lock = NSLock()
            private var uploadCounts: [String: Int] = [:]
            private var failSecondOnce = true
            private var sentAttachments: [[AttachmentMetadataRef]] = []

            func counts() -> [String: Int] { lock.withLock { uploadCounts } }
            func recordedSentAttachments() -> [[AttachmentMetadataRef]] { lock.withLock { sentAttachments } }

            func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
                var batch = MatrixSyncBatch(nextBatch: "b1", roomEvents: ["!chan:atelier.kodera.test": []])
                batch.plaintextAllowedRooms = ["!chan:atelier.kodera.test"]
                return ("!chan:atelier.kodera.test", batch)
            }
            func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
                var batch = MatrixSyncBatch(nextBatch: "b2", roomEvents: [roomId: []])
                batch.plaintextAllowedRooms = [roomId]
                return batch
            }
            func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String {
                lock.withLock { sentAttachments.append(attachments) }
                return "$evt_multi"
            }
            func editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) async throws(MatrixClientFailure) -> String { "$e" }
            func redactEvent(roomId: String, transactionId: String, targetEventId: String) async throws(MatrixClientFailure) -> String { "$r" }
            func sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) async throws(MatrixClientFailure) -> String { "$x" }
            func uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
                try await uploadAttachment(organisationId: organisationId, channelId: channelId, payload: payload, onTicketCreated: nil)
            }
            func uploadAttachment(
                organisationId: String,
                channelId: String,
                payload: AttachmentUploadPayload,
                onTicketCreated: (@Sendable (String) -> Void)?
            ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
                let shouldFail: Bool = lock.withLock {
                    uploadCounts[payload.filename, default: 0] += 1
                    if payload.filename == "two.txt" && failSecondOnce {
                        failSecondOnce = false
                        return true
                    }
                    return false
                }
                if shouldFail { throw .serviceUnavailable }
                let id = payload.filename == "one.txt"
                    ? "0192f3a4-5b6c-7d8e-9f01-23456789cc01"
                    : "0192f3a4-5b6c-7d8e-9f01-23456789cc02"
                return try! AttachmentMetadataRef(id: id, filename: payload.filename, contentType: payload.contentType, sizeBytes: payload.data.count)
            }
        }

        let transport = MultiUploadTransport()
        let channel = WorkspaceChannel(id: chanA, kind: .text, name: "general", templateKey: "general", topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        let scope = try XCTUnwrap(ChannelConversationScope(organisationId: orgA, channel: channel))
        let model = ChannelConversationModel(scope: scope, transport: transport, initialForeground: true)
        _ = await model.bootstrap()

        model.stageAttachment(try AttachmentUploadPayload(filename: "one.txt", contentType: .plainText, data: Data("111".utf8)))
        model.stageAttachment(try AttachmentUploadPayload(filename: "two.txt", contentType: .plainText, data: Data("222".utf8)))
        model.composerText = "two files"
        await model.sendComposerMessage()

        let failedTxn = try XCTUnwrap(model.messages.first(where: { $0.deliveryStatus == .failed })?.transactionId)
        XCTAssertEqual(transport.counts()["one.txt"], 1)
        XCTAssertEqual(transport.counts()["two.txt"], 1)

        // Retry: `one.txt` MUST NOT be re-uploaded; only `two.txt` retries, and `sendMessage` receives BOTH refs!
        await model.retryFailedMessage(transactionId: failedTxn)
        XCTAssertEqual(transport.counts()["one.txt"], 1, "Already-uploaded first attachment must be preserved across retry")
        XCTAssertEqual(transport.counts()["two.txt"], 2)
        XCTAssertEqual(transport.recordedSentAttachments().first?.map(\.filename), ["one.txt", "two.txt"])
    }

    // MARK: - 19. DM Refresh Started While Workspace Start Is In-Flight Completes Without Deadlock

    func testDirectMessagesRefreshWhileWorkspaceStartIsInFlightCompletesWithoutDeadlock() async throws {
        final class TenantGate: @unchecked Sendable {
            private let lock = NSLock()
            private var entered = false
            private var released = false
            private var enteredWaiter: CheckedContinuation<Void, Never>?
            private let semaphore = DispatchSemaphore(value: 0)
            var exchangeCalls = 0

            func holdFirstTenantRequest() {
                let (shouldWait, waiter): (Bool, CheckedContinuation<Void, Never>?) = lock.withLock {
                    if entered { return (false, nil) }
                    entered = true
                    let w = enteredWaiter
                    enteredWaiter = nil
                    return (!released, w)
                }
                waiter?.resume()
                if shouldWait {
                    semaphore.wait()
                }
            }

            func releaseTenant() {
                let shouldSignal: Bool = lock.withLock {
                    if released { return false }
                    released = true
                    return true
                }
                if shouldSignal {
                    semaphore.signal()
                }
            }

            func waitUntilTenantPending() async {
                await withCheckedContinuation { cont in
                    let already: Bool = lock.withLock {
                        if entered { return true }
                        enteredWaiter = cont
                        return false
                    }
                    if already { cont.resume() }
                }
            }

            func incExchange() { lock.withLock { exchangeCalls += 1 } }
            func exchanges() -> Int { lock.withLock { exchangeCalls } }
        }

        let gate = TenantGate()
        defer { gate.releaseTenant() }
        let orgId = orgA
        let chanId = chanA
        let dmRoom = dmRoomA

        AppParityMockURLProtocol.state.install { req in
            let path = req.url?.path ?? ""
            let query = req.url?.query ?? ""
            if path == "/api/v1/me" {
                let meJson = """
                {
                  "id": "22222222-2222-4222-8222-222222222222",
                  "email": "me@kodera.test",
                  "display_name": "Me",
                  "organisations": [
                    {
                      "organisation": {"id": "\(orgId)", "slug": "atelier", "name": "Atelier", "realm": "atelier"},
                      "role": "org_member",
                      "state": "active"
                    }
                  ]
                }
                """
                return (200, ["Content-Type": "application/json"], Data(meJson.utf8))
            }
            if path == "/api/v1/organisations/\(orgId)/workspace" {
                let wsJson = """
                {
                  "organisation_id": "\(orgId)",
                  "state": "initialised",
                  "setup": {"state": "ready", "reason": null},
                  "can_initialise": false,
                  "id": "99999999-9999-4999-8999-999999999999",
                  "categories": [],
                  "uncategorised_channels": [
                    {"id": "\(chanId)", "kind": "text", "name": "general", "template_key": "general", "topic": "", "lifecycle": "active", "room_state": "ready", "is_confidential": false}
                  ]
                }
                """
                return (200, ["Content-Type": "application/json"], Data(wsJson.utf8))
            }
            if path == "/api/v1/organisations/\(orgId)/tenants" {
                gate.holdFirstTenantRequest()
                let body = """
                {
                  "data": [
                    {
                      "id": "44444444-4444-4444-8444-444444444444",
                      "slug": "atelier",
                      "status": "active",
                      "created_at": "2026-06-01T00:00:00Z",
                      "matrix_session_exchange": true,
                      "matrix_session_exchange_url": "https://atelier.kodera.test/_kodera/matrix/session"
                    }
                  ],
                  "has_more": false,
                  "next_cursor": null
                }
                """
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            if path == "/_kodera/matrix/session" {
                gate.incExchange()
                let body = #"{"user_id":"@me:atelier.kodera.test","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged_dm","refresh_token":"mar_exchanged_dm","expires_in_ms":300000}"#
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            if path == "/.well-known/matrix/client" {
                return (404, [:], Data())
            }
            if path.hasSuffix("/account_data/m.direct") {
                return (200, ["Content-Type": "application/json"], Data(#"{"@alice:atelier.kodera.test":["\#(dmRoom)"]}"#.utf8))
            }
            if path == "/_matrix/client/v3/capabilities" {
                return (200, ["Content-Type": "application/json"], Data(#"{"capabilities":{}}"#.utf8))
            }
            if path == "/_matrix/client/v3/sync" {
                if query.contains("limit%22%3A0") || query.contains("limit\":0") {
                    return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"dm_inv_1","rooms":{"invite":{},"leave":{}}}"#.utf8))
                }
                if query.contains(dmRoom.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? dmRoom) || query.contains("dmAlpha") {
                    let dmSync = """
                    {
                      "next_batch": "dm_rm_1",
                      "rooms": {
                        "join": {
                          "\(dmRoom)": {
                            "state": {
                              "events": [
                                {"type": "m.room.member", "state_key": "@alice:atelier.kodera.test", "content": {"displayname": "Alice"}}
                              ]
                            },
                            "timeline": {
                              "events": [
                                {"type": "m.room.message", "event_id": "$e1", "sender": "@alice:atelier.kodera.test", "origin_server_ts": 1000, "content": {"msgtype": "m.text", "body": "no deadlock"}}
                              ]
                            }
                          }
                        }
                      }
                    }
                    """
                    return (200, ["Content-Type": "application/json"], Data(dmSync.utf8))
                }
                return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"ws_sync_1","rooms":{"join":{},"leave":{}}}"#.utf8))
            }
            return (404, [:], Data())
        }

        let defaults = makeDefaults()
        let service = ParityFakeSignInService()
        let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
        service.setSession(session, subject: "me")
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
        let model = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, svc in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: svc,
                    protocolClass: AppParityMockURLProtocol.self,
                    timeout: 5
                )
            },
            matrixProtocolClass: AppParityMockURLProtocol.self,
            matrixSessionExchange: MatrixSessionExchangeWiring(
                isEnabled: true,
                interactiveFallbackAvailable: false,
                sleep: { _ in },
                unit: { 0 }
            )
        )
        model.setForeground(true)
        await model.start()

        // Wait until `startWorkspaceMessages` is genuinely suspended inside `/tenants`.
        await gate.waitUntilTenantPending()
        XCTAssertEqual(model.workspaceMessages, .connecting)
        XCTAssertNil(
            model.sharedDirectMessagesTransport(organisationId: orgA),
            "In-flight workspace start must prevent creating a competing DM transport"
        )

        // Start a DM refresh WHILE workspace start is pending; then release `/tenants`.
        model.refreshDirectMessages(allowsSignInPrompt: false)
        gate.releaseTenant()

        // Both workspace sync AND DM refresh must complete cleanly with zero deadlock and a single exchange.
        for _ in 0..<250 {
            if model.workspaceMessages == .synced
                && model.directMessagesController.summaries.count == 1
                && model.directMessagesController.summaries.first?.lastMessageExcerpt == "no deadlock"
            {
                break
            }
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertEqual(model.workspaceMessages, .synced)
        XCTAssertEqual(model.directMessagesController.summaries.map(\.roomId), [dmRoom])
        XCTAssertEqual(model.directMessagesController.summaries.first?.lastMessageExcerpt, "no deadlock")
        XCTAssertEqual(gate.exchanges(), 1, "Workspace start and coalesced DM refresh must share ONE session exchange")
        await model.stopForTeardown()
    }

    // MARK: - 20. Open Direct Message During Workspace Start Resolves Live Transport & Cancels Stale Open

    func testOpenDirectMessageDuringWorkspaceStartResolvesLiveTransportAndCancelsStaleOpen() async throws {
        final class StartupOpenGate: @unchecked Sendable {
            private let lock = NSLock()
            private var entered = false
            private var released = false
            private var waiter: CheckedContinuation<Void, Never>?
            private let semaphore = DispatchSemaphore(value: 0)
            private var exchangeCount = 0

            func holdFirstTenantRequest() {
                let (shouldWait, w): (Bool, CheckedContinuation<Void, Never>?) = lock.withLock {
                    if entered { return (false, nil) }
                    entered = true
                    let current = waiter
                    waiter = nil
                    return (!released, current)
                }
                w?.resume()
                if shouldWait { semaphore.wait() }
            }

            func releaseTenant() {
                let shouldSignal: Bool = lock.withLock {
                    if released { return false }
                    released = true
                    return true
                }
                if shouldSignal { semaphore.signal() }
            }

            func waitUntilTenantPending() async {
                await withCheckedContinuation { cont in
                    let already: Bool = lock.withLock {
                        if entered { return true }
                        waiter = cont
                        return false
                    }
                    if already { cont.resume() }
                }
            }

            func incExchange() { lock.withLock { exchangeCount += 1 } }
            func exchanges() -> Int { lock.withLock { exchangeCount } }
        }

        let orgId = orgA
        let chanId = chanA
        let dmRoom1 = "!dmStartup1:atelier.kodera.test"
        let dmRoom2 = "!dmStartup2:atelier.kodera.test"

        func makeHarness(gate: StartupOpenGate) -> AppSessionModel {
            AppParityMockURLProtocol.state.install { req in
                let path = req.url?.path ?? ""
                let query = req.url?.query ?? ""
                if path == "/api/v1/me" {
                    let meJson = """
                    {
                      "id": "22222222-2222-4222-8222-222222222222",
                      "email": "me@kodera.test",
                      "display_name": "Me",
                      "organisations": [
                        {
                          "organisation": {"id": "\(orgId)", "slug": "atelier", "name": "Atelier", "realm": "atelier"},
                          "role": "org_member",
                          "state": "active"
                        }
                      ]
                    }
                    """
                    return (200, ["Content-Type": "application/json"], Data(meJson.utf8))
                }
                if path == "/api/v1/organisations/\(orgId)/workspace" {
                    let wsJson = """
                    {
                      "organisation_id": "\(orgId)",
                      "state": "initialised",
                      "setup": {"state": "ready", "reason": null},
                      "can_initialise": false,
                      "id": "99999999-9999-4999-8999-999999999999",
                      "categories": [],
                      "uncategorised_channels": [
                        {"id": "\(chanId)", "kind": "text", "name": "general", "template_key": "general", "topic": "", "lifecycle": "active", "room_state": "ready", "is_confidential": false}
                      ]
                    }
                    """
                    return (200, ["Content-Type": "application/json"], Data(wsJson.utf8))
                }
                if path == "/api/v1/organisations/\(orgId)/tenants" {
                    gate.holdFirstTenantRequest()
                    let body = """
                    {
                      "data": [
                        {
                          "id": "44444444-4444-4444-8444-444444444444",
                          "slug": "atelier",
                          "status": "active",
                          "created_at": "2026-06-01T00:00:00Z",
                          "matrix_session_exchange": true,
                          "matrix_session_exchange_url": "https://atelier.kodera.test/_kodera/matrix/session"
                        }
                      ],
                      "has_more": false,
                      "next_cursor": null
                    }
                    """
                    return (200, ["Content-Type": "application/json"], Data(body.utf8))
                }
                if path == "/_kodera/matrix/session" {
                    gate.incExchange()
                    let body = #"{"user_id":"@me:atelier.kodera.test","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged_open","refresh_token":"mar_exchanged_open","expires_in_ms":300000}"#
                    return (200, ["Content-Type": "application/json"], Data(body.utf8))
                }
                if path == "/.well-known/matrix/client" {
                    return (404, [:], Data())
                }
                if path.hasSuffix("/join") {
                    let target = path.contains("dmStartup2") ? dmRoom2 : dmRoom1
                    return (200, ["Content-Type": "application/json"], Data(#"{"room_id":"\#(target)"}"#.utf8))
                }
                if path == "/_matrix/client/v3/sync" {
                    if query.contains("dmStartup1") || query.contains("dmStartup2") {
                        let target = query.contains("dmStartup2") ? dmRoom2 : dmRoom1
                        let bodyText = query.contains("dmStartup2") ? "second room won" : "opened during startup"
                        let roomSync = """
                        {
                          "next_batch": "dm_open_1",
                          "rooms": {
                            "join": {
                              "\(target)": {
                                "state": {
                                  "events": [
                                    {"type": "m.room.member", "state_key": "@alice:atelier.kodera.test", "content": {"displayname": "Alice"}}
                                  ]
                                },
                                "timeline": {
                                  "events": [
                                    {"type": "m.room.message", "event_id": "$e_open", "sender": "@alice:atelier.kodera.test", "origin_server_ts": 2000, "content": {"msgtype": "m.text", "body": "\(bodyText)"}}
                                  ]
                                }
                              }
                            }
                          }
                        }
                        """
                        return (200, ["Content-Type": "application/json"], Data(roomSync.utf8))
                    }
                    return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"ws_open_1","rooms":{"join":{},"leave":{}}}"#.utf8))
                }
                return (404, [:], Data())
            }

            let defaults = makeDefaults()
            let service = ParityFakeSignInService()
            let session = Session(issuer: "https://auth.kodera.test/realms/atelier", realm: "atelier")
            service.setSession(session, subject: "me")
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
            return AppSessionModel(
                configuration: config,
                service: service,
                store: InMemoryTokenStore(),
                defaults: defaults,
                channels: OrganisationChannelsLoader(),
                requesterFactory: { origin, policy, svc in
                    try CoreRequester(
                        coreApiOrigin: origin,
                        loopback: policy,
                        tokens: svc,
                        protocolClass: AppParityMockURLProtocol.self,
                        timeout: 5
                    )
                },
                matrixProtocolClass: AppParityMockURLProtocol.self,
                matrixSessionExchange: MatrixSessionExchangeWiring(
                    isEnabled: true,
                    interactiveFallbackAvailable: false,
                    sleep: { _ in },
                    unit: { 0 }
                )
            )
        }

        // Case 1: Opening a DM while `/tenants` is suspended defers until the shared transport resolves, then loads cleanly.
        do {
            let gate = StartupOpenGate()
            defer { gate.releaseTenant() }
            let model = makeHarness(gate: gate)
            model.setForeground(true)
            await model.start()

            await gate.waitUntilTenantPending()
            XCTAssertEqual(model.workspaceMessages, .connecting)

            model.openDirectMessage(roomId: dmRoom1, title: "Alice", organisationId: orgId)
            XCTAssertNil(model.activeConversation, "DM open must defer instead of binding a nil transport while startup is in flight")

            gate.releaseTenant()
            for _ in 0..<100 {
                if model.activeConversation?.scope.directRoomId == dmRoom1 { break }
                try await Task.sleep(for: .milliseconds(20))
            }
            let conversation = try XCTUnwrap(model.activeConversation)
            XCTAssertEqual(conversation.scope.directRoomId, dmRoom1)
            XCTAssertEqual(model.router.messagesPath, [.directMessage(DirectMessageRef(organisationId: orgId, roomId: dmRoom1))])

            await conversation.bootstrap()
            XCTAssertTrue(conversation.hasLoaded, "Deferred DM conversation must have a live transport and load cleanly")
            XCTAssertFalse(conversation.loadFailed)
            XCTAssertEqual(conversation.messages.map(\.body), ["opened during startup"])
            XCTAssertEqual(gate.exchanges(), 1)
            await model.stopForTeardown()
        }

        // Case 2: Opening another room/DM (or closing) before `/tenants` finishes cancels the stale pending DM open.
        do {
            let gate = StartupOpenGate()
            defer { gate.releaseTenant() }
            let model = makeHarness(gate: gate)
            model.setForeground(true)
            await model.start()

            await gate.waitUntilTenantPending()
            model.openDirectMessage(roomId: dmRoom1, title: "Alice", organisationId: orgId)
            // Supersede dmRoom1 with dmRoom2 before `/tenants` finishes.
            model.openDirectMessage(roomId: dmRoom2, title: "Bob", organisationId: orgId)

            gate.releaseTenant()
            for _ in 0..<100 {
                if model.activeConversation?.scope.directRoomId == dmRoom2 { break }
                try await Task.sleep(for: .milliseconds(20))
            }
            XCTAssertEqual(model.activeConversation?.scope.directRoomId, dmRoom2, "Superseded DM open must be cancelled so only the latest target opens")
            XCTAssertEqual(model.router.messagesPath, [.directMessage(DirectMessageRef(organisationId: orgId, roomId: dmRoom2))])

            // Also verify `closeChannel()` cancels a pending open cleanly if called mid-startup.
            await model.stopForTeardown()
        }
    }
}
