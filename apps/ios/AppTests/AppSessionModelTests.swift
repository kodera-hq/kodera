import Combine
import Foundation
import SwiftUI
import UIKit
import XCTest
import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

private final class HarnessSignal: @unchecked Sendable {
    let name: String
    private let lock = NSLock()
    private var finished = false
    private var waiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    init(_ name: String) { self.name = name }
    var isFinished: Bool { lock.withLock { finished } }
    func finish() {
        let pending: [CheckedContinuation<Void, Never>] = lock.withLock {
            if finished { return [] }
            finished = true
            let current = Array(waiters.values)
            waiters.removeAll()
            return current
        }
        for continuation in pending { continuation.resume() }
    }
    func wait() async {
        let id = UUID()
        await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                let shouldResumeImmediately = lock.withLock {
                    if finished || Task.isCancelled { return true }
                    waiters[id] = continuation
                    return false
                }
                if shouldResumeImmediately { continuation.resume() }
            }
        } onCancel: {
            let pending = lock.withLock { waiters.removeValue(forKey: id) }
            pending?.resume()
        }
    }
}

/// Finite backend/transport script gate, never a production scheduling hook.
private final class HarnessGate: @unchecked Sendable {
    let entered = HarnessSignal("operation entered")
    private let lock = NSLock()
    private var open = false
    private var continuation: CheckedContinuation<Void, Never>?
    func wait() async {
        entered.finish()
        await withCheckedContinuation { continuation in
            let resume = lock.withLock {
                if open { return true }
                self.continuation = continuation
                return false
            }
            if resume { continuation.resume() }
        }
    }
    func release() {
        let pending = lock.withLock {
            open = true
            let pending = continuation
            continuation = nil
            return pending
        }
        pending?.resume()
    }
}

private final class HarnessStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    private var faults = 0
    private var calls: [String] = []
    var bytes: Data? { lock.withLock { data } }
    var log: [String] { lock.withLock { calls } }
    func failNextWipes(_ count: Int) { lock.withLock { faults = count } }
    func clearLog() { lock.withLock { calls.removeAll() } }
    func load() throws(TokenStoreFailure) -> Data? { lock.withLock { calls.append("load"); return data } }
    func save(_ data: Data) throws(TokenStoreFailure) { lock.withLock { calls.append("save"); self.data = data } }
    func wipe() throws(TokenStoreFailure) {
        let failed = lock.withLock {
            if faults > 0 { faults -= 1; calls.append("wipe.failed"); return true }
            calls.append("wipe"); data = nil; return false
        }
        if failed { throw .keychain(-25_244) }
    }
}

private actor HarnessBackend: AuthorizationBackend {
    struct Calls: Sendable {
        var authorized = 0
        var prompts: [AuthPrompt?] = []
        var grants: [StoredGrant] = []
        var forced: [Bool] = []
        var revoked: [StoredGrant] = []
    }
    private var calls = Calls()
    private var refusal: HarnessGate?
    private var revocation: HarnessGate?
    private var authorization: HarnessGate?
    private var gates: [HarnessGate] = []
    func snapshot() -> Calls { calls }
    func refuseNextRefresh(_ gate: HarnessGate) { refusal = gate; gates.append(gate) }
    func holdRevocation(_ gate: HarnessGate) { revocation = gate; gates.append(gate) }
    /// Holds the next browser step until the gate opens; its grant is returned afterwards.
    func holdAuthorization(_ gate: HarnessGate) { authorization = gate; gates.append(gate) }
    func releaseAll() { for gate in gates { gate.release() } }
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        calls.authorized += 1
        let label = "G\(calls.authorized)"
        if let gate = authorization {
            authorization = nil
            await gate.wait()
        }
        return StoredGrant(issuer: issuer.issuer, archive: Data(label.utf8))
    }
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?) async throws(BackendFailure) -> StoredGrant {
        calls.prompts.append(prompt)
        return try await authorize(issuer: issuer, configuration: configuration)
    }
    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        calls.grants.append(grant); calls.forced.append(forceRefresh)
        if let gate = refusal {
            refusal = nil
            await gate.wait()
            throw .refused
        }
        return FreshToken(accessToken: "synthetic-" + String(decoding: grant.archive, as: UTF8.self), grant: grant)
    }
    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        calls.revoked.append(grant)
        if let gate = revocation { await gate.wait() }
    }
}

private final class HarnessRequest: @unchecked Sendable {
    let path: String
    let bearer: String
    let body: Data?
    let gate = HarnessGate()
    let started = HarnessGate()
    let stopped = HarnessSignal("URLProtocol stopLoading")
    let finished = HarnessSignal("URLProtocol worker finished")
    let registered = HarnessSignal("URLProtocol worker registered")
    init(path: String, bearer: String, body: Data? = nil) {
        self.path = path; self.bearer = bearer; self.body = body
    }
}

/// A private per-session protocol always handles the request: unexpected routes fail locally.
private final class HarnessProtocol: URLProtocol, @unchecked Sendable {
    private final class Registry: @unchecked Sendable {
        let lock = NSLock()
        var scenario: HarnessHTTP?
    }
    private static let registry = Registry()
    private static let publishQueue = DispatchQueue(label: "io.kodera.tests.harness-protocol.publish")
    private let stateLock = NSLock()
    private var stopped = false
    private var delivered = false
    private var entry: HarnessRequest?
    static func install(_ scenario: HarnessHTTP?) { registry.lock.withLock { registry.scenario = scenario } }
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        guard let scenario = Self.registry.lock.withLock({ Self.registry.scenario }) else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL)); return
        }
        var body = request.httpBody
        if body == nil, let stream = request.httpBodyStream {
            stream.open()
            var bytes = Data(), buffer = [UInt8](repeating: 0, count: 1024)
            while bytes.count < 4096 {
                let count = stream.read(&buffer, maxLength: min(buffer.count, 4096 - bytes.count))
                if count <= 0 { break }
                bytes.append(contentsOf: buffer.prefix(count))
            }
            stream.close()
            body = bytes
        }
        let entry = HarnessRequest(path: request.url?.path ?? "", bearer: request.value(forHTTPHeaderField: "Authorization") ?? "", body: body)
        stateLock.withLock { self.entry = entry }
        let route = (request.httpMethod == "GET" && [HarnessHTTP.memberPath, HarnessHTTP.workspacePath,
                                                    HarnessHTTP.presencePrefix + "nearby"].contains(entry.path)) ||
            (request.httpMethod == "POST" && [HarnessHTTP.proximityPath, HarnessHTTP.presencePrefix + "checkin",
                                              HarnessHTTP.presencePrefix + "resolve",
                                              HarnessHTTP.presencePrefix + "check" + "out"].contains(entry.path))
        let valid = request.url?.scheme == "https" && request.url?.host == "core.kodera.test" && route &&
            ["Bearer synthetic-G1", "Bearer synthetic-G2"].contains(entry.bearer)
        switch scenario.admit(entry, valid: valid) {
        case .reject:
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            entry.registered.finish(); entry.finished.finish(); return
        case .immediate:
            // Un-gated proximity routes answer synchronously on CFNetwork's loader thread
            // so `client?.urlProtocol(...)` never races `startLoading()` returning.
            finishLoading(entry, scenario: scenario)
            entry.registered.finish()
            return
        case .gated:
            // A detached worker captures only explicitly Sendable owners; Foundation request/client values
            // stay in the synchronous delivery method, outside the task's suspension boundary.
            defer { entry.started.release() }
            let worker = Task.detached { @Sendable [self, entry, scenario] in
                await entry.started.wait()
                await entry.gate.wait()
                finishLoading(entry, scenario: scenario)
            }
            scenario.retain(worker, entry: entry)
            // Schedule publication after `startLoading()` unwinds (preferring CFNetwork's current
            // OperationQueue when present) so `entry.gate.release()` does not race `startLoading()`.
            if let loaderQueue = OperationQueue.current {
                loaderQueue.addOperation { scenario.publish(entry) }
            } else {
                Self.publishQueue.async { scenario.publish(entry) }
            }
        }
    }
    private func finishLoading(_ entry: HarnessRequest, scenario: HarnessHTTP) {
        let shouldDeliver = stateLock.withLock {
            if stopped || delivered || scenario.isClosing { return false }
            delivered = true
            return true
        }
        if shouldDeliver {
            if let url = request.url,
               let response = HTTPURLResponse(url: url, statusCode: scenario.status(for: entry), httpVersion: nil,
                                              headerFields: ["Content-Type": "application/json"]) {
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                client?.urlProtocol(self, didLoad: scenario.body(for: entry))
                client?.urlProtocolDidFinishLoading(self)
            } else { client?.urlProtocol(self, didFailWithError: URLError(.badURL)) }
        }
        entry.finished.finish()
    }
    override func stopLoading() {
        let entry = stateLock.withLock { stopped = true; return self.entry }
        entry?.stopped.finish()
        entry?.gate.release()
    }
}

private final class HarnessHTTP: @unchecked Sendable {
    static let organisation = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    static let memberPath = "/api/v1/me"
    static let workspacePath = "/api/v1/organisations/\(organisation)/workspace"
    static let presencePrefix = "/api/v1/proximity/"
    static let proximityPath = "/api/v1/proximity/bootstrap"
    private let lock = NSLock()
    private var queued: [HarnessRequest] = []
    private var waiter: CheckedContinuation<HarnessRequest?, Never>?
    private var entries: [HarnessRequest] = []
    private var workers: [Task<Void, Never>] = []
    private var invalid = 0
    private var closing = false
    private var memberStatus = 200
    func setMemberStatus(_ status: Int) { lock.withLock { memberStatus = status } }
    func status(for entry: HarnessRequest) -> Int {
        if entry.path == Self.memberPath { return lock.withLock { memberStatus } }
        return entry.path == Self.presencePrefix + "checkin" ? 201 : 200
    }
    private var hasNamedProximityChannel = true
    func useFallbackChannel() { lock.withLock { hasNamedProximityChannel = false } }
    var all: [HarnessRequest] { lock.withLock { entries } }
    var isClosing: Bool { lock.withLock { closing } }
    var invalidCount: Int { lock.withLock { invalid } }
    var tasks: [Task<Void, Never>] { lock.withLock { workers } }
    func retain(_ worker: Task<Void, Never>, entry: HarnessRequest) {
        lock.withLock { workers.append(worker) }
        entry.registered.finish()
    }
    enum Admission { case reject, immediate, gated }

    func admit(_ entry: HarnessRequest, valid: Bool) -> Admission {
        let isImmediate = entry.path.hasPrefix(Self.presencePrefix) && entry.path != Self.proximityPath
        let accepted = lock.withLock {
            entries.append(entry)
            if !valid { invalid += 1 }
            return valid && !closing
        }
        guard accepted else {
            entry.gate.release()
            return .reject
        }
        if isImmediate {
            entry.gate.release()
            return .immediate
        }
        return .gated
    }

    func publish(_ entry: HarnessRequest) {
        let pending: (Bool, CheckedContinuation<HarnessRequest?, Never>?) = lock.withLock {
            if closing { return (false, nil) }
            let pending = waiter; waiter = nil
            if pending == nil { queued.append(entry) }
            return (true, pending)
        }
        pending.1?.resume(returning: entry)
        if !pending.0 { entry.gate.release() }
    }
    func next() async -> HarnessRequest? {
        await withCheckedContinuation { continuation in
            let next: (HarnessRequest?, Bool) = lock.withLock {
                if closing { return (nil, true) }
                if !queued.isEmpty { return (queued.removeFirst(), true) }
                waiter = continuation; return (nil, false)
            }
            if next.1 { continuation.resume(returning: next.0) }
        }
    }
    func cancelWaiting() {
        let pending = lock.withLock { let pending = waiter; waiter = nil; return pending }
        pending?.resume(returning: nil)
    }
    func releaseAll() {
        let snapshot = lock.withLock {
            closing = true
            let pending = waiter; waiter = nil
            return (entries, pending)
        }
        snapshot.1?.resume(returning: nil)
        for entry in snapshot.0 { entry.gate.release() }
    }
    func body(for entry: HarnessRequest) -> Data {
        if entry.path == Self.proximityPath {
            let epoch = ProximityBounds.currentUnixSeconds() / 900
            return Data("""
            {"workspace_id":"0192f3a4-5b6c-7d8e-9f01-23456789abcd","event_scope":"default","epoch_mac_key":"\(String(repeating: "ab", count: 32))","epoch":\(epoch),"epoch_expires_at":\((epoch + 1) * 900),"epoch_rotation_seconds":900}
            """.utf8)
        }
        if entry.path.hasPrefix(Self.presencePrefix) {
            let expiry = ProximityBounds.currentUnixSeconds() + 1800
            if entry.path.hasSuffix("checkin") {
                let fields = entry.body.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
                let ttl = fields?["ttl_seconds"] as? UInt64 ?? 1800
                return Data("""
                {"workspace_id":"0192f3a4-5b6c-7d8e-9f01-23456789abcd","event_scope":"default","handle":"g1-member","status_note":"","rolling_pseudonym":"0123456789abcdef","epoch":\(ProximityBounds.currentUnixSeconds() / 900),"ttl_seconds":\(ttl),"expires_at":\(expiry),"gps_persisted":false}
                """.utf8)
            }
            if entry.path.hasSuffix("nearby") || entry.path.hasSuffix("resolve") {
                let own = entry.path.hasSuffix("nearby") ? "\"self\":{\"handle\":\"g1-member\",\"status_note\":\"\",\"expires_in_seconds\":1800,\"expires_at\":\(expiry)}," : ""
                return Data("""
                {"workspace_id":"0192f3a4-5b6c-7d8e-9f01-23456789abcd","event_scope":"default",\(own)"peers":[{"handle":"nearby-member","status_note":"Here","rolling_pseudonym":"fedcba9876543210","transport":"hybrid","distance_band":"near","expires_in_seconds":1800,"expires_at":\(expiry)}]}
                """.utf8)
            }
            return Data("{}".utf8)
        }
        let label = entry.bearer.hasSuffix("G2") ? "G2" : "G1"
        if entry.path == Self.memberPath {
            return Data("""
            {"id":"11111111-2222-4333-8444-555555555555","email":"member@example.test","display_name":"\(label) Member","organisations":[{"organisation":{"id":"\(Self.organisation)","slug":"example","name":"Synthetic organisation","realm":"example"},"role":"org_owner","state":"active"}]}
            """.utf8)
        }
        let proximityName = lock.withLock { hasNamedProximityChannel } ? "PROXIMITY" : "Another channel"
        return Data("""
        {"organisation_id":"\(Self.organisation)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"0192f3a4-5b6c-7d8e-9f01-23456789abcd","categories":[{"id":"0192f3a4-5b6c-7d8e-9f01-23456789abce","name":"\(label) Section","template_key":null,"channels":[]}],"uncategorised_channels":[
        {"id":"0192f3a4-5b6c-7d8e-9f01-23456789abcf","kind":"text","name":"General","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","is_confidential":false},
        {"id":"0192f3a4-5b6c-7d8e-9f01-23456789abd0","kind":"text","name":"\(proximityName)","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","is_confidential":false},
        {"id":"0192f3a4-5b6c-7d8e-9f01-23456789abd1","kind":"audio","name":"Old audio","template_key":null,"topic":"","lifecycle":"archived","room_state":"ready","is_confidential":false},
        {"id":"0192f3a4-5b6c-7d8e-9f01-23456789abd2","kind":"audio","name":"Audio","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}
        """.utf8)
    }
}

private struct HarnessFailure: Error {}

@MainActor
private final class HarnessFactory {
    let service: AnyObject
    var requesters: [CoreRequester] = []
    init(service: AnyObject) { self.service = service }
    func make(origin: String, policy: LoopbackPolicy, supplied: any SignInService) throws -> CoreRequester {
        XCTAssertEqual(origin, "https://core.kodera.test")
        XCTAssertEqual(policy, AppConfiguration.loopback)
        XCTAssertTrue((supplied as AnyObject) === service)
        let requester = try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: supplied,
                                         protocolClass: HarnessProtocol.self, timeout: 15)
        requesters.append(requester)
        return requester
    }
}

@MainActor
private final class HarnessGattDriver: ProximityGattRadioDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    func startAdvertisingAndScanning(ephemeralToken: Data) throws {
        throw ProximityRadioAdapterError.bluetoothUnavailable
    }
    func stopAll() {}
}

@MainActor
private final class HarnessBonjourDriver: ProximityBonjourLanDriver {
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {
        throw ProximityRadioAdapterError.bonjourUnavailable
    }
    func stopAll() {}
}

/// The real service, with its answer to the App held after the grant is stored, so a Cancel can reach the
/// service after the write and before the App applies the completion.
private actor StoredFirstService: SignInService {
    let inner: KoderaSignInService
    let stored = HarnessSignal("the attempt stored its grant")
    let completion = HarnessGate()
    init(inner: KoderaSignInService) { self.inner = inner }
    func signIn(issuer: String) async throws(SignInFailure) -> Session { try await inner.signIn(issuer: issuer) }
    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session {
        let session = try await inner.signIn(issuer: issuer, prompt: prompt, attempt: attempt)
        stored.finish()
        await completion.wait()
        return session
    }
    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool { await inner.cancelSignIn(attempt) }
    func restore() async -> Session? { await inner.restore() }
    func resume() async throws(SessionNotWiped) -> Session? { try await inner.resume() }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        try await inner.accessToken(forceRefresh: forceRefresh)
    }
    func signOut() async throws(SessionNotWiped) { try await inner.signOut() }
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        try await inner.endSessionLocally(servedBy: session)
    }
    func authenticatedSubject() async -> String? { await inner.authenticatedSubject() }
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {
        await inner.addSessionEndedListener(listener)
    }
}

/// The real service for everything but the attempt under test: that attempt fails as unavailable when the
/// test says, and its Cancel is answered true when the test says, so the failure can come back first.
private actor FailsWhileCancellingService: SignInService {
    let inner: KoderaSignInService
    let failure = HarnessGate()
    let cancelAnswer = HarnessGate()
    let failed = HarnessSignal("the attempt failed while its Cancel was in flight")
    init(inner: KoderaSignInService) { self.inner = inner }
    func signIn(issuer: String) async throws(SignInFailure) -> Session { try await inner.signIn(issuer: issuer) }
    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session {
        await failure.wait()
        failed.finish()
        throw .identityUnavailable
    }
    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool {
        await cancelAnswer.wait()
        return true
    }
    func restore() async -> Session? { await inner.restore() }
    func resume() async throws(SessionNotWiped) -> Session? { try await inner.resume() }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        try await inner.accessToken(forceRefresh: forceRefresh)
    }
    func signOut() async throws(SessionNotWiped) { try await inner.signOut() }
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        try await inner.endSessionLocally(servedBy: session)
    }
    func authenticatedSubject() async -> String? { await inner.authenticatedSubject() }
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {
        await inner.addSessionEndedListener(listener)
    }
}

@MainActor
private final class AppHarness {
    static let issuer = "https://auth.kodera.test/realms/example"
    let suite = "io.kodera.app.tests." + UUID().uuidString
    let defaults: UserDefaults
    let store = HarnessStore()
    let backend = HarnessBackend()
    let http = HarnessHTTP()
    let channels = OrganisationChannelsLoader()
    let service: KoderaSignInService
    /// What the App model was given: the service, or a test wrapper around it.
    let supplied: any SignInService
    let model: AppSessionModel
    let factory: HarnessFactory
    let configuration: AppConfiguration
    private var observations: [(Task<Void, Never>, HarnessSignal)] = []
    private let conversationTransport: (any ChannelConversationTransport)?
    /// Every conversation the App model opened, so cleanup can close it and wait for its tasks.
    private var openedConversations: [ChannelConversationModel] = []
    private var conversationWatch: AnyCancellable?
    init(revocationWait: Duration = KoderaSignInService.revocationWaitLimit,
         conversationTransport: (any ChannelConversationTransport)? = nil,
         wrapService: ((KoderaSignInService) -> any SignInService)? = nil) throws {
        defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        configuration = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://core.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        service = KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: store,
                                      backend: backend, revocationWait: revocationWait)
        supplied = wrapService?(service) ?? service
        factory = HarnessFactory(service: supplied as AnyObject)
        model = AppSessionModel(configuration: configuration, service: supplied, store: store, defaults: defaults,
                                channels: channels, requesterFactory: factory.make,
                                conversationTransportFactory: { _, _ in conversationTransport },
                                // Outside the scripted requests and token renewals these tests count.
                                blockedMembersReader: { _, _, _ in
                                    .success(BlockedMembersPage(items: [], hasMore: false, nextCursor: nil))
                                },
                                proximityRadioSession: VoluntaryProximityRadioSession(
                                    gattDriver: HarnessGattDriver(), bonjourDriver: HarnessBonjourDriver()))
        self.conversationTransport = conversationTransport
        HarnessProtocol.install(http)
        model.setForeground(true)
        conversationWatch = model.$activeConversation.sink { [weak self] conversation in
            guard let conversation else { return }
            MainActor.assumeIsolated { self?.openedConversations.append(conversation) }
        }
    }
    func seedPersistedGrant() async throws {
        let seed = KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: store,
                                       backend: HarnessBackend())
        _ = try await seed.signIn(issuer: Self.issuer)
        XCTAssertNotNil(store.bytes)
        store.clearLog()
    }
    func markInstalled() { defaults.set(true, forKey: FirstLaunch.markerKey) }
    var marked: Bool { defaults.bool(forKey: FirstLaunch.markerKey) }
    /// Bounded acknowledgement wait for synthetic harness transitions.
    /// Uses a lock-backed Swift continuation instead of `XCTWaiter.fulfillment` to avoid
    /// main-runloop contention and cross-thread expectation races when hosted iOS tests run
    /// in parallel on CI simulators; the 15-second ceiling gives parallel simulator clones
    /// headroom for `URLProtocol` dispatch while still failing finitely on genuine deadlocks.
    private static let acknowledgementTimeout: Duration = .seconds(15)

    func wait(_ signal: HarnessSignal) async throws {
        try Task.checkCancellation()
        if signal.isFinished { return }
        let completed = await withTaskGroup(of: Bool.self) { group in
            group.addTask {
                await signal.wait()
                return !Task.isCancelled
            }
            group.addTask {
                try? await Task.sleep(for: Self.acknowledgementTimeout)
                return false
            }
            let first = await group.next() ?? false
            group.cancelAll()
            return first
        }
        try Task.checkCancellation()
        guard completed else {
            XCTFail("finite harness acknowledgement timed out (\(signal.name))")
            throw HarnessFailure()
        }
    }
    @discardableResult func capture(_ task: Task<Void, Never>) -> HarnessSignal {
        let done = HarnessSignal("whole worker including reducer completed")
        let watcher = Task { await task.value; done.finish() }
        observations.append((watcher, done))
        return done
    }
    func processed(_ task: Task<Void, Never>) async throws { try await wait(capture(task)) }
    func start() async throws { try await processed(Task { await model.start() }) }
    func signIn(prompt: AuthPrompt? = nil) async throws {
        XCTAssertTrue(model.canSignIn)
        model.signIn(issuer: Self.issuer, prompt: prompt)
        XCTAssertEqual(model.phase, .signingIn)
        try await processed(try XCTUnwrap(model.signInTask))
    }
    func next(_ path: String, token: String) async throws -> HarnessRequest {
        let signal = HarnessSignal("actual HTTP request entered")
        let box = RequestBox()
        let waiter = Task { box.entry = await http.next(); signal.finish() }
        observations.append((waiter, signal))
        try await wait(signal)
        let entry = try XCTUnwrap(box.entry)
        XCTAssertEqual(entry.path, path)
        XCTAssertEqual(entry.bearer, "Bearer synthetic-" + token)
        XCTAssertEqual(http.invalidCount, 0)
        return entry
    }
    func complete(_ entry: HarnessRequest, task: Task<Void, Never>) async throws {
        let done = capture(task)
        entry.gate.release()
        try await wait(done)
        try await wait(entry.finished)
    }
    func load(_ token: String) async throws {
        let member = try await next(HarnessHTTP.memberPath, token: token)
        try await complete(member, task: try XCTUnwrap(channels.readTask))
        let workspace = try await next(HarnessHTTP.workspacePath, token: token)
        try await complete(workspace, task: try XCTUnwrap(channels.readTask))
        assertLoaded(token)
    }
    func assertLoaded(_ token: String) {
        XCTAssertEqual(model.member, .loaded(name: token + " Member", organisation: "Synthetic organisation"))
        guard case let .loaded(workspace) = model.workspace else { XCTFail("actual workspace was not decoded"); return }
        XCTAssertEqual(workspace.categories.first?.name, token + " Section")
        XCTAssertEqual(workspace.organisationId, HarnessHTTP.organisation)
        guard case let .signedIn(session) = model.phase else { XCTFail("actual App was not signed in"); return }
        XCTAssertEqual(session.issuer, Self.issuer)
        XCTAssertNil(model.noticeKey)
        XCTAssertFalse(factory.requesters.last?.isInvalidated ?? true)
    }
    func cleanup() async throws {
        defer {
            HarnessProtocol.install(nil)
            defaults.removePersistentDomain(forName: suite)
        }
        await backend.releaseAll()
        http.releaseAll()
        http.cancelWaiting()
        model.setForeground(false)
        await model.proximityDepartureTask?.value
        // No task the App model or its conversations started outlives the test: every conversation is closed and
        // its tasks joined, cancelled ones included, and the session-end observer returns.
        conversationWatch = nil
        if let gated = conversationTransport as? GatedConversationTransport { await gated.releaseSends() }
        for conversation in openedConversations {
            conversation.clear()
            await conversation.waitUntilIdle()
        }
        openedConversations.removeAll()
        await model.stopObservingSessionEnds()
        for requester in factory.requesters { requester.invalidate() }
        var firstError: (any Error)?
        for (_, done) in observations {
            do { try await wait(done) } catch { if firstError == nil { firstError = error } }
        }
        for entry in http.all {
            do { try await wait(entry.registered) } catch { if firstError == nil { firstError = error } }
        }
        for worker in http.tasks {
            do { try await processed(worker) } catch { if firstError == nil { firstError = error } }
        }
        XCTAssertEqual(http.invalidCount, 0)
        if let firstError { throw firstError }
    }
}

@MainActor
private final class RequestBox { var entry: HarnessRequest? }

@MainActor
final class AppSessionModelTests: XCTestCase {
    private func exercise(revocationWait: Duration = KoderaSignInService.revocationWaitLimit,
                          wrapService: ((KoderaSignInService) -> any SignInService)? = nil,
                          _ body: @MainActor (AppHarness) async throws -> Void) async throws {
        let f = try AppHarness(revocationWait: revocationWait, wrapService: wrapService)
        do { try await body(f) }
        catch { try await f.cleanup(); throw error }
        try await f.cleanup()
    }

    func testShellRetainsOnlyDisplayDataAcrossForegroundReadAndRefusesActions() async throws {
        try await exercise { f in
            try await f.start(); try await f.signIn()
            XCTAssertFalse(f.model.showsWorkspaceShell)
            try await f.load("G1")
            let display = try XCTUnwrap(f.model.presentationWorkspace)
            let channel = try XCTUnwrap(display.uncategorisedChannels.first)
            XCTAssertTrue(f.model.showsWorkspaceShell)
            f.model.setForeground(false)
            XCTAssertEqual(f.model.workspace, .hidden)
            XCTAssertEqual(f.model.presentationWorkspace, display)
            f.model.setForeground(true)
            XCTAssertEqual(f.model.member, .loading)
            XCTAssertEqual(f.model.presentationWorkspace, display)
            f.model.openChannel(channel, organisationId: display.organisationId)
            f.model.openProximityChannel()
            XCTAssertNil(f.model.activeConversation)
            let memberRead = try await f.next(HarnessHTTP.memberPath, token: "G1")
            try await f.complete(memberRead, task: try XCTUnwrap(f.channels.readTask))
            XCTAssertEqual(f.model.workspace, .loading)
            f.model.openChannel(channel, organisationId: display.organisationId)
            f.model.openProximityChannel()
            XCTAssertNil(f.model.activeConversation)
            let workspaceRead = try await f.next(HarnessHTTP.workspacePath, token: "G1")
            try await f.complete(workspaceRead, task: try XCTUnwrap(f.channels.readTask))
            f.assertLoaded("G1")
            f.model.openChannel(channel, organisationId: display.organisationId)
            XCTAssertNotNil(f.model.activeConversation)
            f.model.closeChannel()
            f.http.setMemberStatus(503)
            f.model.retryChannels()
            let failure = try await f.next(HarnessHTTP.memberPath, token: "G1")
            try await f.complete(failure, task: try XCTUnwrap(f.channels.readTask))
            XCTAssertEqual(f.model.member, .unavailable(.coreUnavailable))
            XCTAssertEqual(f.model.presentationWorkspace, display)
            XCTAssertTrue(f.model.showsWorkspaceShell)
            f.model.openChannel(channel, organisationId: display.organisationId)
            XCTAssertNil(f.model.activeConversation)
            XCTAssertTrue(f.model.canRetryChannels)
            f.http.setMemberStatus(200)
            f.model.retryChannels()
            XCTAssertFalse(f.model.canRetryChannels)
            XCTAssertEqual(f.model.member, .loading)
            try await f.load("G1")
            XCTAssertTrue(f.model.canRetryChannels)
            XCTAssertEqual(f.model.presentationWorkspace, display)

        }
    }

    func testRetainedRowCannotOpenAChannelMissingFromTheCurrentReply() async throws {
        try await exercise { f in
            try await f.start(); try await f.signIn(); try await f.load("G1")
            let old = try XCTUnwrap(f.model.presentationWorkspace)
            let channel = try XCTUnwrap(old.uncategorisedChannels.first)
            let current = WorkspaceSnapshot(organisationId: old.organisationId, state: old.state,
                setup: old.setup, canInitialise: old.canInitialise, id: old.id, categories: old.categories,
                uncategorisedChannels: old.uncategorisedChannels.filter { $0.id != channel.id })
            var state = f.channels.state
            state.workspace = .loaded(current)
            state.presentationWorkspace = current
            f.channels.onChange(state)
            f.model.openChannel(channel, organisationId: old.organisationId)
            XCTAssertNil(f.model.activeConversation)
            XCTAssertFalse(f.model.presentationWorkspace?.uncategorisedChannels.contains { $0.id == channel.id } ?? true)
        }
    }

    func testShellClearsImmediatelyOnTerminalAnswersAndOrganisationSelection() async throws {
        try await exercise { f in
            try await f.start(); try await f.signIn(); try await f.load("G1")
            f.http.setMemberStatus(403)
            f.model.retryChannels()
            let response = try await f.next(HarnessHTTP.memberPath, token: "G1")
            try await f.complete(response, task: try XCTUnwrap(f.channels.readTask))
            XCTAssertEqual(f.model.member, .unavailable(.noOrganisationYet))
            XCTAssertFalse(f.model.showsWorkspaceShell)
            XCTAssertNil(f.model.presentationOrganisationName)
            f.http.setMemberStatus(200)
            f.model.setForeground(false); f.model.setForeground(true)
            try await f.load("G1")
            let display = try XCTUnwrap(f.model.presentationWorkspace)
            let channel = try XCTUnwrap(display.uncategorisedChannels.first)
            f.model.openChannel(channel, organisationId: display.organisationId)
            XCTAssertNotNil(f.model.activeConversation)
            var cleared = f.channels.state
            cleared.presentationWorkspace = nil
            cleared.presentationOrganisationName = nil
            f.channels.onChange(cleared)
            XCTAssertNil(f.model.activeConversation, "clearing display must close even a currently authorised conversation")
            f.channels.onChange(f.channels.state)
            f.model.openChannel(channel, organisationId: display.organisationId)
            XCTAssertNotNil(f.model.activeConversation)
            f.model.selectOrganisation(id: "7a1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f", slug: "other")
            XCTAssertFalse(f.model.showsWorkspaceShell)
            XCTAssertNil(f.model.presentationWorkspace)
            XCTAssertNil(f.model.activeConversation)
        }
    }

    func testActualCompositionSmoke() async throws {
        XCTAssertEqual(Bundle.main.bundleIdentifier, "io.kodera.app")
        let host = AppConfiguration.bundled(in: .main)
        XCTAssertNil(host.signIn); XCTAssertNil(host.discoveryConfiguration); XCTAssertNil(host.coreApiOrigin)
        XCTAssertNil(host.developmentIssuer); XCTAssertNil(host.consoleOrigin)
        for key in ["KoderaCoreOrigin", "KoderaIssuerOrigins", "KoderaClientID", "KoderaDevelopmentIssuer", "KoderaConsoleOrigin"] {
            XCTAssertEqual(Bundle.main.object(forInfoDictionaryKey: key) as? String, "")
        }
        XCTAssertEqual(Bundle.main.object(forInfoDictionaryKey: "KoderaOfflineAccess") as? String, "NO")
        try await exercise { f in
            f.markInstalled()
            try await f.start()
            XCTAssertEqual(f.model.phase, .signedOut)
            try await f.signIn(); try await f.load("G1")
            XCTAssertEqual(f.factory.requesters.count, 1)
            XCTAssertEqual(f.http.all.map(\.path), [HarnessHTTP.memberPath, HarnessHTTP.workspacePath])
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.authorized, 1); XCTAssertEqual(calls.forced, [false, false])
        }
    }

    func testNewInstallWipesBeforeRestore() async throws {
        try await exercise { f in
            try await f.seedPersistedGrant()
            XCTAssertFalse(f.marked)
            try await f.start()
            XCTAssertEqual(f.store.log, ["wipe", "load"])
            XCTAssertTrue(f.marked); XCTAssertNil(f.store.bytes)
            XCTAssertEqual(f.model.phase, .signedOut)
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.authorized, 0); XCTAssertTrue(calls.forced.isEmpty)
            XCTAssertTrue(f.http.all.isEmpty)
        }
    }

    func testNewInstallWipeFailureStopsRestore() async throws {
        try await exercise { f in
            try await f.seedPersistedGrant()
            let retained = f.store.bytes
            f.store.failNextWipes(1)
            try await f.start()
            XCTAssertEqual(f.store.log, ["wipe.failed"]); XCTAssertEqual(f.store.bytes, retained)
            XCTAssertFalse(f.marked); XCTAssertEqual(f.model.phase, .signedOut)
            XCTAssertEqual(f.model.noticeKey, "signin.storage")
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.authorized, 0); XCTAssertTrue(calls.forced.isEmpty)
            XCTAssertTrue(f.http.all.isEmpty)
        }
    }

    func testMarkedInstallResumesAndLoadsWorkspace() async throws {
        try await exercise { f in
            try await f.seedPersistedGrant(); f.markInstalled()
            try await f.start(); try await f.load("G1")
            XCTAssertEqual(f.store.log, ["load"])
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.authorized, 0); XCTAssertEqual(calls.forced, [true, false, false])
            XCTAssertEqual(Set(calls.grants.map(\.archive)), [Data("G1".utf8)])
            XCTAssertTrue(f.marked)
        }
    }

    func testPublicActionsAndForegroundReuse() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start(); try await f.signIn(prompt: .create); try await f.load("G1")
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.prompts, [.create])
            let first = try XCTUnwrap(f.factory.requesters.first)
            f.model.setForeground(false); f.model.setForeground(true)
            try await f.load("G1")
            XCTAssertEqual(f.factory.requesters.count, 1); XCTAssertFalse(first.isInvalidated)
            f.model.retryChannels(); try await f.load("G1")
            f.model.signOut(); XCTAssertEqual(f.model.phase, .signedOut); XCTAssertTrue(first.isInvalidated)
            try await f.processed(try XCTUnwrap(f.model.signOutTask))
            try await f.signIn(); try await f.load("G2")
            XCTAssertEqual(f.factory.requesters.count, 2)
            XCTAssertFalse(first === f.factory.requesters.last)
        }
    }

    private func cancelledOldRead(workspace: Bool) async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start(); try await f.signIn()
            let member = try await f.next(HarnessHTTP.memberPath, token: "G1")
            let entry: HarnessRequest
            if workspace {
                try await f.complete(member, task: try XCTUnwrap(f.channels.readTask))
                entry = try await f.next(HarnessHTTP.workspacePath, token: "G1")
            } else { entry = member }
            let oldDone = f.capture(try XCTUnwrap(f.channels.readTask))
            XCTAssertFalse(oldDone.isFinished)
            let old = try XCTUnwrap(f.factory.requesters.first)
            f.model.signOut()
            XCTAssertTrue(old.isInvalidated)
            try await f.wait(entry.stopped); try await f.wait(oldDone)
            XCTAssertTrue(entry.stopped.isFinished); XCTAssertTrue(oldDone.isFinished)
            entry.gate.release(); try await f.wait(entry.finished)
            try await f.processed(try XCTUnwrap(f.model.signOutTask))
            try await f.signIn(); try await f.load("G2")
            XCTAssertEqual(f.factory.requesters.count, 2)
            XCTAssertTrue(old.isInvalidated); XCTAssertTrue(f.marked)
        }
    }

    func testCancelledOldMemberAllowsG2() async throws { try await cancelledOldRead(workspace: false) }
    func testCancelledOldWorkspaceAllowsG2() async throws { try await cancelledOldRead(workspace: true) }

    func testOldSignOutCompletionCannotEndG2() async throws {
        try await exercise(revocationWait: .zero) { f in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let retained = try XCTUnwrap(f.store.bytes)
            let old = try XCTUnwrap(f.factory.requesters.first)
            let revoke = HarnessGate()
            await f.backend.holdRevocation(revoke)
            f.store.failNextWipes(1)
            f.model.signOut()
            let oldDone = f.capture(try XCTUnwrap(f.model.signOutTask))
            try await f.wait(revoke.entered)
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertTrue(f.model.canSignIn)
            XCTAssertTrue(old.isInvalidated); XCTAssertEqual(f.store.bytes, retained)
            XCTAssertEqual(f.store.log.last, "wipe.failed"); XCTAssertFalse(oldDone.isFinished)
            try await f.signIn(); try await f.load("G2")
            XCTAssertFalse(oldDone.isFinished); XCTAssertTrue(revoke.entered.isFinished)
            XCTAssertTrue(f.marked); XCTAssertEqual(f.channels.terminalStrength, .none)
            let phase = f.model.phase, member = f.model.member, workspace = f.model.workspace
            let current = try XCTUnwrap(f.factory.requesters.last)
            let calls = await f.backend.snapshot(), storeCalls = f.store.log
            XCTAssertTrue(f.http.all.suffix(2).allSatisfy { $0.bearer == "Bearer synthetic-G2" })
            revoke.release(); try await f.wait(oldDone)
            XCTAssertEqual(f.model.phase, phase); XCTAssertEqual(f.model.member, member)
            XCTAssertEqual(f.model.workspace, workspace); XCTAssertFalse(current.isInvalidated)
            XCTAssertTrue(f.marked); XCTAssertNil(f.model.noticeKey); XCTAssertEqual(f.channels.terminalStrength, .none)
            XCTAssertEqual(f.store.log, storeCalls)
            let after = await f.backend.snapshot()
            XCTAssertEqual(after.authorized, calls.authorized); XCTAssertEqual(after.forced, calls.forced)
            XCTAssertEqual(after.revoked, calls.revoked)
        }
    }

    func testCurrentLateFailedWipeRearmsNextLaunch() async throws {
        try await exercise { f in
            try await f.seedPersistedGrant(); f.markInstalled()
            try await f.start(); try await f.load("G1")
            let retained = try XCTUnwrap(f.store.bytes)
            let refusal = HarnessGate()
            await f.backend.refuseNextRefresh(refusal)
            f.model.reloadMember()
            let done = f.capture(try XCTUnwrap(f.channels.readTask))
            try await f.wait(refusal.entered)
            XCTAssertFalse(done.isFinished)
            f.model.setForeground(false)
            f.store.failNextWipes(1)
            refusal.release(); try await f.wait(done)
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "session.not_wiped")
            XCTAssertEqual(f.channels.terminalStrength, .signedOutNotWiped)
            XCTAssertEqual(f.store.bytes, retained); XCTAssertEqual(f.store.log.last, "wipe.failed")
            guard !f.marked else { XCTFail("InstallMarkerNotClearedAfterRealFailedWipe"); return }
            let prior = f.store.log
            f.model.signOut(); f.model.reloadMember(); f.model.setForeground(true); f.model.retryChannels()
            XCTAssertEqual(f.store.log, prior); XCTAssertFalse(f.marked)
            let backend = HarnessBackend(), channels = OrganisationChannelsLoader()
            let service = KoderaSignInService(configuration: try XCTUnwrap(f.configuration.signIn), store: f.store, backend: backend)
            let factory = HarnessFactory(service: service)
            let next = AppSessionModel(configuration: f.configuration, service: service, store: f.store,
                                       defaults: f.defaults, channels: channels, requesterFactory: factory.make)
            addTeardownBlock { await next.stopObservingSessionEnds() }
            f.store.clearLog(); f.store.failNextWipes(1)
            try await f.processed(Task { await next.start() })
            XCTAssertEqual(f.store.log, ["wipe.failed"])
            XCTAssertEqual(next.phase, .signedOut); XCTAssertEqual(next.noticeKey, "signin.storage")
            XCTAssertFalse(f.marked); XCTAssertEqual(f.store.bytes, retained)
            let calls = await backend.snapshot()
            XCTAssertEqual(calls.authorized, 0); XCTAssertTrue(calls.forced.isEmpty)
            XCTAssertTrue(factory.requesters.isEmpty)
        }
    }

    // MARK: Failed sends bound to the session (p0-conv)

    private func exerciseConversation(
        _ body: @MainActor (AppHarness, GatedConversationTransport) async throws -> Void
    ) async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let f = try AppHarness(conversationTransport: transport)
        do { try await body(f, transport) }
        catch { try await f.cleanup(); throw error }
        try await f.cleanup()
    }

    private static func waitUntil(_ condition: @MainActor () async -> Bool) async -> Bool {
        let deadline = Date().addingTimeInterval(15)
        while Date() < deadline {
            if Task.isCancelled { return false }
            if await condition() { return true }
            do { try await Task.sleep(nanoseconds: 5_000_000) }
            catch { return false }
        }
        return Task.isCancelled ? false : await condition()
    }

    /// Opens General through the session, loads it and fails one send there; returns the session's store.
    private func failSendInGeneral(_ f: AppHarness, _ transport: GatedConversationTransport,
                                   body: String) async throws -> FailedSendStore {
        guard case let .loaded(snapshot) = f.model.workspace else { XCTFail("workspace not loaded"); throw HarnessFailure() }
        let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first { $0.name == "General" })
        f.model.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(f.model.activeConversation)
        XCTAssertTrue(conversation.failedSends === f.model.failedSends, "the store belongs to the session")
        // The harness workspace does not say whether General is confidential; a plain channel accepts messages.
        conversation.updateChannelSecurity(isConfidential: false)
        await conversation.bootstrap()
        XCTAssertTrue(conversation.canCompose)
        await transport.failSends(true)
        conversation.composerText = body
        await conversation.sendComposerMessage()
        XCTAssertEqual(conversation.messages.last?.deliveryStatus, .failed)
        await transport.failSends(false)
        XCTAssertEqual(f.model.failedSends.count, 1)
        return f.model.failedSends
    }

    /// Reopens General and returns what it shows once loaded, failed messages marked "(not sent)".
    private func generalTimeline(_ f: AppHarness) async throws -> [String] {
        guard case let .loaded(snapshot) = f.model.workspace else { XCTFail("workspace not loaded"); throw HarnessFailure() }
        let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first { $0.name == "General" })
        f.model.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(f.model.activeConversation)
        defer { f.model.closeChannel() }
        await conversation.bootstrap()
        return conversation.messages.map { $0.deliveryStatus == .failed ? $0.body + " (not sent)" : $0.body }
    }

    /// Criterion 5: a failed send survives closing the channel inside the session, never sign-out. Sign-out with the
    /// channel still open releases it before the screen changes, and the next sign-in starts with nothing.
    func testSignOutReleasesFailedSendsAndTheNextSignInStartsEmpty() async throws {
        try await exerciseConversation { f, transport in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let old = try await failSendInGeneral(f, transport, body: "Unsent before sign-out")
            f.model.closeChannel()
            XCTAssertEqual(old.count, 1, "closing the channel only detaches")
            let timeline1 = try await generalTimeline(f)

            XCTAssertEqual(timeline1, ["Bienvenue", "Unsent before sign-out (not sent)"])
            guard case let .loaded(snapshot) = f.model.workspace else { XCTFail("workspace not loaded"); return }
            let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first { $0.name == "General" })
            f.model.openChannel(channel, organisationId: snapshot.organisationId)
            let open = try XCTUnwrap(f.model.activeConversation)

            f.model.signOut()
            XCTAssertEqual(f.model.phase, .signedOut)
            XCTAssertNil(f.model.activeConversation)
            XCTAssertTrue(open.fence.isInvalidated)
            XCTAssertTrue(old.isReleased)
            XCTAssertEqual(old.count, 0)
            XCTAssertTrue(old.sends(organisationId: snapshot.organisationId, channelId: channel.id).isEmpty)
            XCTAssertFalse(f.model.failedSends === old)
            XCTAssertEqual(f.model.failedSends.count, 0)
            try await f.processed(try XCTUnwrap(f.model.signOutTask))

            // A new sign-in (a new grant): nothing from before.
            try await f.signIn(); try await f.load("G2")
            XCTAssertEqual(f.model.failedSends.count, 0)
            let timeline2 = try await generalTimeline(f)

            XCTAssertEqual(timeline2, ["Bienvenue"])
        }
    }

    /// Criterion 5, session ended: a refused renewal ends the session; its failed sends go with it.
    func testEndedSessionReleasesFailedSends() async throws {
        try await exerciseConversation { f, transport in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let old = try await failSendInGeneral(f, transport, body: "Unsent before the session ended")
            let refusal = HarnessGate()
            await f.backend.refuseNextRefresh(refusal)
            f.model.reloadMember()
            let done = f.capture(try XCTUnwrap(f.channels.readTask))
            try await f.wait(refusal.entered)
            XCTAssertEqual(old.count, 1, "still the same session")
            refusal.release(); try await f.wait(done)
            XCTAssertEqual(f.model.phase, .signedOut)
            XCTAssertEqual(f.model.noticeKey, "session.ended")
            XCTAssertNil(f.model.activeConversation)
            XCTAssertTrue(old.isReleased)
            XCTAssertEqual(old.count, 0)
            XCTAssertFalse(f.model.failedSends === old)
            XCTAssertEqual(f.model.failedSends.count, 0)

            try await f.signIn(); try await f.load("G2")
            let timeline3 = try await generalTimeline(f)

            XCTAssertEqual(timeline3, ["Bienvenue"])
        }
    }

    /// Criterion 5 and R3, a session the sign-in service ends on a path the coordinator never hears of: a channel's
    /// own load meets Core's second refusal (or a refused renewal), so the service ends the session there. The
    /// session's failed sends and its open channel go with it all the same.
    func testASessionTheSignInServiceEndsReleasesFailedSends() async throws {
        try await exerciseConversation { f, transport in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let old = try await failSendInGeneral(f, transport, body: "Unsent when the session ended")
            let open = try XCTUnwrap(f.model.activeConversation)
            XCTAssertEqual(open.messages.last?.body, "Unsent when the session ended")

            let served = try await f.service.accessToken(forceRefresh: false).session
            try await f.service.endSessionLocally(servedBy: served)
            let deadline = Date().addingTimeInterval(5)
            while !old.isReleased && Date() < deadline { try await Task.sleep(nanoseconds: 5_000_000) }

            XCTAssertTrue(old.isReleased, "the store of an ended session is released")
            XCTAssertEqual(old.count, 0)
            XCTAssertNil(f.model.activeConversation)
            XCTAssertTrue(open.fence.isInvalidated)
            XCTAssertTrue(open.messages.isEmpty, "the unsent body is no longer on screen")
            XCTAssertFalse(f.model.failedSends === old)
            XCTAssertEqual(f.model.failedSends.count, 0)
        }
    }

    /// A send still on its way when the session ends is held across the purge and the next sign-in. Its answer,
    /// once it comes, writes nothing anywhere: not into the next session's store or channel, and not into the
    /// released store, which stays empty for good.
    func testASendHeldAcrossTheSessionEndNeverWritesIntoTheNextSession() async throws {
        try await exerciseConversation { f, transport in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            guard case let .loaded(snapshot) = f.model.workspace else { XCTFail("workspace not loaded"); return }
            let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first { $0.name == "General" })
            f.model.openChannel(channel, organisationId: snapshot.organisationId)
            let held = try XCTUnwrap(f.model.activeConversation)
            held.updateChannelSecurity(isConfidential: false)
            await held.bootstrap()
            await transport.holdSends(true)
            await transport.answerHeldSendsEvenIfCancelled()
            await transport.failSends(true)
            held.composerText = "On its way when the session ended"
            held.launchFencedTask { await held.sendComposerMessage() }
            let sending = await Self.waitUntil { await transport.sendTransactions.count == 1 }
            XCTAssertTrue(sending)
            let txnId = try XCTUnwrap(held.messages.last?.transactionId)
            let old = f.model.failedSends

            f.model.signOut()
            XCTAssertTrue(old.isReleased)
            XCTAssertEqual(old.count, 0, "nothing is kept for a send whose session ended")
            try await f.processed(try XCTUnwrap(f.model.signOutTask))
            try await f.signIn(); try await f.load("G2")
            let next = f.model.failedSends
            XCTAssertFalse(next === old)
            f.model.openChannel(channel, organisationId: snapshot.organisationId)
            let reopened = try XCTUnwrap(f.model.activeConversation)
            reopened.updateChannelSecurity(isConfidential: false)
            await reopened.bootstrap()

            // The server answers now: the send failed. An acceptance reported to the released store tells nobody.
            await transport.releaseSends()
            await held.waitUntilIdle()
            XCTAssertEqual(next.count, 0, "the next session's store never receives it")
            XCTAssertEqual(old.count, 0)
            XCTAssertTrue(old.isReleased)
            XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"])
            old.accepted(transactionId: txnId, eventId: "$late",
                         organisationId: snapshot.organisationId, channelId: channel.id)
            XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"], "a released store tells nobody anything")
            old.record(FailedSend(transactionId: "txn-late", senderUserId: transport.ownUserId, roomId: nil,
                                  body: "Late", replyToEventId: nil, shownAttachments: [], stagedPayloads: [],
                                  uploadedRefs: [], writtenAtMs: 1),
                       organisationId: snapshot.organisationId, channelId: channel.id)
            XCTAssertEqual(old.count, 0, "a released store refuses every write")
        }
    }

    /// Signing in rotates the session fence: the store it replaces is released for good, so nothing that still
    /// holds it (a conversation of the previous state) can write into it, and the new session starts empty.
    func testSigningInReleasesTheStoreItReplacesForGood() async throws {
        try await exerciseConversation { f, transport in
            let before = f.model.failedSends
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            XCTAssertFalse(f.model.failedSends === before)
            XCTAssertTrue(before.fence.isInvalidated, "the fence rotated, so what it guarded is closed too")
            XCTAssertTrue(before.isReleased)
            before.record(FailedSend(transactionId: "txn-before", senderUserId: transport.ownUserId, roomId: nil,
                                     body: "Before", replyToEventId: nil, shownAttachments: [], stagedPayloads: [],
                                     uploadedRefs: [], writtenAtMs: 1),
                          organisationId: HarnessHTTP.organisation, channelId: "any")
            XCTAssertEqual(before.count, 0)
            XCTAssertFalse(f.model.failedSends.isReleased)
            XCTAssertEqual(f.model.failedSends.count, 0)
        }
    }

    /// Criterion 5, organisation change: the loaded workspace now belongs to another organisation. The session's
    /// failed sends are released in the same update that brings that workspace, so it is never shown with them.
    func testOrganisationChangeReleasesFailedSends() async throws {
        try await exerciseConversation { f, transport in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let old = try await failSendInGeneral(f, transport, body: "Unsent in the first organisation")
            guard case let .loaded(snapshot) = f.model.workspace else { XCTFail("workspace not loaded"); return }
            let other = WorkspaceSnapshot(organisationId: "7a1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f", state: snapshot.state,
                                          setup: snapshot.setup, canInitialise: snapshot.canInitialise, id: snapshot.id,
                                          categories: snapshot.categories,
                                          uncategorisedChannels: snapshot.uncategorisedChannels)
            var state = OrganisationChannelsLoader.State()
            state.member = f.model.member
            state.workspace = .loaded(other)
            // The loader's own change handler, as it runs when a reload returns another organisation's workspace.
            f.channels.onChange(state)
            XCTAssertTrue(old.isReleased)
            XCTAssertEqual(old.count, 0)
            XCTAssertNil(f.model.activeConversation)
            XCTAssertFalse(f.model.failedSends === old)
            XCTAssertEqual(f.model.failedSends.count, 0)
            XCTAssertTrue(f.model.failedSends.sends(organisationId: snapshot.organisationId,
                                                    channelId: snapshot.uncategorisedChannels[0].id).isEmpty)
        }
    }

    // MARK: Cancel (p0-entry)

    /// Starts a sign-in whose browser step the backend holds, and waits until it is held.
    private func heldSignIn(_ f: AppHarness) async throws -> (HarnessGate, Task<Void, Never>) {
        let browser = HarnessGate()
        await f.backend.holdAuthorization(browser)
        XCTAssertTrue(f.model.canSignIn)
        f.model.signIn(issuer: AppHarness.issuer)
        let attempt = try XCTUnwrap(f.model.signInTask)
        try await f.wait(browser.entered)
        XCTAssertEqual(f.model.phase, .signingIn)
        return (browser, attempt)
    }

    /// Cancel during the browser step: the busy state stays until the service answers; on true the screen is
    /// signed out with the neutral notice, the start buttons stay disabled until the attempt returns, the
    /// attempt writes nothing, and a new attempt then runs normally.
    func testCancelDuringTheBrowserStepEndsSignedOutAndWritesNothing() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start()
            f.store.clearLog()
            let (browser, attempt) = try await heldSignIn(f)
            XCTAssertTrue(f.model.canCancelSignIn)
            f.model.cancelSignIn()
            XCTAssertTrue(f.model.isCancellingSignIn); XCTAssertFalse(f.model.canCancelSignIn)
            XCTAssertEqual(f.model.phase, .signingIn); XCTAssertNil(f.model.noticeKey)
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            XCTAssertFalse(f.model.isCancellingSignIn); XCTAssertNil(f.model.signInAttempt)
            XCTAssertTrue(f.model.isCancelledSignInReturning); XCTAssertFalse(f.model.canSignIn)
            f.model.signIn(issuer: AppHarness.issuer)
            XCTAssertEqual(f.model.phase, .signedOut, "a new attempt started before the cancelled one returned")
            browser.release()
            try await f.processed(attempt)
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            XCTAssertFalse(f.model.isCancelledSignInReturning); XCTAssertTrue(f.model.canSignIn)
            XCTAssertFalse(f.store.log.contains("save"), "the cancelled attempt wrote its grant")
            XCTAssertNil(f.store.bytes)
            XCTAssertTrue(f.factory.requesters.isEmpty)
            try await f.signIn(); try await f.load("G2")
            XCTAssertEqual(f.store.log.filter { $0 == "save" }.count, 1)
        }
    }

    /// Cancel right after the tap, whether or not the attempt has reached the service yet: signed out, the
    /// neutral notice, nothing written.
    func testCancelRightAfterTheTapWritesNothing() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start()
            f.store.clearLog()
            let browser = HarnessGate()
            await f.backend.holdAuthorization(browser)
            f.model.signIn(issuer: AppHarness.issuer)
            let attempt = try XCTUnwrap(f.model.signInTask)
            f.model.cancelSignIn()
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            browser.release()
            try await f.processed(attempt)
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            XCTAssertTrue(f.model.canSignIn)
            XCTAssertFalse(f.store.log.contains("save")); XCTAssertNil(f.store.bytes)
            let calls = await f.backend.snapshot()
            XCTAssertLessThanOrEqual(calls.authorized, 1)
        }
    }

    /// Cancel while an earlier sign-out's revocation is awaited: the attempt returns at once, without
    /// waiting for the revocation, and the backend is never asked for it.
    func testCancelWhileARevocationIsAwaitedEndsSignedOut() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start(); try await f.signIn(); try await f.load("G1")
            let revoke = HarnessGate()
            await f.backend.holdRevocation(revoke)
            f.model.signOut()
            let signingOut = f.capture(try XCTUnwrap(f.model.signOutTask))
            try await f.wait(revoke.entered)
            XCTAssertTrue(f.model.canSignIn)
            f.store.clearLog()
            f.model.signIn(issuer: AppHarness.issuer)
            let attempt = try XCTUnwrap(f.model.signInTask)
            try await Task.sleep(for: .milliseconds(50))
            f.model.cancelSignIn()
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            XCTAssertEqual(f.model.phase, .signedOut); XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            try await f.processed(attempt)
            XCTAssertFalse(signingOut.isFinished, "the attempt waited for the revocation")
            XCTAssertTrue(f.model.canSignIn)
            let calls = await f.backend.snapshot()
            XCTAssertEqual(calls.authorized, 1, "the backend was asked for the cancelled attempt")
            XCTAssertFalse(f.store.log.contains("save")); XCTAssertNil(f.store.bytes)
            revoke.release(); try await f.wait(signingOut)
        }
    }

    /// A Cancel that reaches the service after the grant is stored is answered false: the ticket is kept,
    /// no notice is shown, and the screen follows the signed-in completion.
    func testCancelAnsweredFalseKeepsTheTicketAndSignsIn() async throws {
        try await exercise(wrapService: { StoredFirstService(inner: $0) }) { f in
            let wrapper = try XCTUnwrap(f.supplied as? StoredFirstService)
            f.markInstalled(); try await f.start()
            f.model.signIn(issuer: AppHarness.issuer)
            let attempt = try XCTUnwrap(f.model.signInTask)
            try await f.wait(wrapper.stored)
            f.model.cancelSignIn()
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            XCTAssertEqual(f.model.phase, .signingIn); XCTAssertNil(f.model.noticeKey)
            XCTAssertFalse(f.model.isCancellingSignIn); XCTAssertNotNil(f.model.signInAttempt)
            wrapper.completion.release()
            try await f.processed(attempt)
            try await f.load("G1")
            XCTAssertNil(f.model.noticeKey)
            XCTAssertNotNil(f.store.bytes)
        }
    }

    /// The attempt fails while its Cancel waits for the service's answer, and the failure comes back first:
    /// the busy state stays until the answer, and a true answer wins for its ticket. The screen ends signed
    /// out with "Sign-in cancelled.", never with the failure's error.
    func testCancelAnsweredTrueWinsOverAFailureThatReturnsFirst() async throws {
        try await exercise(wrapService: { FailsWhileCancellingService(inner: $0) }) { f in
            let wrapper = try XCTUnwrap(f.supplied as? FailsWhileCancellingService)
            f.markInstalled(); try await f.start()
            f.model.signIn(issuer: AppHarness.issuer)
            let attempt = try XCTUnwrap(f.model.signInTask)
            try await f.wait(wrapper.failure.entered)
            f.model.cancelSignIn()
            let cancel = try XCTUnwrap(f.model.signInCancelTask)
            try await f.wait(wrapper.cancelAnswer.entered)
            wrapper.failure.release()
            try await f.wait(wrapper.failed)
            // Let the failed attempt reach the App model while the Cancel is still unanswered.
            for _ in 0..<20 { await Task.yield() }
            try await Task.sleep(for: .milliseconds(50))
            XCTAssertEqual(f.model.phase, .signingIn, "the failure ended the attempt before the Cancel's answer")
            XCTAssertNil(f.model.noticeKey)
            XCTAssertTrue(f.model.isCancellingSignIn)
            wrapper.cancelAnswer.release()
            try await f.processed(cancel)
            try await f.processed(attempt)
            XCTAssertEqual(f.model.phase, .signedOut)
            XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            XCTAssertNil(f.model.signInAttempt); XCTAssertFalse(f.model.isCancellingSignIn)
            XCTAssertFalse(f.model.isCancelledSignInReturning); XCTAssertTrue(f.model.canSignIn)
            XCTAssertFalse(f.store.log.contains("save")); XCTAssertNil(f.store.bytes)
        }
    }

    /// A cancelled attempt that could not delete the copy it replaced still applies that result, whatever the
    /// ticket: the next launch wipes first, and the screen says so.
    func testCancelledAttemptStillAppliesSessionNotWiped() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start()
            try await f.seedPersistedGrant()
            f.store.failNextWipes(2)
            let (browser, attempt) = try await heldSignIn(f)
            f.model.cancelSignIn()
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            browser.release()
            try await f.processed(attempt)
            XCTAssertEqual(f.model.phase, .signedOut)
            XCTAssertEqual(f.model.noticeKey, "session.not_wiped")
            XCTAssertFalse(f.marked, "the next launch would restore before wiping")
            XCTAssertEqual(f.channels.terminalStrength, .signedOutNotWiped)
            XCTAssertFalse(f.store.log.contains("save"))
            f.model.clearNotice()
            XCTAssertEqual(f.model.noticeKey, "session.not_wiped", "a new lookup hid the wipe still owed")
        }
    }

    /// Starting any new attempt clears the last notice, so "Sign-in cancelled." never shows with "Signing in…".
    func testNoticeIsClearedWhenANewAttemptStarts() async throws {
        try await exercise { f in
            f.markInstalled(); try await f.start()
            let (browser, attempt) = try await heldSignIn(f)
            f.model.cancelSignIn()
            try await f.processed(try XCTUnwrap(f.model.signInCancelTask))
            browser.release(); try await f.processed(attempt)
            XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            f.model.clearNotice()
            XCTAssertNil(f.model.noticeKey)
            f.model.noteLookupCancelled()
            XCTAssertEqual(f.model.noticeKey, "signin.cancelled")
            let next = HarnessGate()
            await f.backend.holdAuthorization(next)
            f.model.signIn(issuer: AppHarness.issuer)
            XCTAssertEqual(f.model.phase, .signingIn)
            XCTAssertNil(f.model.noticeKey, "Sign-in cancelled. shown with Signing in…")
            try await f.wait(next.entered)
            next.release()
            try await f.processed(try XCTUnwrap(f.model.signInTask))
            try await f.load("G2")
        }
    }
}

@MainActor
final class ProximityCompositionTests: XCTestCase {
    private func exercise(conversationTransport: (any ChannelConversationTransport)? = nil,
                          _ body: @MainActor (AppHarness) async throws -> Void) async throws {
        let fixture = try AppHarness(conversationTransport: conversationTransport)
        do { try await body(fixture) }
        catch { try await fixture.cleanup(); throw error }
        try await fixture.cleanup()
    }

    private func awaitPreparation(_ fixture: AppHarness) async throws {
        if !fixture.model.isPreparingProximity { return }
        let settled = HarnessSignal("bounded authenticated radio preparation settled")
        let watch = fixture.model.$isPreparingProximity.sink { preparing in
            if !preparing { settled.finish() }
        }
        defer { watch.cancel() }
        if !fixture.model.isPreparingProximity { settled.finish() }
        try await fixture.wait(settled)
    }

    private func awaitBrokerPeers(_ fixture: AppHarness) async throws {
        if !fixture.model.proximityRadioSession.peers.isEmpty { return }
        let discovered = HarnessSignal("proximity broker peers merged")
        let watch = fixture.model.proximityRadioSession.$peers.sink { peers in
            if !peers.isEmpty { discovered.finish() }
        }
        defer { watch.cancel() }
        if !fixture.model.proximityRadioSession.peers.isEmpty { discovered.finish() }
        try await fixture.wait(discovered)
    }

    func testActivationMergesBrokerPeersAndLeaveAndBackgroundRemovePresence() async throws {
        try await exercise { fixture in
            try await fixture.start()
            try await fixture.signIn()
            try await fixture.load("G1")
            XCTAssertTrue(fixture.model.canActivateProximity)
            fixture.model.leaveProximitySession()
            await fixture.model.proximityDepartureTask?.value
            XCTAssertFalse(fixture.http.all.contains(where: { $0.path.hasPrefix(HarnessHTTP.presencePrefix) }))
            XCTAssertNil(fixture.model.proximityRadioSession.organisationId)
            fixture.model.proximityRadioSession.selectedDuration = .minutes15
            fixture.model.proximityRadioSession.statusNote = "Available"
            fixture.model.activateProximity()
            let request = try await fixture.next(HarnessHTTP.proximityPath, token: "G1")
            request.gate.release()
            try await fixture.wait(request.finished)
            try await awaitPreparation(fixture)
            XCTAssertNil(fixture.model.proximityPreparationErrorKey)
            XCTAssertEqual(fixture.model.proximityRadioSession.organisationId, "0192f3a4-5b6c-7d8e-9f01-23456789abcd")
            XCTAssertTrue(fixture.model.proximityRadioSession.hasForegroundConsent)
            XCTAssertTrue(fixture.model.proximityRadioSession.isSessionActive)
            XCTAssertNotNil(fixture.model.proximityRadioSession.lastRadioWarning)
            try await awaitBrokerPeers(fixture)
            XCTAssertEqual(fixture.model.proximityRadioSession.peers.first?.handle, "nearby-member")
            let requests = fixture.http.all
            let presence = try XCTUnwrap(requests.first(where: { $0.path.hasSuffix("checkin") }))
            let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: try XCTUnwrap(presence.body)) as? [String: Any])
            XCTAssertNil(fields["handle"])
            XCTAssertEqual(fields["status_note"] as? String, "Available")
            XCTAssertTrue((899...900).contains(try XCTUnwrap(fields["ttl_seconds"] as? UInt64)))
            fixture.model.leaveProximitySession()
            XCTAssertFalse(fixture.model.isPreparingProximity)
            XCTAssertNil(fixture.model.proximityPreparationErrorKey)
            XCTAssertFalse(fixture.model.proximityRadioSession.isSessionActive)
            await fixture.model.proximityDepartureTask?.value
            XCTAssertTrue(fixture.model.proximityRadioSession.peers.isEmpty)
            let count = fixture.http.all.count
            try await Task.sleep(for: .milliseconds(30))
            XCTAssertEqual(fixture.http.all.count, count)
            fixture.model.prepareProximity()
            let restarted = try await fixture.next(HarnessHTTP.proximityPath, token: "G1")
            restarted.gate.release()
            try await fixture.wait(restarted.finished)
            try await awaitPreparation(fixture)
            XCTAssertTrue(fixture.model.proximityRadioSession.isSessionActive)
            fixture.model.setForeground(false)
            await fixture.model.proximityDepartureTask?.value
            XCTAssertNil(fixture.model.proximityRadioSession.organisationId)
            XCTAssertFalse(fixture.model.proximityRadioSession.hasForegroundConsent)
            XCTAssertNil(fixture.model.proximityRadioSession.activeTokenHex)
            fixture.model.proximityRadioSession.statusNote = "Still typed"
            fixture.model.signOut()
            try await fixture.processed(try XCTUnwrap(fixture.model.signOutTask))
            XCTAssertEqual(fixture.model.proximityRadioSession.statusNote, "")
        }
    }

    func testProximityOpensOnlyNamedTextWithoutFallback() async throws {
        try await exercise { fixture in
            try await fixture.start()
            try await fixture.signIn()
            try await fixture.load("G1")
            XCTAssertEqual(fixture.model.proximityTextChannel?.name, "PROXIMITY")
            fixture.model.openProximityChannel()
            XCTAssertEqual(fixture.model.activeConversation?.scope.channelId, "0192f3a4-5b6c-7d8e-9f01-23456789abd0")
            fixture.model.closeChannel()
            fixture.http.useFallbackChannel()
            fixture.model.retryChannels()
            try await fixture.load("G1")
            XCTAssertNil(fixture.model.proximityTextChannel)
            fixture.model.openProximityChannel()
            XCTAssertNil(fixture.model.activeConversation)
            fixture.model.proximityRadioSession.statusNote = "Switching org"
            fixture.model.selectOrganisation(id: HarnessHTTP.organisation, slug: "example")
            XCTAssertEqual(fixture.model.proximityRadioSession.statusNote, "")
            fixture.model.signOut()
            try await fixture.processed(try XCTUnwrap(fixture.model.signOutTask))
            fixture.model.openProximityChannel()
            XCTAssertNil(fixture.model.activeConversation)
        }
    }

    /// The App's own scene path: `RootView`'s `SceneLifecycleBridge`, hosted in a window and fed scene phases
    /// through the environment. The sign-in alert's `.inactive` keeps the open channel's first load, only
    /// `.background` stops its updates, and coming back resumes them. Mapping the phase as `phase == .active`
    /// in the bridge fails here.
    func testInactiveScenePhaseKeepsTheOpenChannelsFirstLoad() async throws {
        let transport = GatedConversationTransport()
        try await exercise(conversationTransport: transport) { fixture in
            try await fixture.start()
            try await fixture.signIn()
            try await fixture.load("G1")
            let driver = ScenePhaseDriver()
            let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
            let window = UIWindow(windowScene: windowScene)
            window.rootViewController = UIHostingController(rootView: SceneBridgeHost(driver: driver, session: fixture.model))
            window.isHidden = false
            defer { window.isHidden = true; window.rootViewController = nil }
            let appeared = await Self.waitUntil { fixture.model.isForegroundActive && fixture.model.isSceneVisible }
            XCTAssertTrue(appeared, "the hosted bridge never handed .active to the session")

            guard case let .loaded(snapshot) = fixture.model.workspace else { XCTFail("workspace not loaded"); return }
            let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first { $0.kind == .text && $0.lifecycle == .active })
            fixture.model.openChannel(channel, organisationId: snapshot.organisationId)
            let conversation = try XCTUnwrap(fixture.model.activeConversation)
            conversation.startSyncLoop()
            let entered = await Self.waitUntil { await transport.bootstrapCalls == 1 }
            XCTAssertTrue(entered, "the first load never started")

            driver.phase = .inactive
            let delivered = await Self.waitUntil { !fixture.model.isForegroundActive }
            XCTAssertTrue(delivered, "the bridge never delivered .inactive")
            XCTAssertTrue(fixture.model.isSceneVisible, "an alert over the app hid the scene")
            XCTAssertTrue(conversation.isForeground, "an alert over the app took the channel out of the foreground")
            XCTAssertTrue(conversation.isSyncLoopRunning)

            await transport.releaseBootstrap()
            let loaded = await Self.waitUntil { !conversation.messages.isEmpty }
            XCTAssertTrue(loaded)
            let cancelled = await transport.bootstrapSawCancellation
            XCTAssertFalse(cancelled, "the alert's .inactive cancelled the first load and its sign-in")
            XCTAssertTrue(conversation.isSyncLoopRunning, "the alert's .inactive stopped live updates")

            driver.phase = .background
            let backgrounded = await Self.waitUntil { !conversation.isForeground }
            XCTAssertTrue(backgrounded, "background must take the channel out of the foreground")
            XCTAssertFalse(conversation.isSyncLoopRunning, "background must stop live updates")
            // Coming back passes through .inactive, which is visible again.
            driver.phase = .inactive
            let visibleAgain = await Self.waitUntil { fixture.model.isSceneVisible }
            XCTAssertTrue(visibleAgain)
            // Acknowledging the model happens inside SwiftUI's onChange. Finish that display frame before
            // changing the input again, so the two environment transitions cannot collapse into one update.
            await SceneFrameWitness().next()
            driver.phase = .active
            let resumed = await Self.waitUntil { fixture.model.isForegroundActive }
            XCTAssertTrue(resumed)
            XCTAssertTrue(conversation.isForeground)
            XCTAssertTrue(conversation.isSyncLoopRunning, "coming back must resume live updates")
            try await fixture.load("G1")
            fixture.model.closeChannel()
            XCTAssertNil(fixture.model.activeConversation)
        }
    }

    private static func waitUntil(_ condition: @MainActor () async -> Bool) async -> Bool {
        let deadline = Date().addingTimeInterval(15)
        while Date() < deadline {
            if Task.isCancelled { return false }
            if await condition() { return true }
            do { try await Task.sleep(nanoseconds: 5_000_000) }
            catch { return false }
        }
        return Task.isCancelled ? false : await condition()
    }

    func testOldOwnerBootstrapCannotGrantRadioConsentToReplacementSession() async throws {
        try await exercise { fixture in
            try await fixture.start()
            try await fixture.signIn()
            try await fixture.load("G1")
            fixture.model.prepareProximity()
            let old = try await fixture.next(HarnessHTTP.proximityPath, token: "G1")
            fixture.model.signOut()
            try await fixture.processed(try XCTUnwrap(fixture.model.signOutTask))
            try await fixture.signIn()
            try await fixture.load("G2")
            old.gate.release()
            try await fixture.wait(old.finished)
            XCTAssertFalse(fixture.model.isPreparingProximity)
            XCTAssertNil(fixture.model.proximityRadioSession.organisationId)
            XCTAssertFalse(fixture.model.proximityRadioSession.hasForegroundConsent)
            fixture.assertLoaded("G2")
        }
    }
}

@MainActor
private final class ScenePhaseDriver: ObservableObject {
    @Published var phase: ScenePhase = .active
}

/// Stands in for the window's own scene phase, so the test feeds `RootView`'s bridge the phases it chooses.
private struct SceneBridgeHost: View {
    @ObservedObject var driver: ScenePhaseDriver
    let session: AppSessionModel

    var body: some View {
        Color.clear
            .modifier(SceneLifecycleBridge(session: session))
            .environment(\.scenePhase, driver.phase)
    }
}

/// A real frame boundary, rather than a timing delay, between synthetic scene transitions.
@MainActor
private final class SceneFrameWitness: NSObject {
    private var completion: CheckedContinuation<Void, Never>?
    func next() async {
        await withCheckedContinuation { completion in
            self.completion = completion
            let link = CADisplayLink(target: self, selector: #selector(frame(_:)))
            link.add(to: .main, forMode: .common)
        }
    }
    @objc private func frame(_ link: CADisplayLink) {
        link.invalidate()
        completion?.resume()
        completion = nil
    }
}
