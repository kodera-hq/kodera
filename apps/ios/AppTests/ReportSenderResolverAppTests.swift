import Foundation
import XCTest
import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// End-to-end tests for B10 Matrix-sender-to-membership resolution inside `AppSessionModel` and
/// `ChannelConversationModel`. Kept in a dedicated test class because `AppSessionModelTests` has a
/// closed method list enforced by `scripts/ci/validate-app-session-results.py`.
@MainActor
final class ReportSenderResolverAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelAId = "33333333-3333-4333-8333-333333333333"
    private let channelBId = "33333333-3333-4333-8333-333333333334"
    private let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private let issuer = "https://auth.kodera.test/realms/atelier"
    private let alice = "@alice:atelier.kodera.test"
    private let bob = "@bob:atelier.kodera.test"
    private let foreign = "@guest:external.example"
    private let redactedOnly = "@redacted:atelier.kodera.test"
    private let aliceMembershipId = UUID(uuidString: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")!
    private let bobMembershipId = UUID(uuidString: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")!

    private var ownUserId: String { "@\(subject):atelier.kodera.test" }

    private struct Harness {
        let model: AppSessionModel
        let scenario: ReportResolverScenario
        let defaults: UserDefaults
        let defaultsSuite: String
        let channelA: WorkspaceChannel
        let channelB: WorkspaceChannel
    }

    override func tearDown() {
        ReportResolverProtocol.install(nil)
        super.tearDown()
    }

    private func makeSignedInHarness(
        configure: (ReportResolverScenario) -> Void = { _ in }
    ) async throws -> Harness {
        let scenario = ReportResolverScenario(
            organisationId: orgId,
            channelAId: channelAId,
            channelBId: channelBId,
            subject: subject
        )
        configure(scenario)
        ReportResolverProtocol.install(scenario)

        let defaultsSuite = "io.kodera.tests.report-resolver.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defaults.removePersistentDomain(forName: defaultsSuite)
        defaults.set(true, forKey: FirstLaunch.markerKey)
        addTeardownBlock { defaults.removePersistentDomain(forName: defaultsSuite) }

        let appConfig = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        let signInConfig = try XCTUnwrap(appConfig.signIn)
        let store = InMemoryTokenStore()
        let backend = ReportResolverAuthBackend(subject: subject)
        let service = KoderaSignInService(configuration: signInConfig, store: store, backend: backend)
        let wiring = MatrixSessionExchangeWiring(
            isEnabled: true,
            interactiveFallbackAvailable: false,
            sleep: { _ in },
            unit: { 0 }
        )
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let model = AppSessionModel(
            configuration: appConfig,
            service: service,
            store: store,
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, svc in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: svc,
                    protocolClass: ReportResolverProtocol.self,
                    timeout: 5
                )
            },
            sessionVault: vault,
            matrixProtocolClass: ReportResolverProtocol.self,
            matrixSessionExchange: wiring
        )
        addTeardownBlock { [model] in
            await model.stopForTeardown()
        }

        model.setForeground(true)
        model.handleScenePhase(.active)
        await model.start()
        model.signIn(issuer: issuer)
        await model.signInTask?.value
        try await until("workspace loaded and synced") {
            if case .loaded = model.workspace, model.workspaceMessages == .synced { return true }
            return false
        }
        guard case let .loaded(snapshot) = model.workspace else {
            XCTFail("workspace not loaded")
            throw CancellationError()
        }
        let categories = snapshot.categories.flatMap { $0.channels }
        let channels = categories + snapshot.uncategorisedChannels
        let channelA = try XCTUnwrap(channels.first(where: { $0.id == channelAId }))
        let channelB = try XCTUnwrap(channels.first(where: { $0.id == channelBId }))
        return Harness(
            model: model,
            scenario: scenario,
            defaults: defaults,
            defaultsSuite: defaultsSuite,
            channelA: channelA,
            channelB: channelB
        )
    }

    private func until(_ what: String, timeout: TimeInterval = 5, _ condition: () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() {
            guard Date() < deadline else {
                XCTFail("timed out: \(what)")
                throw CancellationError()
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    private func messageEvent(id: String, sender: String, body: String, ts: Int64) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(
            type: "m.room.message",
            eventId: id,
            sender: sender,
            originServerTs: ts,
            msgtype: "m.text",
            body: body
        )
    }

    private func redactionEvent(id: String, sender: String, target: String, ts: Int64) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(
            type: "m.room.redaction",
            eventId: id,
            sender: sender,
            originServerTs: ts,
            redactsEventId: target
        )
    }

    // MARK: Tests

    func testAutomaticResolutionEnablesReportSubmissionAndFailsClosedForOmittedSelfAndRedacted() async throws {
        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolvedMembers([alice: aliceMembershipId])
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loaded = await conversation.bootstrap()
        XCTAssertTrue(loaded)

        conversation.ingestExternalEvents([
            messageEvent(id: "$e1", sender: ownUserId, body: "Own message", ts: 100),
            messageEvent(id: "$e2", sender: alice, body: "Hello from Alice", ts: 200),
            messageEvent(id: "$e3", sender: foreign, body: "Hello from external", ts: 300),
            messageEvent(id: "$e4", sender: redactedOnly, body: "Soon redacted", ts: 400),
            redactionEvent(id: "$e5", sender: redactedOnly, target: "$e4", ts: 401)
        ])

        let aliceMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$e2" }))
        let foreignMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$e3" }))
        let ownMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$e1" }))
        let redactedMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$e4" }))

        try await until("alice sender resolved") {
            harness.model.reportSubmission(for: aliceMessage) != nil
        }

        // Verify exact resolve-senders request contract: no Idempotency-Key, self & redacted excluded.
        let calls = harness.scenario.resolveCalls
        XCTAssertEqual(calls.count, 1)
        let firstCall = try XCTUnwrap(calls.first)
        XCTAssertEqual(firstCall.path, "/api/v1/organisations/\(orgId)/workspace/reports/resolve-senders")
        XCTAssertNil(firstCall.idempotencyKey)
        XCTAssertEqual(firstCall.channelId, channelAId)
        XCTAssertEqual(firstCall.matrixUserIds, [alice, foreign])
        XCTAssertFalse(firstCall.matrixUserIds.contains(ownUserId))
        XCTAssertFalse(firstCall.matrixUserIds.contains(redactedOnly))

        // Omitted foreign sender, self sender, and redacted sender stay fail-closed.
        XCTAssertNil(harness.model.reportSubmission(for: foreignMessage))
        XCTAssertNil(harness.model.reportSubmission(for: ownMessage))
        XCTAssertNil(harness.model.reportSubmission(for: redactedMessage))

        // Opening the action menu on already-settled omitted sender must not spin-loop.
        harness.model.resolveReportSenderIfNeeded(for: foreignMessage)
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(harness.scenario.resolveCalls.count, 1)

        // Submitting the report uses the verified membership UUID and succeeds.
        let submit = try XCTUnwrap(harness.model.reportSubmission(for: aliceMessage))
        let reportKey = UUID(uuidString: "cccccccc-cccc-4ccc-8ccc-cccccccccccc")!
        let result = await submit("Spam: unsolicited link", reportKey)
        guard case let .success(receipt) = result else {
            return XCTFail("expected report submission success, got \(result)")
        }
        XCTAssertEqual(receipt.membershipId, aliceMembershipId)
        XCTAssertEqual(receipt.status, .open)
        let reportBody = try XCTUnwrap(harness.scenario.lastReportRequest)
        XCTAssertEqual(reportBody["membershipId"], aliceMembershipId.uuidString.lowercased())
        XCTAssertEqual(reportBody["channelId"], channelAId)
        XCTAssertEqual(reportBody["eventId"], "$e2")
        XCTAssertEqual(reportBody["reason"], "Spam: unsolicited link")

        // Verify strictly memory-only cache: nothing persisted into UserDefaults.
        let persistedDump = String(describing: harness.defaults.dictionaryRepresentation())
        XCTAssertFalse(persistedDump.contains(aliceMembershipId.uuidString.lowercased()))
        XCTAssertFalse(persistedDump.contains(alice))
    }

    func testConversationSwitchAndCloseWipeCacheAndFenceStaleInFlightReplies() async throws {
        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolvedMembers([alice: aliceMembershipId])
            scenario.holdResolveSenders()
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversationA = try XCTUnwrap(harness.model.activeConversation)
        let loadedA = await conversationA.bootstrap()
        XCTAssertTrue(loadedA)

        conversationA.ingestExternalEvents([
            messageEvent(id: "$a1", sender: alice, body: "In channel A", ts: 100)
        ])
        try await until("channel A resolve-senders in flight") {
            harness.scenario.resolveCalls.count == 1
        }
        let aliceInA = try XCTUnwrap(conversationA.messages.first(where: { $0.eventId == "$a1" }))
        XCTAssertNil(harness.model.reportSubmission(for: aliceInA))

        // Switch directly to channel B while channel A's resolve-senders is still in flight.
        harness.model.openChannel(harness.channelB, organisationId: orgId)
        let conversationB = try XCTUnwrap(harness.model.activeConversation)
        let loadedB = await conversationB.bootstrap()
        XCTAssertTrue(loadedB)

        // Release channel A's stale in-flight reply and make channel B return empty members.
        harness.scenario.setResolvedMembers([:])
        harness.scenario.releaseHeldResolveSenders()
        try await Task.sleep(nanoseconds: 50_000_000)

        // Ingest a message from the same sender in channel B: channel A's stale reply must NOT leak into B.
        conversationB.ingestExternalEvents([
            messageEvent(id: "$b1", sender: alice, body: "In channel B", ts: 200)
        ])
        let aliceInB = try XCTUnwrap(conversationB.messages.first(where: { $0.eventId == "$b1" }))
        try await until("channel B resolve-senders completed") {
            harness.scenario.resolveCalls.count == 2
        }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertNil(harness.model.reportSubmission(for: aliceInB))
        XCTAssertEqual(harness.scenario.resolveCalls.last?.channelId, channelBId)

        // Now resolve alice in channel B, then close and reopen channel B: cache must be wiped on close.
        harness.model.closeChannel()
        harness.scenario.setResolvedMembers([alice: aliceMembershipId])
        harness.model.openChannel(harness.channelB, organisationId: orgId)
        let reopenedB = try XCTUnwrap(harness.model.activeConversation)
        let loadedReopened = await reopenedB.bootstrap()
        XCTAssertTrue(loadedReopened)
        reopenedB.ingestExternalEvents([
            messageEvent(id: "$b2", sender: alice, body: "After reopen", ts: 300)
        ])
        let reopenedAlice = try XCTUnwrap(reopenedB.messages.first(where: { $0.eventId == "$b2" }))
        try await until("reopened channel B resolves alice") {
            harness.model.reportSubmission(for: reopenedAlice) != nil
        }

        // Closing wipes the cache immediately and fencing keeps reporting hidden if reopened with hold.
        harness.model.closeChannel()
        harness.scenario.holdResolveSenders()
        harness.model.openChannel(harness.channelB, organisationId: orgId)
        let thirdB = try XCTUnwrap(harness.model.activeConversation)
        let loadedThird = await thirdB.bootstrap()
        XCTAssertTrue(loadedThird)
        thirdB.ingestExternalEvents([
            messageEvent(id: "$b3", sender: alice, body: "Fresh visit", ts: 400)
        ])
        let thirdAlice = try XCTUnwrap(thirdB.messages.first(where: { $0.eventId == "$b3" }))
        XCTAssertNil(harness.model.reportSubmission(for: thirdAlice))
        harness.scenario.releaseHeldResolveSenders()
    }

    func testSignOutWipesCacheFencesStaleRepliesAndRepeated401EndsSession() async throws {
        // 1. Sign-out while resolve-senders is in flight wipes cache and fences stale reply.
        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolvedMembers([alice: aliceMembershipId])
            scenario.holdResolveSenders()
        }
        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loadedFirst = await conversation.bootstrap()
        XCTAssertTrue(loadedFirst)
        conversation.ingestExternalEvents([
            messageEvent(id: "$s1", sender: alice, body: "Before sign-out", ts: 100)
        ])
        try await until("resolve-senders in flight before sign-out") {
            harness.scenario.resolveCalls.count == 1
        }
        let aliceMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$s1" }))

        harness.model.signOut()
        harness.scenario.releaseHeldResolveSenders()
        await harness.model.signOutTask?.value
        XCTAssertEqual(harness.model.phase, .signedOut)
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertNil(harness.model.reportSubmission(for: aliceMessage))

        // 2. Repeated 401 from resolve-senders ends the Core session via applySafetySessionEnd.
        let authHarness = try await makeSignedInHarness { scenario in
            scenario.setResolveStatus(401)
        }
        authHarness.model.openChannel(authHarness.channelA, organisationId: orgId)
        let authConversation = try XCTUnwrap(authHarness.model.activeConversation)
        let loadedAuth = await authConversation.bootstrap()
        XCTAssertTrue(loadedAuth)
        authConversation.ingestExternalEvents([
            messageEvent(id: "$s2", sender: alice, body: "Triggers 401", ts: 100)
        ])
        try await until("repeated 401 signs session out") {
            authHarness.model.phase == .signedOut
        }
        XCTAssertNil(authHarness.model.activeConversation)
    }

    func testTransientErrorDoesNotPoisonCacheAndRetriesOnActionMenuOpen() async throws {
        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolveStatus(503)
            scenario.setResolvedMembers([alice: aliceMembershipId])
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loadedFirst = await conversation.bootstrap()
        XCTAssertTrue(loadedFirst)

        conversation.ingestExternalEvents([
            messageEvent(id: "$t1", sender: alice, body: "Arrived during outage", ts: 100)
        ])
        let aliceMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$t1" }))

        try await until("initial resolve-senders failed with 503") {
            harness.scenario.resolveCalls.count == 1
        }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertNil(harness.model.reportSubmission(for: aliceMessage))

        // Server recovers; opening the message action menu retries resolution and enables reporting.
        harness.scenario.setResolveStatus(200)
        harness.model.resolveReportSenderIfNeeded(for: aliceMessage)

        try await until("retry resolves alice after transient 503") {
            harness.model.reportSubmission(for: aliceMessage) != nil
        }
        XCTAssertEqual(harness.scenario.resolveCalls.count, 2)
    }

    func testChunkingOverFiftyUniqueSendersAndFilteringMalformedSender() async throws {
        let senders = (1...55).map { "@member\($0):atelier.kodera.test" }
        let firstMemberId = UUID(uuidString: "10000000-0000-4000-8000-000000000001")!
        let lastMemberId = UUID(uuidString: "10000000-0000-4000-8000-000000000055")!

        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolvedMembers([
                senders[0]: firstMemberId,
                senders[54]: lastMemberId
            ])
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loadedFirst = await conversation.bootstrap()
        XCTAssertTrue(loadedFirst)

        var events: [MatrixRawTimelineEvent] = [
            messageEvent(id: "$bad", sender: "not-a-valid-mxid", body: "Malformed sender", ts: 50)
        ]
        for (idx, sender) in senders.enumerated() {
            events.append(messageEvent(id: "$m\(idx)", sender: sender, body: "Hi \(idx)", ts: Int64(100 + idx)))
        }
        conversation.ingestExternalEvents(events)

        let firstMsg = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$m0" }))
        let lastMsg = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$m54" }))
        let malformedMsg = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$bad" }))

        try await until("both chunks resolved") {
            harness.model.reportSubmission(for: firstMsg) != nil
                && harness.model.reportSubmission(for: lastMsg) != nil
        }

        let calls = harness.scenario.resolveCalls
        XCTAssertEqual(calls.count, 2)
        XCTAssertEqual(calls[0].matrixUserIds.count, 50)
        XCTAssertEqual(calls[1].matrixUserIds.count, 5)
        XCTAssertNil(harness.model.reportSubmission(for: malformedMsg))
    }

    func testManualReportMembershipIdHookRemainsBackwardCompatible() async throws {
        let harness = try await makeSignedInHarness()
        harness.model.reportMembershipId = { [orgId, alice, bobMembershipId] organisationId, sender in
            organisationId == orgId && sender == alice ? bobMembershipId : nil
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loadedFirst = await conversation.bootstrap()
        XCTAssertTrue(loadedFirst)
        conversation.ingestExternalEvents([
            messageEvent(id: "$h1", sender: alice, body: "Manual hook", ts: 100),
            messageEvent(id: "$h2", sender: bob, body: "Unmapped", ts: 200)
        ])

        let aliceMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$h1" }))
        let bobMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$h2" }))

        XCTAssertNotNil(harness.model.reportSubmission(for: aliceMessage))
        XCTAssertNil(harness.model.reportSubmission(for: bobMessage))
        // Manual test hook bypasses network resolve-senders calls.
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertTrue(harness.scenario.resolveCalls.isEmpty)
    }

    func testAccessEndedWipesResolvedSenderCacheImmediately() async throws {
        let harness = try await makeSignedInHarness { scenario in
            scenario.setResolvedMembers([alice: aliceMembershipId])
        }

        harness.model.openChannel(harness.channelA, organisationId: orgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        let loadedFirst = await conversation.bootstrap()
        XCTAssertTrue(loadedFirst)
        conversation.ingestExternalEvents([
            messageEvent(id: "$x1", sender: alice, body: "Before 403", ts: 100)
        ])
        let aliceMessage = try XCTUnwrap(conversation.messages.first(where: { $0.eventId == "$x1" }))
        try await until("alice resolved before accessEnded") {
            harness.model.reportSubmission(for: aliceMessage) != nil
        }

        // Trigger homeserver accessEnded (403 on Matrix exchange after session revocation).
        harness.scenario.triggerAccessEndedOnNextSync()
        _ = await conversation.refreshSync()
        XCTAssertTrue(conversation.accessEnded)
        XCTAssertNil(harness.model.reportSubmission(for: aliceMessage))
    }
}

// MARK: - Test Doubles

private actor ReportResolverAuthBackend: AuthorizationBackend {
    let subject: String
    private var idTokenCounter = 0

    init(subject: String) {
        self.subject = subject
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        StoredGrant(issuer: issuer.issuer, archive: Data("grant".utf8), subject: subject)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        if forceRefresh {
            idTokenCounter += 1
            return FreshToken(accessToken: "core-token-refreshed", grant: grant, idToken: "id-\(idTokenCounter)")
        }
        return FreshToken(accessToken: "core-token", grant: grant)
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}

    nonisolated func authenticatedSubject(for grant: StoredGrant) -> String? {
        grant.subject ?? subject
    }
}

private final class ReportResolverScenario: @unchecked Sendable {
    struct ResolveCall: Sendable {
        let path: String
        let idempotencyKey: String?
        let channelId: String?
        let matrixUserIds: [String]
    }

    let organisationId: String
    let channelAId: String
    let channelBId: String
    let subject: String
    let server = "atelier.kodera.test"

    private let lock = NSLock()
    private var _resolveStatus = 200
    private var _resolvedMembers: [String: UUID] = [:]
    private var _resolveCalls: [ResolveCall] = []
    private var _holdResolve = false
    private var _heldResolveReplies: [@Sendable () -> Void] = []
    private var _lastReportRequest: [String: String]?
    private var _syncCount = 0
    private var _matrixAccessEnded = false

    init(organisationId: String, channelAId: String, channelBId: String, subject: String) {
        self.organisationId = organisationId
        self.channelAId = channelAId
        self.channelBId = channelBId
        self.subject = subject
    }

    var resolveCalls: [ResolveCall] { lock.withLock { _resolveCalls } }
    var lastReportRequest: [String: String]? { lock.withLock { _lastReportRequest } }
    var resolveStatus: Int { lock.withLock { _resolveStatus } }
    var resolvedMembers: [String: UUID] { lock.withLock { _resolvedMembers } }
    var matrixAccessEnded: Bool { lock.withLock { _matrixAccessEnded } }

    func setResolveStatus(_ status: Int) { lock.withLock { _resolveStatus = status } }
    func setResolvedMembers(_ members: [String: UUID]) { lock.withLock { _resolvedMembers = members } }
    func triggerAccessEndedOnNextSync() { lock.withLock { _matrixAccessEnded = true } }
    func nextSyncCount() -> Int { lock.withLock { _syncCount += 1; return _syncCount } }
    func recordResolveCall(_ call: ResolveCall) { lock.withLock { _resolveCalls.append(call) } }
    func recordReportRequest(_ body: [String: String]) { lock.withLock { _lastReportRequest = body } }

    func holdResolveSenders() { lock.withLock { _holdResolve = true } }

    func answerResolveSenders(_ reply: @escaping @Sendable () -> Void) {
        let runNow = lock.withLock {
            if _holdResolve {
                _heldResolveReplies.append(reply)
                return false
            }
            return true
        }
        if runNow { reply() }
    }

    func releaseHeldResolveSenders() {
        let queued: [@Sendable () -> Void] = lock.withLock {
            _holdResolve = false
            defer { _heldResolveReplies.removeAll() }
            return _heldResolveReplies
        }
        for reply in queued { reply() }
    }
}

private final class ReportResolverProtocol: URLProtocol, @unchecked Sendable {
    private static let lock = NSLock()
    private nonisolated(unsafe) static var scenario: ReportResolverScenario?

    static func install(_ value: ReportResolverScenario?) {
        lock.withLock { scenario = value }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let scenario = Self.lock.withLock({ Self.scenario }), let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        let method = request.httpMethod ?? "GET"
        let path = url.path
        let room = "!general:\(scenario.server)"
        var status = 200
        var body = "{}"

        switch (method, path) {
        case ("GET", "/api/v1/me"):
            body = """
            {"id":"22222222-2222-4222-8222-222222222222","email":"m@kodera.test","display_name":"M","organisations":[{"organisation":{"id":"\(scenario.organisationId)","slug":"atelier","name":"Atelier","realm":"atelier"},"role":"org_member","state":"active"}]}
            """
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/workspace"):
            body = """
            {"organisation_id":"\(scenario.organisationId)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"99999999-9999-4999-8999-999999999999","categories":[{"id":"88888888-8888-4888-8888-888888888888","name":"General","template_key":null,"channels":[{"id":"\(scenario.channelAId)","kind":"text","name":"general","template_key":"general","topic":"","lifecycle":"active","room_state":"ready","is_confidential":false},{"id":"\(scenario.channelBId)","kind":"text","name":"random","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}],"uncategorised_channels":[]}
            """
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/tenants"):
            body = """
            {"data":[{"id":"44444444-4444-4444-8444-444444444444","slug":"atelier","status":"active","created_at":"2026-06-01T00:00:00Z","matrix_session_exchange":true,"matrix_session_exchange_url":"https://\(scenario.server)/_kodera/matrix/session"}],"has_more":false,"next_cursor":null}
            """
        case ("POST", "/api/v1/organisations/\(scenario.organisationId)/workspace/reports/resolve-senders"):
            let raw = Self.readBody(request)
            let parsed = (try? JSONSerialization.jsonObject(with: raw)) as? [String: Any]
            let requestedChannelId = parsed?["channelId"] as? String
            let requestedUsers = parsed?["matrixUserIds"] as? [String] ?? []
            scenario.recordResolveCall(
                ReportResolverScenario.ResolveCall(
                    path: path,
                    idempotencyKey: request.value(forHTTPHeaderField: "Idempotency-Key"),
                    channelId: requestedChannelId,
                    matrixUserIds: requestedUsers
                )
            )
            let resolveStatus = scenario.resolveStatus
            let answerBody: Data
            if resolveStatus == 200, let requestedChannelId {
                let directory = scenario.resolvedMembers
                var members: [String: String] = [:]
                for userId in requestedUsers {
                    if let uuid = directory[userId] {
                        members[userId] = uuid.uuidString.lowercased()
                    }
                }
                let payload: [String: Any] = ["channelId": requestedChannelId, "members": members]
                answerBody = (try? JSONSerialization.data(withJSONObject: payload)) ?? Data("{}".utf8)
            } else {
                answerBody = Data(#"{"type":"https://kodera.io/problems/error","title":"error","status":\#(resolveStatus)}"#.utf8)
            }
            let reply = Reply(protocol: self, url: url, status: resolveStatus, body: answerBody)
            scenario.answerResolveSenders { reply.send() }
            return
        case ("POST", "/api/v1/organisations/\(scenario.organisationId)/workspace/reports"):
            let raw = Self.readBody(request)
            let parsed = (try? JSONSerialization.jsonObject(with: raw)) as? [String: String] ?? [:]
            scenario.recordReportRequest(parsed)
            let memberId = parsed["membershipId"] ?? "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            let reason = parsed["reason"] ?? "Spam"
            let responsePayload: [String: Any] = [
                "id": "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                "membershipId": memberId,
                "reason": reason,
                "status": "open"
            ]
            let responseData = (try? JSONSerialization.data(withJSONObject: responsePayload)) ?? Data("{}".utf8)
            Reply(protocol: self, url: url, status: 201, body: responseData).send()
            return
        case ("POST", "/_kodera/matrix/session"):
            if scenario.matrixAccessEnded {
                status = 403
                body = #"{"type":"https://kodera.io/problems/forbidden","title":"forbidden","status":403}"#
            } else {
                body = """
                {"user_id":"@\(scenario.subject):\(scenario.server)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged","refresh_token":"mar_exchanged","expires_in_ms":300000}
                """
            }
        case ("POST", "/_matrix/client/v3/refresh"):
            if scenario.matrixAccessEnded {
                status = 401
                body = #"{"errcode":"M_UNKNOWN_TOKEN","error":"revoked","soft_logout":true}"#
            } else {
                body = #"{"access_token":"mat_refreshed"}"#
            }
        case ("GET", _) where path.hasPrefix("/_matrix/client/v3/directory/room/"):
            body = #"{"room_id":"\#(room)"}"#
        case ("POST", _) where path.hasSuffix("/join"):
            body = #"{"room_id":"\#(room)"}"#
        case ("GET", "/_matrix/client/v3/sync"):
            if scenario.matrixAccessEnded {
                status = 401
                body = #"{"errcode":"M_UNKNOWN_TOKEN","error":"revoked","soft_logout":true}"#
            } else {
                let count = scenario.nextSyncCount()
                body = #"{"next_batch":"s\#(count)","rooms":{"join":{"\#(room)":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#
            }
        case ("POST", "/_matrix/client/v3/logout"), ("POST", "/_kodera/matrix/session/sign-out"):
            status = 200
            body = "{}"
        default:
            status = 404
        }

        Reply(protocol: self, url: url, status: status, body: Data(body.utf8)).send()
    }

    override func stopLoading() {}

    private static func readBody(_ request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var out = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let n = stream.read(&buffer, maxLength: buffer.count)
            if n <= 0 { break }
            out.append(buffer, count: n)
        }
        return out
    }

    private final class Reply: @unchecked Sendable {
        let load: URLProtocol
        let url: URL
        let status: Int
        let body: Data

        init(protocol load: URLProtocol, url: URL, status: Int, body: Data) {
            self.load = load
            self.url = url
            self.status = status
            self.body = body
        }

        func send() {
            let contentType = (200...299).contains(status) ? "application/json" : "application/problem+json"
            let response = HTTPURLResponse(
                url: url,
                statusCode: status,
                httpVersion: "HTTP/1.1",
                headerFields: ["Content-Type": contentType, "Cache-Control": "no-store"]
            )!
            load.client?.urlProtocol(load, didReceive: response, cacheStoragePolicy: .notAllowed)
            load.client?.urlProtocol(load, didLoad: body)
            load.client?.urlProtocolDidFinishLoading(load)
        }
    }
}
