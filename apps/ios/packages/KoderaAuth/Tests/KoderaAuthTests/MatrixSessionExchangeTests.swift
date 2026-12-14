import Foundation
import XCTest
import KoderaClient
import KoderaDomain
@testable import KoderaAuth

/// IO2's exchange client: the switch, where the credential is sent, the hardened session and the answer
/// table (SRV-ADR-0027 client rows). Synthetic values only; no network.
final class MatrixSessionExchangeTests: XCTestCase {
    private static let server = "atelier.kodera.test"
    private static let url = "https://atelier.kodera.test/_kodera/matrix/session"
    private static let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private static let installationId = "AAAAAAAAAAAAAAAAAAAAAA"
    private static var userId: String { "@\(subject):\(server)" }
    private static let sessionJSON = #"{"user_id":"@6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f:atelier.kodera.test","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_1","refresh_token":"mar_1","expires_in_ms":300000}"#

    override func setUp() { ExchangeFixture.install([]) }

    private func endpoint() throws -> MatrixSessionExchangeEndpoint {
        try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(Self.url, serverName: Self.server))
    }

    private func exchanger(_ tokens: FakeIDTokens, sleeps: SleepLog = SleepLog(), unit: Double = 0,
                           fence: SessionFence = SessionFence(), enabled: Bool = true,
                           lookup: TenantExchangeLookup? = nil, lookups: SleepLog = SleepLog(),
                           clock: TestClock = TestClock(),
                           deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines()) throws -> MatrixSessionExchanger? {
        let advertised = try lookup ?? .advertised(endpoint())
        let wiring = MatrixSessionExchangeWiring(isEnabled: enabled, interactiveFallbackAvailable: false,
                                                 sleep: { sleeps.record($0); clock.advance($0) }, unit: { unit },
                                                 now: { clock.now }, deadlines: deadlines)
        return wiring.makeExchanger(lookup: { _ in lookups.record(.zero); return advertised },
            installationId: { Self.installationId }, idTokens: tokens,
            fence: fence, loopback: .refuse, protocolClass: ExchangeFixture.self)
    }

    private static var request: MatrixExchangeRequest {
        MatrixExchangeRequest(reason: .noSession, serverName: server, expectedUserId: userId)
    }

    private func run(_ exchanger: MatrixSessionExchanger?) async -> Result<MatrixExchangeResult, MatrixClientFailure> {
        guard let exchanger else { return .success(.notOffered) }
        do { return .success(try await exchanger(Self.request)) } catch { return .failure(error) }
    }

    private var exchangeRequests: [URLRequest] { ExchangeFixture.requests.filter { $0.url?.path == "/_kodera/matrix/session" } }

    private static func json(_ status: Int, _ body: String = "{}", retryAfter: Int? = nil) -> ExchangeFixture.Response {
        var headers = ["Content-Type": status == 200 ? "application/json" : "application/problem+json"]
        if let retryAfter { headers["Retry-After"] = String(retryAfter) }
        return .body(status: status, headers: headers, body: Data(body.utf8))
    }

    // MARK: The switch

    func testProductionEnablesExchangeAndTheDarkSwitchSendsNothing() async throws {
        XCTAssertTrue(MatrixSessionExchangeSwitch.isCompiledOn)
        XCTAssertTrue(MatrixSessionExchangeWiring.production.isEnabled)
        XCTAssertFalse(MatrixSessionExchangeWiring.production.interactiveFallbackAvailable)
        let tokens = FakeIDTokens(), lookups = SleepLog()
        ExchangeFixture.install([Self.json(200, Self.sessionJSON)])
        // Core advertises a valid URL, and still nothing is read, asked for or sent.
        let off = try exchanger(tokens, enabled: false, lookups: lookups)
        switch off { case .none: break; case .some: XCTFail("the switch is off") }
        let advertised = TenantExchangeLookup.advertised(try endpoint())
        let production = MatrixSessionExchangeWiring.production.makeExchanger(
            lookup: { _ in lookups.record(.zero); return advertised }, installationId: { MatrixSessionExchangeTests.installationId },
            idTokens: tokens, fence: SessionFence(), loopback: .refuse, protocolClass: ExchangeFixture.self)
        switch production { case .some: break; case .none: XCTFail("production enables exchange") }
        XCTAssertTrue(lookups.values.isEmpty)
        do { let observed = await tokens.issued; XCTAssertEqual(observed, 0) }
        XCTAssertTrue(ExchangeFixture.requests.isEmpty)
    }

    func testWithTheSwitchOnAnAdvertisedURLIsExchanged() async throws {
        let tokens = FakeIDTokens()
        ExchangeFixture.install([Self.json(200, Self.sessionJSON)])
        guard case let .success(.session(session)) = await run(try exchanger(tokens)) else { return XCTFail() }
        XCTAssertEqual(session.userId, Self.userId)
        XCTAssertEqual(session.homeserverOrigin, "https://atelier.kodera.test")
        XCTAssertEqual(session.deviceId, "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ")
        let request = try XCTUnwrap(ExchangeFixture.requests.first)
        XCTAssertEqual(ExchangeFixture.requests.count, 1)
        XCTAssertEqual(request.url?.absoluteString, Self.url)
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer idt-1")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Cache-Control"), "no-store")
        XCTAssertNil(request.value(forHTTPHeaderField: "Cookie"))
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: ExchangeFixture.body(request)) as? [String: String])
        // Only the app role: never notifications until B2 ships the extension.
        XCTAssertEqual(body, ["installation_id": Self.installationId, "role": "app"])
    }

    func testNoRequestWhenCoreAdvertisesNothingUsable() async throws {
        for lookup in [TenantExchangeLookup.notAdvertised, .unavailable] {
            let tokens = FakeIDTokens()
            do { let observed = await run(try exchanger(tokens, lookup: lookup)); XCTAssertEqual(observed, .success(.notOffered)) }
            do { let observed = await tokens.issued; XCTAssertEqual(observed, 0) }
        }
        XCTAssertTrue(ExchangeFixture.requests.isEmpty)
    }

    // MARK: The session

    func testTheSessionIsHardenedAgainstProxiesCachesCookiesAndRedirects() async throws {
        let config = ExchangeHTTPTransport.configuration(protocolClass: nil)
        XCTAssertEqual(config.connectionProxyDictionary?.count, 0)
        XCTAssertNotNil(config.connectionProxyDictionary)
        XCTAssertNil(config.urlCache)
        XCTAssertNil(config.httpCookieStorage)
        XCTAssertNil(config.urlCredentialStorage)
        XCTAssertFalse(config.httpShouldSetCookies)
        XCTAssertEqual(config.httpCookieAcceptPolicy, .never)
        XCTAssertEqual(config.requestCachePolicy, .reloadIgnoringLocalCacheData)

        let tokens = FakeIDTokens()
        ExchangeFixture.install([.redirect(status: 307, location: "https://evil.test/_kodera/matrix/session")])
        do { let observed = await run(try exchanger(tokens)); XCTAssertEqual(observed, .success(.unavailable)) }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.host }, ["atelier.kodera.test"])
    }

    // MARK: The answer table

    func testNotFoundAndMethodNotAllowedAreUnavailableAtOnce() async throws {
        for status in [404, 405] {
            let tokens = FakeIDTokens(), sleeps = SleepLog()
            ExchangeFixture.install([Self.json(status)])
            do { let observed = await run(try exchanger(tokens, sleeps: sleeps)); XCTAssertEqual(observed, .success(.unavailable)) }
            XCTAssertEqual(ExchangeFixture.requests.count, 1)
            XCTAssertTrue(sleeps.values.isEmpty)
        }
    }

    func testPersistentServerErrorsBackOffAbout15_30_60SecondsThenFallBack() async throws {
        for (status, unit, bounds) in [(503, 0.0, [15.0, 30, 60]), (502, 0.999, [18.0, 36, 72]), (504, 0.5, [16.5, 33, 66])] {
            let tokens = FakeIDTokens(), sleeps = SleepLog()
            ExchangeFixture.install([Self.json(status, retryAfter: 15)])
            do { let observed = await run(try exchanger(tokens, sleeps: sleeps, unit: unit)); XCTAssertEqual(observed, .success(.unavailable)) }
            XCTAssertEqual(ExchangeFixture.requests.count, 4)
            for (slept, expected) in zip(sleeps.seconds, bounds) { XCTAssertEqual(slept, expected, accuracy: 0.05) }
            XCTAssertEqual(sleeps.values.count, 3)
            // Each attempt with a fresh ID token.
            XCTAssertEqual(Set(ExchangeFixture.requests.compactMap { $0.value(forHTTPHeaderField: "Authorization") }).count, 4)
        }
    }

    func testTheJitterStaysWithinTwentyPercentAndALongerRetryAfterIsHonoured() {
        for n in 1...3 {
            let base = [15.0, 30, 60][n - 1]
            let low = MatrixSessionExchangeBackoff.delay(retry: n, retryAfter: nil, unit: 0)
            let high = MatrixSessionExchangeBackoff.delay(retry: n, retryAfter: nil, unit: 0.999_999)
            XCTAssertEqual(low, .seconds(base))
            XCTAssertLessThanOrEqual(high, .milliseconds(Int64(base * 1.2 * 1000)))
            XCTAssertGreaterThan(high, low)
        }
        XCTAssertEqual(MatrixSessionExchangeBackoff.delay(retry: 3, retryAfter: 90, unit: 0), .seconds(90))
        XCTAssertEqual(MatrixSessionExchangeBackoff.delay(retry: 1, retryAfter: 45, unit: 0), .seconds(45))
    }

    func testARecoveryDuringTheBackOffEstablishesTheSession() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        ExchangeFixture.install([Self.json(503, retryAfter: 90), Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(tokens, sleeps: sleeps)) else { return XCTFail() }
        XCTAssertEqual(sleeps.seconds, [90])
    }

    func testTransportFailuresBackOffThenEndWithoutFallback() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        ExchangeFixture.install([.failure(.notConnectedToInternet)])
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps)); XCTAssertEqual(observed, .failure(.transport(.offline))) }
        XCTAssertEqual(ExchangeFixture.requests.count, 4)
        XCTAssertEqual(sleeps.seconds, [15, 30, 60])
    }

    func testConflictIsRetriedOnceWithAFreshIDTokenThenFallsBack() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        ExchangeFixture.install([Self.json(409, retryAfter: 7), Self.json(409, retryAfter: 7), Self.json(200, Self.sessionJSON)])
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps)); XCTAssertEqual(observed, .success(.unavailable)) }
        XCTAssertEqual(ExchangeFixture.requests.count, 2)
        XCTAssertEqual(sleeps.seconds, [7])
        XCTAssertEqual(ExchangeFixture.requests.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer idt-1", "Bearer idt-2"])

        let second = FakeIDTokens()
        ExchangeFixture.install([Self.json(409, retryAfter: 30), Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(second)) else { return XCTFail() }
    }

    func testAlternatingConflictAndServerErrorsStopWithinCombinedRetryCap() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        let alternating = (0..<12).map { index in
            index.isMultiple(of: 2) ? Self.json(409, retryAfter: 5) : Self.json(503, retryAfter: 5)
        }
        ExchangeFixture.install(alternating)
        do {
            let observed = await run(try exchanger(tokens, sleeps: sleeps))
            XCTAssertEqual(observed, .success(.unavailable))
        }
        XCTAssertEqual(ExchangeFixture.requests.count, MatrixSessionExchangeBackoff.maxRetries * 2 + 1)
        XCTAssertEqual(sleeps.seconds.count, MatrixSessionExchangeBackoff.maxRetries * 2)
    }

    func testUnauthenticatedIsRetriedOnceWithAFreshIDToken() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        ExchangeFixture.install([Self.json(401), Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(tokens, sleeps: sleeps)) else { return XCTFail() }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer idt-1", "Bearer idt-2"])
        XCTAssertTrue(sleeps.values.isEmpty)
        do { let observed = await tokens.localEnds; XCTAssertEqual(observed, 0) }
        do { let observed = await tokens.signOuts; XCTAssertEqual(observed, 0) }
    }

    func testUnauthenticatedForbiddenAndRateLimitedNeverFallBack() async throws {
        let tokens = FakeIDTokens(), sleeps = SleepLog()
        ExchangeFixture.install([Self.json(401)])
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps)); XCTAssertEqual(observed, .failure(.identityUnavailable)) }
        // A second 401, with a second fresh ID token, ends the attempt.
        XCTAssertEqual(ExchangeFixture.requests.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer idt-1", "Bearer idt-2"])
        do { let observed = await tokens.issued; XCTAssertEqual(observed, 2) }
        // A 401 from the exchange is not Core's 401: the Core session is neither ended nor signed out.
        do { let observed = await tokens.localEnds; XCTAssertEqual(observed, 0) }
        do { let observed = await tokens.signOuts; XCTAssertEqual(observed, 0) }

        ExchangeFixture.install([Self.json(403)])
        do { let observed = await run(try exchanger(FakeIDTokens(), sleeps: sleeps)); XCTAssertEqual(observed, .failure(.accessEnded)) }
        XCTAssertEqual(ExchangeFixture.requests.count, 1)
        XCTAssertTrue(sleeps.values.isEmpty)

        let limited = SleepLog()
        ExchangeFixture.install([Self.json(429, retryAfter: 12)])
        do { let observed = await run(try exchanger(FakeIDTokens(), sleeps: limited)); XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(ExchangeFixture.requests.count, 4)
        XCTAssertEqual(limited.seconds, [12, 12, 12])
    }

    func testTheForegroundSleepCapIs360SecondsJitterIncluded() {
        XCTAssertEqual(MatrixSessionExchangeBackoff.longestWait, 300)
        XCTAssertEqual(MatrixSessionExchangeBackoff.longestForegroundSleep, 360)
    }

    func testALongServerErrorWaitIsKeptAndNeverFallsBackAtTheFirstError() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines(), sleeps = SleepLog()
        let tokens = FakeIDTokens()
        ExchangeFixture.install([Self.json(503, retryAfter: 600), Self.json(503, retryAfter: 15)])
        // The first 503 asks for 600 s: not slept, not a fallback, "try again in a moment".
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(exchangeRequests.count, 1)
        XCTAssertTrue(sleeps.values.isEmpty)
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(endpoint().url)), 600, accuracy: 0.001)

        // A poll before the deadline: no ID token, no request.
        clock.set(599)
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(exchangeRequests.count, 1)
        do { let observed = await tokens.issued; XCTAssertEqual(observed, 1) }

        // Once due, the count goes on: three more 503s make the fourth consecutive one, which falls back.
        clock.set(600)
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .success(.unavailable)) }
        XCTAssertEqual(exchangeRequests.count, 4)
        XCTAssertEqual(sleeps.seconds, [30, 60])
        XCTAssertNil(try deadlines.notBefore(endpoint().url))
        XCTAssertEqual(Set(exchangeRequests.compactMap { $0.value(forHTTPHeaderField: "Authorization") }).count, 4)
    }

    func testARateLimitDeadlineIsKeptAcrossPollsAndResumesWithAFreshIDToken() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines(), sleeps = SleepLog()
        let tokens = FakeIDTokens()
        ExchangeFixture.install([Self.json(429, retryAfter: 600), Self.json(200, Self.sessionJSON)])
        do { let observed = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(exchangeRequests.count, 1)
        // A poll, then Try again, before the deadline: nothing is sent and no ID token is asked for.
        for at in [10.0, 599.9] {
            clock.set(at)
            do { let observed = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
                 XCTAssertEqual(observed, .failure(.rateLimited)) }
        }
        XCTAssertEqual(exchangeRequests.count, 1)
        do { let observed = await tokens.issued; XCTAssertEqual(observed, 1) }
        // At the deadline: a fresh ID token, and the session.
        clock.set(600)
        guard case .success(.session) = await run(try exchanger(tokens, sleeps: sleeps, clock: clock, deadlines: deadlines))
        else { return XCTFail() }
        XCTAssertEqual(exchangeRequests.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer idt-1", "Bearer idt-2"])
        XCTAssertTrue(sleeps.values.isEmpty)
        XCTAssertNil(try deadlines.notBefore(endpoint().url))
    }

    func testSpentRateLimitRetriesKeepTheirDeadline() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines()
        ExchangeFixture.install([Self.json(429, retryAfter: 12)])
        do { let observed = await run(try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(exchangeRequests.count, 4)
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(endpoint().url)), 48, accuracy: 0.001)
    }

    func testAnAttemptWakingFromItsBackOffHonoursTheDeadlineAnotherAttemptKept() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines(), released = DispatchSemaphore(value: 0)
        let advertised = try endpoint()
        // B asks first; its answer, `429 Retry-After: 600`, arrives only once A sleeps after its own `503`.
        ExchangeFixture.install([.gated(released, Self.json(429, retryAfter: 600)), Self.json(503, retryAfter: 15),
                                 Self.json(200, Self.sessionJSON)])
        guard let b = try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines) else { return XCTFail() }
        let request = Self.request
        let bTask = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
            do throws(MatrixClientFailure) { return .success(try await b(request)) } catch { return .failure(error) }
        }
        try await until { ExchangeFixture.requests.count == 1 }
        let aTokens = FakeIDTokens()
        let a = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
            sleep: { duration in
                released.signal()
                _ = await bTask.value
                clock.advance(duration)
            }, unit: { 0 }, now: { clock.now }, deadlines: deadlines)
            .makeExchanger(lookup: { _ in .advertised(advertised) }, installationId: { Self.installationId },
                           idTokens: aTokens, fence: SessionFence(), loopback: .refuse, protocolClass: ExchangeFixture.self)
        do { let observed = await run(a); XCTAssertEqual(observed, .failure(.rateLimited)) }
        do { let observed = await bTask.value; XCTAssertEqual(observed, .failure(.rateLimited)) }
        // A woke at 15 s into B's 600 s deadline: no early POST, no second ID token.
        XCTAssertEqual(exchangeRequests.count, 2)
        do { let observed = await aTokens.issued; XCTAssertEqual(observed, 1) }
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), 600, accuracy: 0.001)
    }

    func testTwoLongWaitsInFlightNeverShortenTheKeptDeadline() async throws {
        for longer in [900, 600] {
            let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines()
            let first = DispatchSemaphore(value: 0), second = DispatchSemaphore(value: 0)
            let advertised = try endpoint()
            // Both POSTs are in flight before either answer arrives; the longer wait comes back first.
            ExchangeFixture.install([.gated(first, Self.json(429, retryAfter: longer)),
                                     .gated(second, Self.json(429, retryAfter: 400)), Self.json(200, Self.sessionJSON)])
            guard let a = try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines),
                  let b = try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines) else { return XCTFail() }
            let request = Self.request
            let aTask = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
                do throws(MatrixClientFailure) { return .success(try await a(request)) } catch { return .failure(error) }
            }
            try await until { ExchangeFixture.requests.count == 1 }
            let bTask = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
                do throws(MatrixClientFailure) { return .success(try await b(request)) } catch { return .failure(error) }
            }
            try await until { ExchangeFixture.requests.count == 2 }
            first.signal()
            do { let observed = await aTask.value; XCTAssertEqual(observed, .failure(.rateLimited)) }
            second.signal()
            do { let observed = await bTask.value; XCTAssertEqual(observed, .failure(.rateLimited)) }
            XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), Double(longer), accuracy: 0.001)

            // A third caller at 400 s is still held: nothing sent.
            clock.set(400)
            do { let observed = await run(try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines))
                 XCTAssertEqual(observed, .failure(.rateLimited)) }
            XCTAssertEqual(exchangeRequests.count, 2)
            // Once the longer deadline is reached it goes on.
            clock.set(Double(longer))
            guard case .success(.session) = await run(try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines))
            else { return XCTFail() }
            XCTAssertEqual(exchangeRequests.count, 3)
        }
    }

    func testADeadlineKeptDuringTheIDTokenRefreshStopsTheSubmission() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines(), held = HeldIDTokens()
        let advertised = try endpoint()
        // Only B's POST is answered (`429 Retry-After: 600`); an early POST from A would get `404`.
        ExchangeFixture.install([Self.json(429, retryAfter: 600), Self.json(404)])
        guard let a = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
            sleep: { clock.advance($0) }, unit: { 0 }, now: { clock.now }, deadlines: deadlines)
            .makeExchanger(lookup: { _ in .advertised(advertised) }, installationId: { Self.installationId },
                           idTokens: held, fence: SessionFence(), loopback: .refuse, protocolClass: ExchangeFixture.self)
        else { return XCTFail() }
        let request = Self.request
        // A passes admission, then waits for its forced ID-token refresh.
        let aTask = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
            do throws(MatrixClientFailure) { return .success(try await a(request)) } catch { return .failure(error) }
        }
        try await until { held.entered }
        // Meanwhile B submits and the endpoint asks for 600 s.
        do { let observed = await run(try exchanger(FakeIDTokens(), clock: clock, deadlines: deadlines))
             XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), 600, accuracy: 0.001)
        XCTAssertEqual(exchangeRequests.count, 1)
        // A's refresh completes at clock time zero: it sends nothing and is rate limited, never unavailable.
        held.release()
        do { let observed = await aTask.value; XCTAssertEqual(observed, .failure(.rateLimited)) }
        XCTAssertEqual(exchangeRequests.count, 1)
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), 600, accuracy: 0.001)
    }

    func testAnInterruptedShortWaitKeepsItsDeadlineForTheNextAttempt() async throws {
        let clock = TestClock(), deadlines = MatrixSessionExchangeDeadlines(), tokens = FakeIDTokens()
        let advertised = try endpoint()
        ExchangeFixture.install([Self.json(429, retryAfter: 30), Self.json(200, Self.sessionJSON)])
        guard let first = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
            sleep: { _ in try await Task.sleep(for: .seconds(60)) }, unit: { 0 }, now: { clock.now }, deadlines: deadlines)
            .makeExchanger(lookup: { _ in .advertised(advertised) }, installationId: { Self.installationId },
                           idTokens: tokens, fence: SessionFence(), loopback: .refuse, protocolClass: ExchangeFixture.self)
        else { return XCTFail() }
        let request = Self.request
        let task = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
            do throws(MatrixClientFailure) { return .success(try await first(request)) } catch { return .failure(error) }
        }
        // The deadline is kept before the 30 s sleep starts.
        try await until { deadlines.notBefore(advertised.url) != nil }
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), 30, accuracy: 0.001)
        // The member closes the channel mid-wait.
        task.cancel()
        do { let observed = await task.value; XCTAssertEqual(observed, .failure(.transport(.other))) }
        XCTAssertEqual(try XCTUnwrap(deadlines.notBefore(advertised.url)), 30, accuracy: 0.001)

        // Reopened at once, then just before the deadline: nothing sent, no ID token asked for.
        for at in [0.0, 29.9] {
            clock.set(at)
            do { let observed = await run(try exchanger(tokens, clock: clock, deadlines: deadlines))
                 XCTAssertEqual(observed, .failure(.rateLimited)) }
        }
        XCTAssertEqual(exchangeRequests.count, 1)
        do { let observed = await tokens.issued; XCTAssertEqual(observed, 1) }
        // Once due: a fresh ID token and the session.
        clock.set(30)
        guard case .success(.session) = await run(try exchanger(tokens, clock: clock, deadlines: deadlines)) else {
            return XCTFail()
        }
        XCTAssertEqual(exchangeRequests.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer idt-1", "Bearer idt-2"])
    }

    private func until(_ condition: () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(5)
        while !condition() {
            guard Date() < deadline else { XCTFail("timed out"); throw CancellationError() }
            try await Task.sleep(nanoseconds: 5_000_000)
        }
    }

    func testOnlyConsecutiveServerErrorsCountTowardTheFallback() async throws {
        let sleeps = SleepLog()
        ExchangeFixture.install([Self.json(503), Self.json(503), Self.json(429, retryAfter: 5), Self.json(503), Self.json(503),
                                 Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(FakeIDTokens(), sleeps: sleeps)) else {
            return XCTFail("503 → 503 → 429 → 503 → 503 is two consecutive server errors, not four")
        }
        XCTAssertEqual(exchangeRequests.count, 6)
        XCTAssertEqual(sleeps.seconds, [15, 30, 5, 15, 30])

        // A transport failure interrupts the run: the next `503` is the first of a new run, not the fourth.
        let mixed = SleepLog()
        ExchangeFixture.install([Self.json(503), Self.json(503), Self.json(503), .failure(.networkConnectionLost),
                                 Self.json(503), Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(FakeIDTokens(), sleeps: mixed)) else {
            return XCTFail("503 → 503 → 503 → lost connection → 503 starts the count again: no fallback")
        }
        XCTAssertEqual(exchangeRequests.count, 6)
        XCTAssertEqual(mixed.seconds, [15, 30, 60, 15, 15], "the 503 after the interruption waits as a first retry")
        // Four consecutive ones still fall back.
        ExchangeFixture.install([.failure(.networkConnectionLost), Self.json(503), Self.json(503), Self.json(503),
                                 Self.json(503)])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .success(.unavailable)) }
        XCTAssertEqual(exchangeRequests.count, 5)
    }

    func testOnlyAConsecutiveSecondConflictFallsBack() async throws {
        // 409 → 429 → 409: the `429` ends the run, so the second `409` is retried as a first one.
        let sleeps = SleepLog()
        ExchangeFixture.install([Self.json(409), Self.json(429, retryAfter: 5), Self.json(409),
                                 Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(FakeIDTokens(), sleeps: sleeps)) else {
            return XCTFail("409 → 429 → 409 is not two consecutive conflicts")
        }
        XCTAssertEqual(exchangeRequests.count, 4)
        XCTAssertEqual(sleeps.seconds, [30, 5, 30])
        // 409 → lost connection → 409: the interruption ends the run too.
        ExchangeFixture.install([Self.json(409), .failure(.networkConnectionLost), Self.json(409),
                                 Self.json(200, Self.sessionJSON)])
        guard case .success(.session) = await run(try exchanger(FakeIDTokens())) else {
            return XCTFail("409 → lost connection → 409 is not two consecutive conflicts")
        }
        // 409 → 409 falls back.
        ExchangeFixture.install([Self.json(409), Self.json(409), Self.json(200, Self.sessionJSON)])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .success(.unavailable)) }
        XCTAssertEqual(exchangeRequests.count, 2)
    }

    func testAStorageFailureReadingTheInstallationIdIsTheServiceNotTheIdentity() async throws {
        struct KeychainLocked: Error {}
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: true,
                                                 sleep: { _ in }, unit: { 0 })
        let advertised = try MatrixSessionExchangeLookupBox(.advertised(endpoint()))
        for (thrown, expected) in [(KeychainLocked() as any Error, MatrixClientFailure.serviceUnavailable),
                                   (MatrixClientFailure.identityUnavailable, .identityUnavailable),
                                   (MatrixClientFailure.signedOut, .signedOut)] {
            let exchanger = wiring.makeExchanger(lookup: { _ in advertised.value }, installationId: { throw thrown },
                                                 idTokens: FakeIDTokens(), fence: SessionFence(), loopback: .refuse,
                                                 protocolClass: ExchangeFixture.self)
            do { let observed = await run(exchanger); XCTAssertEqual(observed, .failure(expected)) }
        }
        XCTAssertTrue(exchangeRequests.isEmpty, "nothing sent")
    }

    func testTheStatusDecidesBeforeAnOversizedBody() async throws {
        let big = Data(repeating: 0x61, count: 70_000)
        for (status, expected) in [(403, MatrixClientFailure.accessEnded), (429, .rateLimited)] {
            // Declared: Content-Length over 64 KiB.
            var headers = ["Content-Type": "application/problem+json", "Content-Length": "100000"]
            if status == 429 { headers["Retry-After"] = "1" }
            ExchangeFixture.install([.body(status: status, headers: headers, body: Data("{}".utf8))])
            do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(expected), "\(status) declared") }
            // Streamed: no length, more than 64 KiB in pieces.
            headers.removeValue(forKey: "Content-Length")
            ExchangeFixture.install([.chunks(status: status, headers: headers, chunks: [big.prefix(40_000), big.suffix(30_000)])])
            do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(expected), "\(status) streamed") }
        }
        // A 200 that is too large is outside the contract: a protocol violation, never the fallback.
        ExchangeFixture.install([.chunks(status: 200, headers: ["Content-Type": "application/json"], chunks: [big])])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(.protocolViolation)) }
        // Declared over the limit too.
        ExchangeFixture.install([.body(status: 200, headers: ["Content-Type": "application/json", "Content-Length": "100000"],
                                       body: Data("{}".utf8))])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(.protocolViolation)) }
    }

    func testASessionIssuedAsTheAttemptIsAbandonedIsLoggedOut() async throws {
        let fence = SessionFence()
        // The member closes the channel after the 200's headers arrived, before its body completes.
        ExchangeFixture.install([.split(status: 200, headers: ["Content-Type": "application/json"],
                                        body: Data(Self.sessionJSON.utf8), between: { fence.invalidate() }),
                                 Self.json(200)])
        do { let observed = await run(try exchanger(FakeIDTokens(), fence: fence)); XCTAssertEqual(observed, .failure(.signedOut)) }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        XCTAssertEqual(ExchangeFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_1")


        // The awaiting task is cancelled in the same window: the same cleanup.
        let box = TaskBox(), gate = TaskGate()
        ExchangeFixture.install([.split(status: 200, headers: ["Content-Type": "application/json"],
                                        body: Data(Self.sessionJSON.utf8), between: { box.cancel() }),
                                 Self.json(200)])
        guard let exchanger = try exchanger(FakeIDTokens()) else { return XCTFail() }
        let request = Self.request
        let task = Task { () -> Result<MatrixExchangeResult, MatrixClientFailure> in
            await gate.wait()
            do throws(MatrixClientFailure) { return .success(try await exchanger(request)) } catch { return .failure(error) }
        }
        box.set(task)
        await gate.open()
        do { let observed = await task.value; XCTAssertEqual(observed, .failure(.signedOut)) }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        XCTAssertEqual(ExchangeFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_1")
    }

    func testASessionIssuedAsTheAttemptIsAbandonedIsDroppedWithoutALogoutWhenASiblingOwnsItsDevice() async throws {
        let fence = SessionFence(), devices = DeviceLog()
        ExchangeFixture.install([.split(status: 200, headers: ["Content-Type": "application/json"],
                                        body: Data(Self.sessionJSON.utf8), between: { fence.invalidate() }),
                                 Self.json(200)])
        guard let exchanger = try exchanger(FakeIDTokens(), fence: fence) else { return XCTFail() }
        // A sibling's recovery of this same device committed: the logout would end the sibling's device.
        let request = MatrixExchangeRequest(reason: .noSession, serverName: Self.server, expectedUserId: Self.userId,
                                            shouldLogoutCancelled: { devices.record($0 ?? ""); _ = $1; return false })
        do { _ = try await exchanger(request); XCTFail("an abandoned attempt never returns a session") } catch {
            XCTAssertEqual(error, .signedOut)
        }
        XCTAssertEqual(devices.values, ["KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"])
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session"], "no /logout")
    }

    func testAThreeHundredFourOhThreeWhoseHeadersArrivedWinsOverAnAbandonDuringTheDisposition() async throws {
        let fence = SessionFence(), released = DispatchSemaphore(value: 0)
        // The real load never answers by itself: the test delivers the headers to the delegate.
        ExchangeFixture.install([.gated(released, Self.json(500))])
        let transport = ExchangeHTTPTransport(protocolClass: ExchangeFixture.self, fence: fence)
        let url = try XCTUnwrap(URL(string: Self.url))
        let task = Task { await transport.post(url, bearer: "idt-1", body: Data("{}".utf8)) }
        for _ in 0..<500 where ExchangeFixture.requests.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(ExchangeFixture.requests.count, 1)
        let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: 403, httpVersion: "HTTP/1.1",
                                                     headerFields: ["Content-Type": "application/problem+json"]))
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let dataTask = session.dataTask(with: url)
        // The channel closes while the disposition is handed back, before the answer is delivered.
        transport.urlSession(session, dataTask: dataTask, didReceive: response) { _ in fence.invalidate() }
        let answer = await task.value
        released.signal()
        XCTAssertEqual(answer, .response(status: 403, retryAfter: nil, body: Data()))
    }

    func testASiblingsForbiddenDuringTheBackOffStopsTheRetryBeforeAnyIDTokenOrPost() async throws {
        let ended = EndedFlag(), tokens = FakeIDTokens()
        // The sibling records its `403` while this attempt sleeps out the `503`.
        let sleeps = SleepLog(onSleep: { ended.set() })
        ExchangeFixture.install([Self.json(503, retryAfter: 15), Self.json(200, Self.sessionJSON)])
        guard let exchanger = try exchanger(tokens, sleeps: sleeps) else { return XCTFail() }
        let request = MatrixExchangeRequest(reason: .noSession, serverName: Self.server, expectedUserId: Self.userId,
                                            beforeSubmit: { () throws(MatrixClientFailure) in
            if ended.isSet { throw .accessEnded }
        })
        do { _ = try await exchanger(request); XCTFail("the attempt ends") } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(sleeps.values.count, 1)
        XCTAssertEqual(exchangeRequests.count, 1, "no POST after the back-off")
        let issued = await tokens.issued
        XCTAssertEqual(issued, 1, "no ID token after the back-off")

        // Heard while the ID token is refreshed: nothing is posted with it.
        let late = EndedFlag()
        ExchangeFixture.install([Self.json(200, Self.sessionJSON)])
        let advertised = try endpoint()
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                                                 sleep: { _ in }, unit: { 0 }, now: { 0 })
        guard let second = wiring.makeExchanger(lookup: { _ in .advertised(advertised) },
            installationId: { Self.installationId }, idTokens: EndingIDTokens(late), fence: SessionFence(),
            loopback: .refuse, protocolClass: ExchangeFixture.self) else { return XCTFail() }
        let gated = MatrixExchangeRequest(reason: .noSession, serverName: Self.server, expectedUserId: Self.userId,
                                          beforeSubmit: { () throws(MatrixClientFailure) in
            if late.isSet { throw .accessEnded }
        })
        do { _ = try await second(gated); XCTFail("the attempt ends") } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(exchangeRequests.count, 0)
    }

    func testCoreWithdrawingTheEndpointDuringRetryAfterStopsBeforeTheNextIDToken() async throws {
        let endpoint = try endpoint()
        let withdrawn = EndedFlag(), sleeps = SleepLog(), tokens = FakeIDTokens()
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
            sleep: { duration in sleeps.record(duration); withdrawn.set() })
        guard let exchange = wiring.makeExchanger(
            lookup: { _ in withdrawn.isSet ? .notAdvertised : .advertised(endpoint) },
            installationId: { Self.installationId }, idTokens: tokens, fence: SessionFence(),
            loopback: .refuse, protocolClass: ExchangeFixture.self) else { return XCTFail("exchange is enabled") }
        ExchangeFixture.install([Self.json(429, retryAfter: 1), Self.json(200, Self.sessionJSON)])

        let result = await run(exchange)
        let issued = await tokens.issued
        XCTAssertEqual(result, .failure(.serviceUnavailable))
        XCTAssertEqual(sleeps.values, [.seconds(1)])
        XCTAssertEqual(issued, 1)
        XCTAssertEqual(exchangeRequests.map { $0.url }, [endpoint.url])
    }

    func testRateLimitBeforeWithdrawalLeavesOnlyAnEarlierUncertainAdmission() async throws {
        let endpoint = try endpoint()
        let binding = try SessionVaultBinding(issuer: "https://auth.kodera.test/realms/atelier",
            account: VaultAccount(serverName: Self.server, userId: Self.userId),
            organisationId: "00000000-0000-4000-8000-000000000001", deviceId: "fixture-device")
        for earlierUncertainSend in [false, true] {
            let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: InMemoryTokenStore())
            let item = InMemoryTokenStore(), itemKey = InMemoryTokenStore()
            let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                item: { $0.hasPrefix("key-") ? itemKey : item }, wipeItems: {}, retirement: journal)
            let installation = try vault.open(binding).installationId
            let withdrawn = EndedFlag(), clock = TestClock(), tokens = FakeIDTokens()
            let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                sleep: { duration in
                    clock.advance(duration)
                    if duration == .seconds(1) { withdrawn.set() }
                }, unit: { 0 }, now: { clock.now })
            guard let exchange = wiring.makeExchanger(
                lookup: { _ in withdrawn.isSet ? .notAdvertised : .advertised(endpoint) },
                installationId: { installation }, idTokens: tokens, fence: SessionFence(),
                loopback: .refuse, protocolClass: ExchangeFixture.self, vault: vault, binding: { binding })
            else { return XCTFail("exchange is enabled") }
            let earlierAnswers = earlierUncertainSend ? [Self.json(503)] : []
            ExchangeFixture.install(earlierAnswers + [Self.json(429, retryAfter: 1)])

            let result = await run(exchange)
            let issued = await tokens.issued
            XCTAssertEqual(result, .failure(.serviceUnavailable))
            XCTAssertEqual(issued, earlierAnswers.count + 1)
            XCTAssertEqual(exchangeRequests.count, issued)
            XCTAssertEqual(try journal.read().admissions.count, earlierAnswers.count)
            try vault.retireSessions(issuer: binding.issuer) {}
            let intents = try vault.pendingSignOuts()
            XCTAssertEqual(intents.count, earlierAnswers.count)
            XCTAssertTrue(intents.allSatisfy { $0.accessToken == nil })

            let otherUser = "@72faf4cf-a41a-4040-97f4-20ff36845144:\(Self.server)"
            let other = try SessionVaultBinding(issuer: binding.issuer,
                account: VaultAccount(serverName: Self.server, userId: otherUser),
                organisationId: binding.organisationId, deviceId: binding.deviceId)
            guard let otherExchange = wiring.makeExchanger(lookup: { _ in .advertised(endpoint) },
                installationId: { try vault.open(other).installationId }, idTokens: tokens, fence: SessionFence(),
                loopback: .refuse, protocolClass: ExchangeFixture.self, vault: vault, binding: { other })
            else { return XCTFail("exchange is enabled") }
            ExchangeFixture.install([Self.json(404)])
            let otherRequest = MatrixExchangeRequest(reason: .noSession, serverName: Self.server, expectedUserId: otherUser)
            do {
                let result = try await otherExchange(otherRequest)
                XCTAssertFalse(earlierUncertainSend, "an uncertain admission must still block exchange")
                XCTAssertEqual(result, .unavailable)
            } catch {
                XCTAssertTrue(earlierUncertainSend, "a first 429 must leave another member free to exchange")
                XCTAssertEqual(error, .serviceUnavailable)
            }
            XCTAssertEqual(exchangeRequests.count, earlierUncertainSend ? 0 : 1)
        }
    }

    func testFirstGoneAndUnprocessableAnswersLeaveNoAdmissionToRetire() async throws {
        let endpoint = try endpoint()
        let binding = try SessionVaultBinding(issuer: "https://auth.kodera.test/realms/atelier",
            account: VaultAccount(serverName: Self.server, userId: Self.userId),
            organisationId: "00000000-0000-4000-8000-000000000001", deviceId: "fixture-device")
        for status in [410, 422] {
            let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: InMemoryTokenStore())
            let item = InMemoryTokenStore(), itemKey = InMemoryTokenStore()
            let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                item: { $0.hasPrefix("key-") ? itemKey : item }, wipeItems: {}, retirement: journal)
            let installation = try vault.open(binding).installationId
            let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false)
            guard let exchange = wiring.makeExchanger(lookup: { _ in .advertised(endpoint) },
                installationId: { installation }, idTokens: FakeIDTokens(), fence: SessionFence(),
                loopback: .refuse, protocolClass: ExchangeFixture.self, vault: vault, binding: { binding })
            else { return XCTFail("exchange is enabled") }
            ExchangeFixture.install([Self.json(status)])

            let checks = OrderLog()
            let request = MatrixExchangeRequest(reason: .noSession, serverName: Self.server, expectedUserId: Self.userId,
                beforeSubmit: { checks.append("check") })
            do { _ = try await exchange(request); XCTFail("HTTP \(status) must be refused") }
            catch { XCTAssertEqual(error, .protocolViolation, "HTTP \(status)") }
            XCTAssertEqual(checks.entries.count, 2, "one check before the ID token and one before submission")
            XCTAssertEqual(exchangeRequests.count, 1, "HTTP \(status)")
            XCTAssertTrue(try journal.read().admissions.isEmpty, "HTTP \(status)")
            try vault.retireSessions(issuer: binding.issuer) {}
            XCTAssertTrue(try vault.pendingSignOuts().isEmpty, "HTTP \(status)")
        }
    }

    func testA403ThatCompletedBeforeTheFenceClosedIsStillAccessEnded() async throws {
        guard #available(macOS 15.0, iOS 18.0, *) else { throw XCTSkip("task executors need macOS 15") }
        let fence = SessionFence()
        let executor = FenceClosingExecutor()
        // The `403` arrives whole; the channel closes on the very step that resumes the exchange with it.
        ExchangeFixture.install([.prefaced({ executor.arm(fence) }, Self.json(403))])
        guard let exchanger = try exchanger(FakeIDTokens(), fence: fence) else { return XCTFail() }
        let request = Self.request
        let observed: Result<MatrixExchangeResult, MatrixClientFailure> = await withTaskExecutorPreference(executor) {
            do throws(MatrixClientFailure) { return .success(try await exchanger(request)) } catch { return .failure(error) }
        }
        XCTAssertTrue(fence.isInvalidated)
        XCTAssertEqual(executor.closings, 1)
        XCTAssertEqual(observed, .failure(.accessEnded), "the homeserver's answer, not a sign-out")
        XCTAssertEqual(exchangeRequests.count, 1)
    }

    func testAccessEndedRemovesOnlyThatHomeserversSessionAndKeepsTheRealmGrant() throws {
        let issuer = "https://auth.kodera.test/realms/atelier"
        func binding(_ server: String) throws -> SessionVaultBinding {
            try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: server, userId: "@\(Self.subject):\(server)"),
                                    organisationId: "00000000-0000-4000-8000-000000000001", deviceId: "fixture-device")
        }
        let atelier = try binding("atelier.kodera.test"), annexe = try binding("annexe.kodera.test")
        let grants = InMemoryTokenStore()
        try grants.save(Data("realm-grant".utf8))
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        for scope in [atelier, annexe] {
            let record = try PersistedMatrixSession(homeserverOrigin: "https://" + scope.account.serverName,
                serverName: scope.account.serverName, userId: scope.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
                accessToken: "mat_" + scope.account.serverName, refreshToken: "mar_1").encodeVaultData()
            XCTAssertTrue(try vault.sealIfActive(record, binding: scope) { true })
        }
        let id = try vault.open(atelier).installationId
        XCTAssertFalse(try vault.removeSession(atelier) { false })
        XCTAssertNotNil(try vault.open(atelier).session)
        // A removal that goes stale while it reads the entry (asked again right before the write) removes nothing.
        var asked = 0
        XCTAssertFalse(try vault.removeSession(atelier) { asked += 1; return asked == 1 })
        XCTAssertEqual(asked, 2)
        XCTAssertNotNil(try vault.open(atelier).session)
        XCTAssertTrue(try vault.removeSession(atelier) { true })
        XCTAssertNil(try vault.open(atelier).session)
        XCTAssertFalse(try vault.removeSession(atelier) { true })
        XCTAssertEqual(try vault.open(annexe).session?.accessToken, "mat_annexe.kodera.test")
        XCTAssertEqual(try vault.open(annexe).installationId, id)
        XCTAssertEqual(try grants.load(), Data("realm-grant".utf8))
    }

    func testAWholeAccountRemovalTakesTheAccountsRowWhicheverOrganisationStoredItAndNothingElse() throws {
        let issuer = "https://auth.kodera.test/realms/atelier"
        func binding(_ server: String, organisation: String) throws -> SessionVaultBinding {
            try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: server, userId: "@\(Self.subject):\(server)"),
                                    organisationId: organisation, deviceId: "fixture-device")
        }
        let stored = try binding("atelier.kodera.test", organisation: "00000000-0000-4000-8000-000000000001")
        let annexe = try binding("annexe.kodera.test", organisation: "00000000-0000-4000-8000-000000000001")
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        for scope in [stored, annexe] {
            let record = try PersistedMatrixSession(homeserverOrigin: "https://" + scope.account.serverName,
                serverName: scope.account.serverName, userId: scope.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
                accessToken: "mat_" + scope.account.serverName, refreshToken: "mar_1").encodeVaultData()
            XCTAssertTrue(try vault.sealIfActive(record, binding: scope) { true })
        }
        // Asked as `removeSession` asks: on entry, and again right before the write.
        var asked = 0
        XCTAssertFalse(try vault.removeAccountSession(issuer: issuer, account: stored.account) { asked += 1; return asked == 1 })
        XCTAssertEqual(asked, 2)
        XCTAssertNotNil(try vault.open(stored).session)
        // Another organisation's transport retries the account's removal: the row goes all the same.
        XCTAssertTrue(try vault.removeAccountSession(issuer: issuer, account: stored.account) { true })
        let other = try binding("atelier.kodera.test", organisation: "00000000-0000-4000-8000-000000000002")
        XCTAssertNil(try vault.open(other).session)
        XCTAssertNil(try vault.open(stored).session)
        XCTAssertFalse(try vault.removeAccountSession(issuer: issuer, account: stored.account) { true })
        XCTAssertEqual(try vault.open(annexe).session?.accessToken, "mat_annexe.kodera.test", "another homeserver stays")
    }

    func testABodyOutsideTheContractIsLoggedOutAndIsAProtocolViolationNotTheFallback() async throws {
        ExchangeFixture.install([Self.json(200, #"{"user_id":"x","access_token":"mat_bad"}"#), Self.json(200)])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(.protocolViolation)) }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        XCTAssertEqual(ExchangeFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_bad")
    }

    func testASessionForAnotherMemberIsLoggedOutAndRefused() async throws {
        let foreign = Self.sessionJSON.replacingOccurrences(of: Self.subject, with: "00000000-0000-4000-8000-0000000000ff")
        ExchangeFixture.install([Self.json(200, foreign), Self.json(200)])
        do { let observed = await run(try exchanger(FakeIDTokens())); XCTAssertEqual(observed, .failure(.forbidden)) }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        // A lookup for another homeserver than the one requested is not offered.
        let other = MatrixExchangeRequest(reason: .noSession, serverName: "annexe.kodera.test",
                                          expectedUserId: "@\(Self.subject):annexe.kodera.test")
        ExchangeFixture.install([Self.json(200, Self.sessionJSON)])
        guard let otherExchanger = try exchanger(FakeIDTokens()) else { return XCTFail() }
        let observed = try await otherExchanger(other)
        XCTAssertEqual(observed, .notOffered)
        XCTAssertTrue(ExchangeFixture.requests.isEmpty)
    }

    func testAnEndedSessionStopsTheBackOff() async throws {
        let fence = SessionFence()
        let sleeps = SleepLog(onSleep: { fence.invalidate() })
        ExchangeFixture.install([Self.json(503)])
        do { let observed = await run(try exchanger(FakeIDTokens(), sleeps: sleeps, fence: fence)); XCTAssertEqual(observed, .failure(.signedOut)) }
        XCTAssertEqual(ExchangeFixture.requests.count, 1)
    }

    func testNoFreshIDTokenSendsNothing() async throws {
        for failure in [AccessTokenFailure.unavailable, .signedOut, .signedOutNotWiped] {
            let tokens = FakeIDTokens(failure: failure)
            let expected: MatrixClientFailure = failure == .unavailable ? .identityUnavailable
                : failure == .signedOut ? .signedOut : .signedOutNotWiped
            do { let observed = await run(try exchanger(tokens)); XCTAssertEqual(observed, .failure(expected)) }
        }
        XCTAssertTrue(ExchangeFixture.requests.isEmpty)
    }

    // MARK: The ID token

    func testEachExchangeIDTokenComesFromItsOwnForcedRefreshAndIsTakenOnce() async throws {
        let backend = IDTokenBackend()
        let configuration = try SignInConfiguration(clientID: "kodera-ios", admittedIssuerOrigins: ["https://auth.kodera.test"],
                                                    loopback: .refuse)
        let service = KoderaSignInService(configuration: configuration, store: InMemoryTokenStore(), backend: backend)
        _ = try await service.signIn(issuer: "https://auth.kodera.test/realms/atelier")
        let first = try await service.exchangeIDToken()
        let second = try await service.exchangeIDToken()
        XCTAssertEqual(first, "id-1")
        XCTAssertEqual(second, "id-2")
        do { let observed = await backend.forced; XCTAssertEqual(observed, [true, true]) }
        await backend.withholdIDToken()
        do { _ = try await service.exchangeIDToken(); XCTFail() } catch { XCTAssertEqual(error, .unavailable) }
    }
}

// MARK: Fakes

private actor FakeIDTokens: ExchangeIDTokenSource, AccessTokenProvider {
    private(set) var issued = 0
    private(set) var localEnds = 0
    private(set) var signOuts = 0
    private let failure: AccessTokenFailure?
    init(failure: AccessTokenFailure? = nil) { self.failure = failure }
    func exchangeIDToken() async throws(AccessTokenFailure) -> String {
        if let failure { throw failure }
        issued += 1
        return "idt-\(issued)"
    }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken { AccessToken(value: "at", session: 1) }
    func signOut() async throws(SessionNotWiped) { signOuts += 1 }
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) { localEnds += 1 }
}

private final class DeviceLog: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [String] = []
    func record(_ deviceId: String) { lock.withLock { recorded.append(deviceId) } }
    var values: [String] { lock.withLock { recorded } }
}

private final class EndedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    func set() { lock.withLock { value = true } }
    var isSet: Bool { lock.withLock { value } }
}

/// An ID-token source during whose refresh a sibling records the account's `403`.
private struct EndingIDTokens: ExchangeIDTokenSource {
    let ended: EndedFlag
    init(_ ended: EndedFlag) { self.ended = ended }
    func exchangeIDToken() async throws(AccessTokenFailure) -> String {
        ended.set()
        return "idt-ending"
    }
}

/// An ID-token source whose refresh waits until the test releases it.
private final class HeldIDTokens: ExchangeIDTokenSource, @unchecked Sendable {
    private let lock = NSLock()
    private var isEntered = false
    private let gate = TaskGate()
    var entered: Bool { lock.withLock { isEntered } }
    func release() { Task { await gate.open() } }
    func exchangeIDToken() async throws(AccessTokenFailure) -> String {
        lock.withLock { isEntered = true }
        await gate.wait()
        return "idt-held"
    }
}

private final class SleepLog: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [Duration] = []
    private let onSleep: (@Sendable () -> Void)?
    init(onSleep: (@Sendable () -> Void)? = nil) { self.onSleep = onSleep }
    func record(_ duration: Duration) {
        lock.withLock { recorded.append(duration) }
        onSleep?()
    }
    var values: [Duration] { lock.withLock { recorded } }
    var seconds: [Double] {
        values.map { Double($0.components.seconds) + Double($0.components.attoseconds) / 1e18 }
    }
}

private actor IDTokenBackend: AuthorizationBackend {
    private(set) var forced: [Bool] = []
    private var withhold = false
    func withholdIDToken() { withhold = true }
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        StoredGrant(issuer: issuer.issuer, archive: Data("g0".utf8), subject: "member")
    }
    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        forced.append(forceRefresh)
        let n = forced.count
        return FreshToken(accessToken: "at-\(n)", grant: StoredGrant(issuer: grant.issuer, archive: Data("g\(n)".utf8)),
                          idToken: withhold ? nil : "id-\(n)")
    }
    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}
}

/// The wiring's clock, in seconds; sleeps move it forward.
/// Runs every job on the global queue; once armed, the next job first closes the armed fence.
@available(macOS 15.0, iOS 18.0, *)
private final class FenceClosingExecutor: TaskExecutor, @unchecked Sendable {
    private let lock = NSLock()
    private var armed: SessionFence?
    private var closed = 0
    var closings: Int { lock.withLock { closed } }
    func arm(_ fence: SessionFence) { lock.withLock { armed = fence } }
    func enqueue(_ job: consuming ExecutorJob) {
        let unowned = UnownedJob(job)
        let fence: SessionFence? = lock.withLock {
            defer { armed = nil }
            if armed != nil { closed += 1 }
            return armed
        }
        DispatchQueue.global().async {
            fence?.invalidate()
            unowned.runSynchronously(on: self.asUnownedTaskExecutor())
        }
    }
}

private final class UncheckedLoad: @unchecked Sendable {
    let protocolLoad: URLProtocol
    init(_ load: URLProtocol) { protocolLoad = load }
}

private final class TaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: Task<Result<MatrixExchangeResult, MatrixClientFailure>, Never>?
    func set(_ value: Task<Result<MatrixExchangeResult, MatrixClientFailure>, Never>) { lock.withLock { task = value } }
    func cancel() { lock.withLock { task }?.cancel() }
}

private actor TaskGate {
    private var opened = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        if opened { return }
        await withCheckedContinuation { waiters.append($0) }
    }
    func open() {
        opened = true
        waiters.forEach { $0.resume() }
        waiters = []
    }
}

private final class TestClock: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Double = 0
    var now: Double { lock.withLock { value } }
    func set(_ seconds: Double) { lock.withLock { value = seconds } }
    func advance(_ duration: Duration) {
        let seconds = Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
        lock.withLock { value += seconds }
    }
}

/// Scripted answers for the exchange and logout requests, in order; the last one repeats.
final class ExchangeFixture: URLProtocol, @unchecked Sendable {
    enum Response: Sendable {
        case body(status: Int, headers: [String: String], body: Data)
        case redirect(status: Int, location: String)
        case failure(URLError.Code)
        /// The body in several pieces, with no declared length.
        case chunks(status: Int, headers: [String: String], chunks: [Data])
        /// Runs `between` after the headers and before the body, and `after` once the load finished.
        case split(status: Int, headers: [String: String], body: Data, between: @Sendable () -> Void,
                   after: @Sendable () -> Void = {})
        /// `response`, once `released` is signalled (at most 5 s later).
        indirect case gated(DispatchSemaphore, Response)
        /// Runs `first` as the request arrives, then answers `response`.
        indirect case prefaced(@Sendable () -> Void, Response)
    }
    private static let lock = NSLock()
    private nonisolated(unsafe) static var responses: [Response] = []
    private nonisolated(unsafe) static var seen: [URLRequest] = []

    static func install(_ sequence: [Response]) { lock.withLock { responses = sequence; seen = [] } }
    static var requests: [URLRequest] { lock.withLock { seen } }

    static func body(_ request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open(); defer { stream.close() }
        var out = Data(), buffer = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let n = stream.read(&buffer, maxLength: buffer.count)
            if n <= 0 { break }
            out.append(buffer, count: n)
        }
        return out
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let next: Response? = Self.lock.withLock {
            Self.seen.append(request)
            guard let first = Self.responses.first else { return nil }
            if Self.responses.count > 1 { Self.responses.removeFirst() }
            return first
        }
        guard let url = request.url, let next else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        deliver(next, url: url)
    }

    private func deliver(_ next: Response, url: URL) {
        switch next {
        case let .body(status, headers, body):
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                headerFields: headers)!, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: body)
            client?.urlProtocolDidFinishLoading(self)
        case let .redirect(status, location):
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                           headerFields: ["Location": location])!
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: URL(string: location)!), redirectResponse: response)
        case let .failure(code):
            client?.urlProtocol(self, didFailWithError: URLError(code))
        case let .chunks(status, headers, chunks):
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                headerFields: headers)!, cacheStoragePolicy: .notAllowed)
            for chunk in chunks { client?.urlProtocol(self, didLoad: chunk) }
            client?.urlProtocolDidFinishLoading(self)
        case let .split(status, headers, body, between, after):
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                headerFields: headers)!, cacheStoragePolicy: .notAllowed)
            // Once the session's delegate has the headers: the window between a `200`'s headers and its body.
            let load = UncheckedLoad(self)
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.2) {
                between()
                load.protocolLoad.client?.urlProtocol(load.protocolLoad, didLoad: body)
                load.protocolLoad.client?.urlProtocolDidFinishLoading(load.protocolLoad)
                after()
            }
        case let .gated(released, response):
            let load = UncheckedLoad(self)
            DispatchQueue.global().async {
                _ = released.wait(timeout: .now() + 5)
                (load.protocolLoad as? ExchangeFixture)?.deliver(response, url: url)
            }
        case let .prefaced(first, response):
            first()
            deliver(response, url: url)
        }
    }

    override func stopLoading() {}
}

// MARK: Two tapped recoveries racing on the vault lock

extension MatrixSessionExchangeTests {
    func testOfTwoTappedRecoveriesOnlyTheOneThatCommitsUnderTheVaultLockIsKept() async throws {
        let issuer = "https://auth.kodera.test/realms/atelier"
        let atelier = try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: Self.server, userId: Self.userId),
                                              organisationId: "00000000-0000-4000-8000-000000000001",
                                              deviceId: "fixture-device")
        let items = SealRaceItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe, willSeal: { items.sealStarted() })
        _ = try vault.open(atelier)
        let accounts = MatrixAccessEndedAccounts()
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: Self.server, userId: Self.userId)
        // The account ended; both transports are tapped at that same ended generation.
        accounts.record(key, removed: true)
        // The first seal to write holds its write until the second seal has started (and waits for the lock);
        // its transport then resumes only once that second seal returned.
        items.holdFirstWrite()
        let synced = #"{"next_batch":"s1","rooms":{"join":{}}}"#
        ExchangeFixture.install([Self.json(200, synced), Self.json(200, synced)])

        func racer(_ token: String) throws -> MatrixChannelConversationTransport {
            let client = MatrixRoomClient(
                coreRequester: try CoreRequester(coreApiOrigin: "https://api.kodera.test", loopback: .refuse,
                                                 tokens: FakeIDTokens()),
                loopback: .refuse, protocolClass: ExchangeFixture.self)
            let issued = try PersistedMatrixSession(homeserverOrigin: "https://\(Self.server)", serverName: Self.server,
                userId: Self.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ", accessToken: token, refreshToken: "mar_x")
            return MatrixChannelConversationTransport(
                roomClient: client, organisationId: atelier.organisationId, organisationSlug: "atelier",
                matrixDomain: "kodera.test", vaultDeviceId: "01935800-0000-7000-8000-000000000042",
                initialExpectedSubject: Self.subject,
                expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in Self.subject },
                ssoAuthorizer: { _ throws(MatrixClientFailure) -> MatrixSsoTokenGrant in throw .identityUnavailable },
                loadVault: { _, _ in nil },
                saveVault: { _, _, data, admissionHolds, onSaved throws(MatrixClientFailure) -> Bool in
                    let stored: Bool
                    do { stored = try vault.sealIfActive(data, binding: atelier, isActive: admissionHolds, onSaved: onSaved) }
                    catch { throw .protocolViolation }
                    // The writer's transport resumes only once the other seal returned: anything it records after
                    // the vault lock is released comes too late for that seal.
                    items.sealReturned()
                    if stored { items.waitForBothSeals() }
                    return stored
                },
                sessionExchanger: { _ throws(MatrixClientFailure) -> MatrixExchangeResult in .session(issued) },
                interactiveFallbackAvailable: false,
                forgetVault: { _, _ in accounts.endRecordingGeneration(key) { _ in false }.generation },
                admitAccount: { tapped in accounts.admission(key, memberTapped: tapped) { _ in true } },
                admissionCurrent: { accounts.isCurrent(key, $0) },
                onAccountRecovered: { accounts.recovered(key, admission: $0, deviceId: $1) },
                recoverySuperseded: { accounts.wasSupersededByRecovery(key, admission: $0, deviceId: $1, accessToken: $2) })
        }
        let first = try racer("mat_first"), second = try racer("mat_second")
        let roomId = "!room:\(Self.server)"
        func tappedSync(_ transport: MatrixChannelConversationTransport) -> Task<MatrixClientFailure?, Never> {
            Task {
                do throws(MatrixClientFailure) {
                    _ = try await transport.syncRoom(roomId: roomId, since: "s0", allowsSignInPrompt: true,
                                                     allowsInteractiveFallback: true)
                    return nil
                } catch { return error }
            }
        }
        let racing = [tappedSync(first), tappedSync(second)]
        var results: [MatrixClientFailure?] = []
        for task in racing { results.append(await task.value) }

        XCTAssertEqual(items.seals, 2, "both seals ran")
        XCTAssertEqual(results.filter { $0 == nil }.count, 1, "\(results)")
        XCTAssertEqual(results.filter { $0 == .accessEnded }.count, 1, "\(results)")
        let winner = results[0] == nil ? "mat_first" : "mat_second"
        let loser = winner == "mat_first" ? "mat_second" : "mat_first"
        XCTAssertEqual(items.writes, 1, "the loser wrote nothing")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, winner, "the winner's credentials stay")
        XCTAssertNil(accounts.state(key), "recovered once")
        // Both sessions live on the same device: a logout of the loser would end the winner's device too.
        let logouts = ExchangeFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
        XCTAssertEqual(logouts.count, 0, "\(loser) is dropped, never logged out")
        let syncs = ExchangeFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer \(winner)"])
    }

    func testWhatASealRecordsOnceWrittenIsInPlaceBeforeTheVaultLockIsReleased() throws {
        let binding = try SessionVaultBinding(issuer: "https://auth.kodera.test/realms/atelier",
            account: VaultAccount(serverName: Self.server, userId: Self.userId),
            organisationId: "00000000-0000-4000-8000-000000000001", deviceId: "fixture-device")
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let data = try PersistedMatrixSession(homeserverOrigin: "https://\(Self.server)", serverName: Self.server,
            userId: Self.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ", accessToken: "mat_1", refreshToken: nil)
            .encodeVaultData()
        let order = OrderLog()
        let opened = DispatchSemaphore(value: 0)
        XCTAssertTrue(try vault.sealIfActive(data, binding: binding, isActive: { true }, onSaved: {
            // Another caller asks for the lock while `onSaved` runs: it gets it only once the seal is done.
            Thread.detachNewThread {
                _ = try? vault.open(binding)
                order.append("open")
                opened.signal()
            }
            Thread.sleep(forTimeInterval: 0.1)
            order.append("onSaved")
        }))
        XCTAssertEqual(opened.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(order.entries, ["onSaved", "open"])
        // A refused seal never runs it.
        var ran = false
        XCTAssertFalse(try vault.sealIfActive(data, binding: binding, isActive: { false }, onSaved: { ran = true }))
        XCTAssertFalse(ran)
    }
}

private final class OrderLog: @unchecked Sendable {
    private let lock = NSLock()
    private var log: [String] = []
    var entries: [String] { lock.withLock { log } }
    func append(_ entry: String) { lock.withLock { log.append(entry) } }
}

/// In-memory vault items whose first issuer-entry write, once held, waits for a second seal to start.
private final class SealRaceItems: @unchecked Sendable {
    private let lock = NSLock()
    private var stores: [String: InMemoryTokenStore] = [:]
    private var held = false
    private var _seals = 0
    private var _writes = 0
    private let secondSeal = DispatchSemaphore(value: 0)
    private var returned = 0
    private let bothReturned = DispatchSemaphore(value: 0)
    func sealReturned() {
        let both: Bool = lock.withLock { returned += 1; return returned == 2 }
        if both { bothReturned.signal(); bothReturned.signal() }
    }
    func waitForBothSeals() { _ = bothReturned.wait(timeout: .now() + 5) }
    var seals: Int { lock.withLock { _seals } }
    /// Session writes to the issuer entry since `holdFirstWrite()`.
    var writes: Int { lock.withLock { _writes } }
    func holdFirstWrite() { lock.withLock { held = true; _writes = 0 } }
    func sealStarted() {
        let second: Bool = lock.withLock { _seals += 1; return _seals == 2 }
        if second { secondSeal.signal() }
    }
    func item(_ name: String) -> any TokenStore {
        lock.withLock {
            let store = stores[name] ?? InMemoryTokenStore()
            stores[name] = store
            return name.hasPrefix("key-") ? store : RaceItem(store: store, items: self)
        }
    }
    func wipe() { lock.withLock { stores.removeAll() } }
    fileprivate func willWrite() {
        let wait: Bool = lock.withLock {
            defer { held = false }
            _writes += 1
            return held
        }
        if wait { _ = secondSeal.wait(timeout: .now() + 5) }
    }
}

private final class RaceItem: TokenStore, @unchecked Sendable {
    let store: InMemoryTokenStore
    let items: SealRaceItems
    init(store: InMemoryTokenStore, items: SealRaceItems) { self.store = store; self.items = items }
    func load() throws(TokenStoreFailure) -> Data? { try store.load() }
    func save(_ data: Data) throws(TokenStoreFailure) {
        items.willWrite()
        try store.save(data)
    }
    func wipe() throws(TokenStoreFailure) { try store.wipe() }
}

/// A lookup answer handed to a `@Sendable` closure.
private struct MatrixSessionExchangeLookupBox: Sendable {
    let value: TenantExchangeLookup
    init(_ value: TenantExchangeLookup) { self.value = value }
}

// MARK: Round 3k

extension MatrixSessionExchangeTests {
    /// A's exchange runs at generation `0`; sibling B stores its own session on the same device `D` while A's
    /// `200` is on its way, and A's channel closes as that `200` arrives. A's session is dropped without a
    /// `/logout`: it would end `D`, and so B's session.
    func testCancelledGenerationZeroExchangePreservesStoredSiblingDevice() async throws {
        let issuer = "https://auth.kodera.test/realms/atelier"
        let device = "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"
        let atelier = try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: Self.server, userId: Self.userId),
                                              organisationId: "00000000-0000-4000-8000-000000000001",
                                              deviceId: "fixture-device")
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        _ = try vault.open(atelier)
        let accounts = MatrixAccessEndedAccounts()
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: Self.server, userId: Self.userId)
        let fence = SessionFence()
        let siblings = try PersistedMatrixSession(homeserverOrigin: "https://\(Self.server)", serverName: Self.server,
            userId: Self.userId, deviceId: device, accessToken: "mat_b", refreshToken: "mar_b")
        let siblingStored = LockedFlag()
        // A's `200` for (D, mat_1): its headers arrive, then B stores (D, mat_b), then A's channel closes, then
        // A's body completes.
        ExchangeFixture.install([
            .split(status: 200, headers: ["Content-Type": "application/json"], body: Data(Self.sessionJSON.utf8),
                   between: {
                       let stored = (try? vault.sealIfActive(siblings.encodeVaultData(), binding: atelier, isActive: {
                           !accounts.hasActiveDeviceLogout(key, deviceId: device)
                       }, onSaved: {
                           accounts.sessionStored(key, deviceId: device, accessToken: "mat_b")
                       })) ?? false
                       if stored { siblingStored.set() }
                       fence.invalidate()
                   }),
            Self.json(200),
        ])
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                                                 sleep: { _ in }, unit: { 0 })
        let endpoint = try MatrixSessionExchangeLookupBox(.advertised(endpoint()))
        guard let exchanger = wiring.makeExchanger(
            lookup: { _ in endpoint.value }, installationId: { Self.installationId }, idTokens: FakeIDTokens(),
            fence: fence, loopback: .refuse, protocolClass: ExchangeFixture.self) else { return XCTFail("switched on") }
        let client = MatrixRoomClient(
            coreRequester: try CoreRequester(coreApiOrigin: "https://api.kodera.test", loopback: .refuse,
                                             tokens: FakeIDTokens()),
            loopback: .refuse, protocolClass: ExchangeFixture.self)
        let transport = MatrixChannelConversationTransport(
            roomClient: client, organisationId: atelier.organisationId, organisationSlug: "atelier",
            matrixDomain: "kodera.test", vaultDeviceId: "01935800-0000-7000-8000-000000000042",
            initialExpectedSubject: Self.subject,
            expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in Self.subject },
            ssoAuthorizer: { _ throws(MatrixClientFailure) -> MatrixSsoTokenGrant in throw .identityUnavailable },
            loadVault: { _, _ in nil },
            saveVault: { _, _, data, admissionHolds, onSaved throws(MatrixClientFailure) -> Bool in
                do { return try vault.sealIfActive(data, binding: atelier, isActive: admissionHolds, onSaved: onSaved) }
                catch { throw .protocolViolation }
            },
            sessionExchanger: exchanger,
            interactiveFallbackAvailable: false,
            admitAccount: { tapped in accounts.admission(key, memberTapped: tapped) { _ in true } },
            admissionCurrent: { accounts.isCurrent(key, $0) },
            recoverySuperseded: { accounts.wasSupersededByRecovery(key, admission: $0, deviceId: $1, accessToken: $2) },
            beginDeviceLogout: { admission, deviceId, accessToken in
                vault.synchronized {
                    accounts.beginDeviceLogout(key, deviceId: deviceId, admission: admission, accessToken: accessToken)
                }
            },
            sessionFence: fence)
        XCTAssertEqual(accounts.generation(key), 0, "no `403` at all")
        do {
            _ = try await transport.syncWorkspace()
            XCTFail("an abandoned attempt never returns a session")
        } catch {
            XCTAssertEqual(error, .signedOut)
        }
        XCTAssertTrue(siblingStored.value, "B stored its session while A's exchange was in flight")
        let paths = ExchangeFixture.requests.map { $0.url?.path }
        XCTAssertEqual(paths, ["/_kodera/matrix/session"], "no `/logout` for mat_1 on D")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_b", "B's session stays")
        XCTAssertFalse(accounts.hasActiveDeviceLogout(key, deviceId: device))
    }
}

// MARK: Round 3l

extension MatrixSessionExchangeTests {
    private static let device = "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"
    /// Expected user, valid device and readable access token, but no refresh token: outside the contract.
    private static let malformedJSON = #"{"user_id":"@6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f:atelier.kodera.test","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_1","expires_in_ms":300000}"#

    func testAMalformedAnswerCompletedAfterTheChannelClosedIsStillAProtocolViolationAndLoggedOut() async throws {
        let fence = SessionFence()
        // The channel closes after the `200`'s headers arrived and before its body completed.
        ExchangeFixture.install([.split(status: 200, headers: ["Content-Type": "application/json"],
                                        body: Data(Self.malformedJSON.utf8), between: { fence.invalidate() }),
                                 Self.json(200)])
        do {
            let observed = await run(try exchanger(FakeIDTokens(), fence: fence))
            XCTAssertEqual(observed, .failure(.protocolViolation), "never a sign-out, never the fallback")
        }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        XCTAssertEqual(ExchangeFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_1")
    }

    func testAStreamedOversizedAnswerCompletedAfterTheChannelClosedIsStillAProtocolViolation() async throws {
        let fence = SessionFence()
        // The `200`'s headers arrive with no declared length; the channel closes before the chunk that goes
        // over the limit.
        ExchangeFixture.install([.split(status: 200, headers: ["Content-Type": "application/json"],
                                        body: Data(repeating: 0x61, count: 70_000), between: { fence.invalidate() })])
        do {
            let observed = await run(try exchanger(FakeIDTokens(), fence: fence))
            XCTAssertEqual(observed, .failure(.protocolViolation), "never a sign-out, never the fallback")
        }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session"])
    }

    func testAMalformedAnswersLogoutReservesItsDeviceAndIsSkippedWhereASiblingOwnsIt() async throws {
        let issuer = "https://auth.kodera.test/realms/atelier"
        let atelier = try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: Self.server, userId: Self.userId),
                                              organisationId: "00000000-0000-4000-8000-000000000001",
                                              deviceId: "fixture-device")
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        _ = try vault.open(atelier)
        let accounts = MatrixAccessEndedAccounts()
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: Self.server, userId: Self.userId)
        let siblings = try PersistedMatrixSession(homeserverOrigin: "https://\(Self.server)", serverName: Self.server,
            userId: Self.userId, deviceId: Self.device, accessToken: "mat_b", refreshToken: "mar_b")
        /// B's seal of (D, mat_b), as the app's vault does it: refused while D's logout is in flight.
        let siblingSeal: @Sendable () -> Bool = {
            (try? vault.sealIfActive(siblings.encodeVaultData(), binding: atelier, isActive: {
                accounts.canStoreOnDevice(key, deviceId: Self.device, admission: nil)
            }, onSaved: {
                accounts.sessionStored(key, deviceId: Self.device, accessToken: "mat_b")
            })) ?? false
        }
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                                                 sleep: { _ in }, unit: { 0 })
        let endpoint = try MatrixSessionExchangeLookupBox(.advertised(endpoint()))
        guard let exchanger = wiring.makeExchanger(
            lookup: { _ in endpoint.value }, installationId: { Self.installationId }, idTokens: FakeIDTokens(),
            fence: SessionFence(), loopback: .refuse, protocolClass: ExchangeFixture.self) else { return XCTFail("switched on") }
        let client = MatrixRoomClient(
            coreRequester: try CoreRequester(coreApiOrigin: "https://api.kodera.test", loopback: .refuse,
                                             tokens: FakeIDTokens()),
            loopback: .refuse, protocolClass: ExchangeFixture.self)
        let transport = MatrixChannelConversationTransport(
            roomClient: client, organisationId: atelier.organisationId, organisationSlug: "atelier",
            matrixDomain: "kodera.test", vaultDeviceId: "01935800-0000-7000-8000-000000000042",
            initialExpectedSubject: Self.subject,
            expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in Self.subject },
            ssoAuthorizer: { _ throws(MatrixClientFailure) -> MatrixSsoTokenGrant in throw .identityUnavailable },
            loadVault: { _, _ in nil },
            saveVault: { _, _, data, admissionHolds, onSaved throws(MatrixClientFailure) -> Bool in
                do { return try vault.sealIfActive(data, binding: atelier, isActive: admissionHolds, onSaved: onSaved) }
                catch { throw .protocolViolation }
            },
            sessionExchanger: exchanger,
            interactiveFallbackAvailable: false,
            admitAccount: { tapped in accounts.admission(key, memberTapped: tapped) { _ in true } },
            admissionCurrent: { accounts.isCurrent(key, $0) },
            beginDeviceLogout: { admission, deviceId, accessToken in
                vault.synchronized {
                    accounts.beginDeviceLogout(key, deviceId: deviceId, admission: admission, accessToken: accessToken)
                }
            },
            canStoreOnDevice: { accounts.canStoreOnDevice(key, deviceId: $1, admission: $0) })

        // While A's logout of the malformed answer's token is in flight, B's seal onto D is refused.
        let refusedWhileInFlight = LockedFlag()
        ExchangeFixture.install([Self.json(200, Self.malformedJSON),
                                 .prefaced({ if !siblingSeal() { refusedWhileInFlight.set() } }, Self.json(200))])
        do { _ = try await transport.syncWorkspace(); XCTFail("a malformed answer stores nothing") } catch {
            XCTAssertEqual(error, .protocolViolation)
        }
        XCTAssertTrue(refusedWhileInFlight.value, "B's seal onto D waits for the logout")
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session", "/_matrix/client/v3/logout"])
        XCTAssertEqual(ExchangeFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_1")
        XCTAssertNil(try vault.open(atelier).session, "nothing committed onto D")
        XCTAssertFalse(accounts.hasActiveDeviceLogout(key, deviceId: Self.device), "the lease is finished")

        // B stored its valid session on D first: A's cleanup sends no `/logout`, which would end B's device.
        XCTAssertTrue(siblingSeal())
        ExchangeFixture.install([Self.json(200, Self.malformedJSON), Self.json(200)])
        do { _ = try await transport.syncWorkspace(); XCTFail("a malformed answer stores nothing") } catch {
            XCTAssertEqual(error, .protocolViolation)
        }
        XCTAssertEqual(ExchangeFixture.requests.map { $0.url?.path }, ["/_kodera/matrix/session"], "no `/logout`")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_b", "B's device stays")
    }

    @MainActor
    func testADelayedCancellationOfOnePresentationNeverReachesTheNextPresentationsSheet() {
        let slot = MatrixSsoSheetSlot<FakeSheet>()
        let first = UUID(), second = UUID()
        let firstSheet = FakeSheet(), secondSheet = FakeSheet()
        slot.open(firstSheet, id: first)
        // The first presentation's sheet is done; the backend, shared, opens the next one's.
        slot.close(id: first)
        XCTAssertFalse(slot.isOccupied)
        slot.open(secondSheet, id: second)
        // The first presentation's queued cancellation (a `403`, the watchdog, a sign-out, a cancelled task)
        // runs only now, and its late cleanup too: neither reaches the second sheet.
        slot.sheet(for: first)?.cancel()
        slot.close(id: first)
        XCTAssertFalse(secondSheet.cancelled)
        XCTAssertTrue(slot.isOccupied, "the second sheet is still open")
        // Its own cancellation does.
        slot.sheet(for: second)?.cancel()
        XCTAssertTrue(secondSheet.cancelled)
        XCTAssertFalse(firstSheet.cancelled)
        slot.close(id: second)
        XCTAssertFalse(slot.isOccupied)
    }
}

@MainActor
private final class FakeSheet {
    private(set) var cancelled = false
    func cancel() { cancelled = true }
}

private final class LockedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var flag = false
    func set() { lock.withLock { flag = true } }
    var value: Bool { lock.withLock { flag } }
}
