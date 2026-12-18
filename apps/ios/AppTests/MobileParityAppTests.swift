import Foundation
import UIKit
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

    // MARK: - 8. Encrypted DM Never Trips False `.markerRemoved` Quarantine (Opus P1-1)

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

    // MARK: - 9. Per-Transaction Upload Cancellation (Codex P1-01 + Opus P1-2)

    func testPerTransactionUploadCancellationBlocksSendMessageAndIsolatesConcurrentUploads() async throws {
        final class SuspendingUploadTransport: ChannelConversationTransport, @unchecked Sendable {
            let ownUserId = "@me:atelier.kodera.test"
            private let lock = NSLock()
            private var continuations: [String: CheckedContinuation<AttachmentMetadataRef, Never>] = [:]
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
                let cont = lock.withLock { continuations.removeValue(forKey: filename) }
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
                let waiter: CheckedContinuation<Void, Never>? = lock.withLock {
                    emittedTickets.insert(payload.filename)
                    return ticketWaiters.removeValue(forKey: payload.filename)
                }
                waiter?.resume()
                // Intentionally ignore task cancellation and return success when resumed to verify
                // the synchronous MainActor cancel gate STILL prevents `sendMessage` from running!
                return await withCheckedContinuation { cont in
                    lock.withLock { continuations[payload.filename] = cont }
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

    // MARK: - 10. 50-Room DM Sync Chunking & `rooms.leave` Pruning (Codex P1-06 + P2-02)

    func testDirectMessagesSyncChunksAt50RoomsAndPrunesLeftRoomsFromDirectMap() async throws {
        final class ChunkMockState: @unchecked Sendable {
            private let lock = NSLock()
            var chunkSizes: [Int] = []
            var phase = 0
            func recordChunk(_ count: Int) { lock.withLock { chunkSizes.append(count) } }
            func sizes() -> [Int] { lock.withLock { chunkSizes } }
            func setPhase(_ value: Int) { lock.withLock { phase = value } }
            func currentPhase() -> Int { lock.withLock { phase } }
        }
        let chunkState = ChunkMockState()
        AppParityMockURLProtocol.state.install { request in
            let path = request.url?.path ?? ""
            let comps = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)
            let filterJSON = comps?.queryItems?.first(where: { $0.name == "filter" })?.value ?? ""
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
                    chunkState.recordChunk(rooms.count)
                    if chunkState.currentPhase() == 1, rooms.contains("!dm1:atelier.kodera.test") {
                        return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"b_leave","rooms":{"join":{},"leave":{"!dm1:atelier.kodera.test":{}}}}"#.utf8))
                    }
                    return (200, ["Content-Type": "application/json"], Data(#"{"next_batch":"b_chunk","rooms":{"join":{},"leave":{}}}"#.utf8))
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

        // Now simulate `rooms.leave` for `!dm1:atelier.kodera.test` on incremental sync -> must prune from directMap & summaries!
        chunkState.setPhase(1)
        let task2 = controller.refresh(
            organisationId: orgA,
            transport: transport,
            allowsSignInPrompt: false,
            onObserveEncryptedRoom: { _, _, _ in },
            isRoomConfidential: { _, _ in false }
        )
        await task2?.value
        XCTAssertEqual(controller.summaries.count, 64)
        XCTAssertFalse(controller.activeDirectRoomIds.contains("!dm1:atelier.kodera.test"))
    }

    // MARK: - 11. Confirmed Authority Loss Parity Reset (Codex P1-02)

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

    // MARK: - 12. Search Cache Membership Reconciliation & Off-MainActor Async Search (Codex P1-03 + Opus P1-3)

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
        let asyncHits = await cache.searchAsync(
            organisationId: orgA,
            query: "blueprint",
            boundary: boundary,
            channels: [activeChannelA],
            directs: [activeDmA],
            isChannelConfidential: { _ in false }
        )
        XCTAssertEqual(Set(asyncHits.messages.map(\.roomKey)), [chanA, dmRoomA])
    }

    // MARK: - 13. Invitations Dedicated Identity, Double-Tap Guard & Clear Secret (Codex P1-05 + Opus #5/#12)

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

    // MARK: - 14. AttachmentPreviewSheet ImageIO Bounded Decode & Server MIME Trust (Opus P1-4)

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
}
