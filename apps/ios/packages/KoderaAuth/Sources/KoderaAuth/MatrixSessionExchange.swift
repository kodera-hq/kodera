import Foundation
import KoderaClient
import KoderaDomain
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Build-time gate for native exchange, further restricted by the current Core advertisement.
public enum MatrixSessionExchangeSwitch {
    public static let isCompiledOn = true
}

/// A forced refresh's ID token, once per exchange attempt: never reused across calls (IO1).
public protocol ExchangeIDTokenSource: Sendable {
    func exchangeIDToken() async throws(AccessTokenFailure) -> String
}

extension KoderaSignInService: ExchangeIDTokenSource {}

/// The client's waits (SRV-ADR-0027 "Availability and fallback").
public enum MatrixSessionExchangeBackoff {
    /// Consecutive `502`/`503`/`504` retries before the endpoint counts as unavailable: the fourth consecutive
    /// one falls back. Transport failures have their own count and never fall back.
    public static let maxRetries = 3
    /// The wait an answer without `Retry-After` stands for.
    public static let defaultRetryAfter = 15
    /// The longest base wait slept through in the foreground: 300 s.
    public static let longestWait = 300
    /// The longest sleep, jitter included: `longestWait` plus its 20 % jitter allowance, 360 s. A longer wait
    /// (a `Retry-After` from `409`, `429` or `502`/`503`/`504`, or a back-off) is not slept through: the endpoint's
    /// deadline is kept, the attempt ends as "try again in a moment", and nothing is sent to that endpoint, and
    /// no ID token is asked for, before the deadline (`MatrixSessionExchangeDeadlines`).
    public static let longestForegroundSleep = longestWait * 6 / 5

    /// The n-th consecutive retry (n ≥ 1) waits `max(R, min(60, 15 × 2^(n−1)))` seconds plus a uniform extra
    /// of 0 to 20 % of that wait (`unit` in `[0, 1)`): about 15, 30 and 60 s when `R` is 15. A longer
    /// `Retry-After` is always honoured.
    public static func delay(retry n: Int, retryAfter: Int?, unit: Double) -> Duration {
        let exponential = min(60, 15 << max(0, min(n - 1, 8)))
        let base = Double(max(retryAfter ?? defaultRetryAfter, exponential))
        let extra = base * 0.2 * min(max(unit, 0), 0.999_999)
        return .milliseconds(Int64((base + extra) * 1000))
    }
}

/// What each exchange endpoint asked the client to wait for, shared by every attempt on that endpoint: one
/// already waiting, a poll, Try again or a reopened channel. Keyed by the endpoint URL; one store per
/// `MatrixSessionExchangeWiring`. Every wait is kept before it starts and stays kept if it is interrupted.
public final class MatrixSessionExchangeDeadlines: @unchecked Sendable {
    struct Kept: Equatable {
        /// On the wiring's clock (`now`), in seconds.
        var notBefore: Double
        /// Consecutive `502`/`503`/`504` so far: the count goes on once the wait is over.
        var serverErrors: Int
        /// The one `409` retry was already used.
        var conflictRetried: Bool
        /// The attempt that is sleeping through this wait, if any: it alone may go on when it wakes.
        var owner: UUID?
    }

    /// Whether an attempt may submit now.
    enum Admission: Equatable {
        /// Nothing is kept, or the attempt's own wait is over.
        case clear
        /// Another attempt's wait is over: its counts carry on here.
        case resume(serverErrors: Int, conflictRetried: Bool)
        /// The endpoint asked for a wait that is not over.
        case wait
    }

    private let lock = NSLock()
    private var kept: [String: Kept] = [:]

    public init() {}

    func peek(_ key: String) -> Kept? { lock.withLock { kept[key] } }

    /// Keeps a wait. A later deadline already kept is never shortened, whoever kept it: two long waits that
    /// no attempt sleeps through (both without an owner) keep the later one too.
    func keep(_ key: String, _ value: Kept) {
        lock.withLock {
            if let current = kept[key], current.notBefore > value.notBefore { return }
            kept[key] = value
        }
    }

    /// Checked before every submission. An attempt waking from its own wait goes on even if the clock says
    /// otherwise (the device may have slept); any other attempt's deadline holds until the clock reaches it.
    func admit(_ key: String, attempt: UUID, now: Double) -> Admission {
        lock.withLock {
            guard let current = kept[key] else { return .clear }
            if current.owner == attempt {
                kept.removeValue(forKey: key)
                return .clear
            }
            guard now >= current.notBefore else { return .wait }
            kept.removeValue(forKey: key)
            return .resume(serverErrors: current.serverErrors, conflictRetried: current.conflictRetried)
        }
    }

    /// When the endpoint may be asked again, on the wiring's clock; `nil` when nothing is kept.
    public func notBefore(_ url: URL) -> Double? { peek(url.absoluteString)?.notBefore }
}

/// The exchange's own composition: the switch, whether the interactive fallback works on this platform,
/// the kept deadlines, and the clock and wait seams tests replace.
public struct MatrixSessionExchangeWiring: Sendable {
    public let isEnabled: Bool
    /// B13's native callbacks in Synapse's `sso.client_whitelist` and the iOS scene-lifecycle fix must both
    /// have merged before the sign-in sheet may stand in for an unavailable exchange. Until then the member
    /// sees "Messages are not available yet" with Retry, never a broken sheet. Even then, it opens only
    /// behind the member's own tap ("Open messages" or Try again).
    public let interactiveFallbackAvailable: Bool
    public let deadlines: MatrixSessionExchangeDeadlines
    let sleep: @Sendable (Duration) async throws -> Void
    let unit: @Sendable () -> Double
    let now: @Sendable () -> Double
    public let wallClock: @Sendable () -> Date

    public static let production = MatrixSessionExchangeWiring(
        isEnabled: MatrixSessionExchangeSwitch.isCompiledOn, interactiveFallbackAvailable: false)

    public init(isEnabled: Bool, interactiveFallbackAvailable: Bool,
                sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                unit: @escaping @Sendable () -> Double = { Double.random(in: 0..<1) },
                now: @escaping @Sendable () -> Double = { ProcessInfo.processInfo.systemUptime },
                deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines(),
                wallClock: @escaping @Sendable () -> Date = { Date() }) {
        self.isEnabled = isEnabled
        self.interactiveFallbackAvailable = interactiveFallbackAvailable
        self.sleep = sleep
        self.unit = unit
        self.now = now
        self.deadlines = deadlines
        self.wallClock = wallClock
    }

    /// `nil` while the switch is off: the transport then keeps today's path and never asks Core about the
    /// exchange. Otherwise every attempt reads Core's tenant first and sends nothing unless it advertises a
    /// URL for the requested homeserver that passes the check.
    public var sleepForRetry: @Sendable (Duration) async throws -> Void { sleep }

    public func makeExchanger(
        lookup: @escaping @Sendable (_ serverName: String) async -> TenantExchangeLookup,
        installationId: @escaping @Sendable () throws -> String,
        idTokens: any ExchangeIDTokenSource,
        fence: SessionFence,
        loopback: LoopbackPolicy,
        protocolClass: URLProtocol.Type? = nil,
        vault: KeychainSessionVault? = nil,
        binding: (@Sendable () -> SessionVaultBinding?)? = nil,
        role: MatrixSessionRole = .app
    ) -> MatrixSessionExchanger? {
        guard isEnabled else { return nil }
        let wiring = self
        return { request throws(MatrixClientFailure) -> MatrixExchangeResult in
            let client = MatrixSessionExchangeClient(lookup: lookup, installationId: installationId, idTokens: idTokens,
                fence: fence, loopback: loopback, protocolClass: protocolClass, sleep: wiring.sleep, unit: wiring.unit,
                now: wiring.now, deadlines: wiring.deadlines, sessionRole: role)
            return try await client.exchange(serverName: request.serverName, expectedUserId: request.expectedUserId,
                                             shouldLogoutCancelled: request.shouldLogoutCancelled,
                                             beforeSubmit: request.beforeSubmit, vault: vault, binding: binding)
        }
    }
}

/// One exchange for one homeserver: the answer table of SRV-ADR-0027 and `matrix-session.openapi.yaml`.
///
/// | Answer | What the client does |
/// |---|---|
/// | `200` | checks every field and that `user_id` is the member's on `server_name`; a session that fails, or that arrives after the attempt was abandoned, is logged out. A malformed or oversized body is `.protocolViolation` (any token it carries is logged out), never the fallback |
/// | `3xx`, `404`, `405` | unavailable: the fallback rule |
/// | `409` | waits `Retry-After`, retries once with a fresh ID token; a second consecutive `409` is unavailable |
/// | `502`, `503`, `504` | back-off (about 15, 30, 60 s with jitter, a longer `Retry-After` honoured), unavailable at the fourth consecutive one |
/// | transport | the same back-off on its own count; `.transport` after the third retry, never a fallback. It interrupts the run: the consecutive `5xx` and `409` counts start again |
/// | `401` | one retry with a fresh ID token; a second `401` is `.identityUnavailable`. Never falls back, and is not Core's `401`: the Core session is untouched |
/// | `403` | `.accessEnded`: access to this homeserver ended; never falls back |
/// | `429` | waits `Retry-After` and retries; `.rateLimited` once the retries are spent; never falls back |
/// | other | `.protocolViolation` |
///
/// The status is read from the headers: a non-`200` body is never read, so its size cannot change the
/// answer. A wait longer than `MatrixSessionExchangeBackoff.longestForegroundSleep` is kept per endpoint.
public struct MatrixSessionExchangeClient: Sendable {
    public static let role = "app"
    static let responseByteLimit = 65_536
    static let timeout: TimeInterval = 15

    let lookup: @Sendable (String) async -> TenantExchangeLookup
    let installationId: @Sendable () throws -> String
    let idTokens: any ExchangeIDTokenSource
    let fence: SessionFence
    let loopback: LoopbackPolicy
    let protocolClass: URLProtocol.Type?
    let sleep: @Sendable (Duration) async throws -> Void
    let unit: @Sendable () -> Double
    let now: @Sendable () -> Double
    let deadlines: MatrixSessionExchangeDeadlines
    let sessionRole: MatrixSessionRole

    init(
        lookup: @escaping @Sendable (String) async -> TenantExchangeLookup,
        installationId: @escaping @Sendable () throws -> String,
        idTokens: any ExchangeIDTokenSource,
        fence: SessionFence,
        loopback: LoopbackPolicy,
        protocolClass: URLProtocol.Type?,
        sleep: @escaping @Sendable (Duration) async throws -> Void,
        unit: @escaping @Sendable () -> Double,
        now: @escaping @Sendable () -> Double,
        deadlines: MatrixSessionExchangeDeadlines,
        sessionRole: MatrixSessionRole = .app
    ) {
        self.lookup = lookup
        self.installationId = installationId
        self.idTokens = idTokens
        self.fence = fence
        self.loopback = loopback
        self.protocolClass = protocolClass
        self.sleep = sleep
        self.unit = unit
        self.now = now
        self.deadlines = deadlines
        self.sessionRole = sessionRole
    }

    /// The counts one attempt carries, and keeps with a deadline.
    private struct Counts {
        var serverErrors = 0
        var conflictRetried = false
        var transientStatusRetries = 0
        var transportRetries = 0
        var rateRetries = 0
        var unauthenticatedRetried = false
    }
    /// Upper bound on combined `409` and `502`/`503`/`504` retries in one attempt so alternating
    /// statuses cannot reset each other indefinitely while preserving consecutive-reset rules.
    private static let maxTransientStatusRetries = MatrixSessionExchangeBackoff.maxRetries * 2

    /// `shouldLogoutCancelled` is asked for a valid `200` session that arrived once the attempt was abandoned
    /// (`false`: a sibling's recovery of that device owns the account, and the session is dropped without a
    /// logout), and for a malformed `200`'s readable token, with its device when readable (`nil` otherwise),
    /// before that token is logged out. `beforeSubmit` runs before every ID token is asked for and before every `POST`, retries included:
    /// it throws to end the attempt with nothing more sent.
    func exchange(serverName: String, expectedUserId: String,
                         shouldLogoutCancelled: @Sendable (_ deviceId: String?, _ accessToken: String) -> Bool = { _, _ in true },
                         beforeSubmit: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil,
                         vault: KeychainSessionVault? = nil, binding: (@Sendable () -> SessionVaultBinding?)? = nil)
        async throws(MatrixClientFailure) -> MatrixExchangeResult {
        let attempt = UUID()
        var counts = Counts()
        var unknown = false
        var first: (endpoint: MatrixSessionExchangeEndpoint, installation: String, binding: SessionVaultBinding?)?
        while true {
            try fence.checkActive()
            let authority = await lookup(serverName)
            try fence.checkActive()
            guard !Task.isCancelled else { throw .signedOut }
            guard case let .advertised(endpoint) = authority, endpoint.serverName == serverName.lowercased() else {
                if first != nil { throw .serviceUnavailable }
                return .notOffered
            }
            let installation: String
            let scope: SessionVaultBinding?
            if let first {
                // A new authority needs a new attempt. An uncertain admission stays bound to its original origin.
                guard first.endpoint == endpoint else { throw .serviceUnavailable }
                (installation, scope) = (first.installation, first.binding)
            } else {
                scope = binding?()
                do {
                    if let vault, let scope,
                       try vault.pendingSignOuts().contains(where: { $0.target.issuer == scope.issuer }) {
                        throw MatrixClientFailure.serviceUnavailable
                    }
                    installation = try installationId()
                } catch let failure as MatrixClientFailure { throw failure } catch { throw .serviceUnavailable }
                guard Self.validInstallationId(installation),
                      (try? MatrixUserId(expectedUserId)) != nil,
                      expectedUserId.hasSuffix(":" + endpoint.serverName) else { throw .invalidInput }
                first = (endpoint, installation, scope)
            }
            let key = endpoint.url.absoluteString
            let body = Data(#"{"installation_id":"\#(installation)","role":"\#(sessionRole.rawValue)"}"#.utf8)
            // Before every submission, this attempt's first and each retry: a wait the endpoint asked for and
            // that is not over (this attempt's own excepted) means nothing is sent and no ID token is asked for.
            try admit(key, attempt: attempt, counts: &counts)
            // The account's access, before any ID token is asked for: a sibling's `403` (heard while this attempt
            // waited out a back-off) ends it here.
            try beforeSubmit?()
            let idToken = try await freshIDToken()
            try fence.checkActive()
            // Again once the ID token arrived: another attempt may have kept a wait while this one was refreshing.
            try admit(key, attempt: attempt, counts: &counts)
            let submit: ExchangeHTTPTransport.Submit = { (resume: () throws(MatrixClientFailure) -> Void) throws(MatrixClientFailure) in
                try fence.checkActive()
                try beforeSubmit?()
                guard let vault, let scope else { try resume(); return }
                do {
                    try vault.submitExchange(attempt, binding: scope, endpoint: endpoint,
                                             installationId: installation, fence: fence, resume: resume)
                } catch let failure as MatrixClientFailure { throw failure } catch { throw .serviceUnavailable }
            }
            let answer = await ExchangeHTTPTransport(protocolClass: protocolClass, fence: fence)
                .post(endpoint.url, bearer: idToken, body: body, submit: submit)
            if let vault, scope != nil {
                if case let .response(status, _, payload) = answer {
                    let nonIssuing = [400, 401, 403, 404, 405, 409, 410, 413, 415, 422, 429, 431].contains(status)
                    if status == 200, case let .session(issued) = endpoint.decodeSession(payload, expectedUserId: expectedUserId) {
                        vault.recordIssuedExchange(attempt, token: issued.accessToken)
                    } else if nonIssuing && !unknown {
                        vault.recordExchangeAnswer(attempt, nonIssuing: true)
                    }
                    unknown = unknown || !nonIssuing
                } else if case .refused = answer {
                    // The gate declined before the HTTP task was resumed.
                } else {
                    unknown = true
                }
            }
            // A completed `200` comes before the fence: if the attempt was abandoned meanwhile, the session it
            // carries is logged out here, never dropped.
            if case let .response(200, _, payload) = answer {
                return try await session(from: payload, endpoint: endpoint, expectedUserId: expectedUserId,
                                         shouldLogoutCancelled: shouldLogoutCancelled)
            }
            // A completed `403` too: the homeserver ended the member's access whether or not the attempt is still
            // wanted, and the caller must remove the account's stored session rather than read a sign-out.
            if case .response(403, _, _) = answer { throw .accessEnded }
            // A `200` over the size limit is outside the contract, whether or not the attempt is still wanted
            // (its body is read to its end once its headers arrived): never the fallback, never a sign-out.
            if case .tooLarge = answer { throw .protocolViolation }
            try fence.checkActive()
            switch answer {
            case let .refused(failure):
                throw failure
            case .redirected:
                return .unavailable
            case .tooLarge:
                throw .protocolViolation
            case let .failure(reason):
                // An interrupted run: the next answer starts the consecutive counts again (SRV-ADR-0027).
                counts.serverErrors = 0
                counts.conflictRetried = false
                guard counts.transportRetries < MatrixSessionExchangeBackoff.maxRetries else { throw .transport(reason) }
                counts.transportRetries += 1
                try await pause(MatrixSessionExchangeBackoff.delay(retry: counts.transportRetries, retryAfter: nil,
                                                                   unit: unit()), key: key, counts: counts, attempt: nil)
            case let .response(status, retryAfter, _):
                // Only consecutive server errors, and only consecutive `409`s, count toward the fallback.
                if !(502...504).contains(status) { counts.serverErrors = 0 }
                if status != 409 { counts.conflictRetried = false }
                switch status {
                case 404, 405:
                    return .unavailable
                case 409:
                    guard !counts.conflictRetried,
                          counts.transientStatusRetries < Self.maxTransientStatusRetries else { return .unavailable }
                    counts.conflictRetried = true
                    counts.transientStatusRetries += 1
                    try await pause(.seconds(retryAfter ?? 30), key: key, counts: counts, attempt: attempt)
                case 502, 503, 504:
                    guard counts.serverErrors < MatrixSessionExchangeBackoff.maxRetries,
                          counts.transientStatusRetries < Self.maxTransientStatusRetries else { return .unavailable }
                    counts.serverErrors += 1
                    counts.transientStatusRetries += 1
                    try await pause(MatrixSessionExchangeBackoff.delay(retry: counts.serverErrors,
                                                                       retryAfter: retryAfter, unit: unit()),
                                    key: key, counts: counts, attempt: attempt)
                case 401:
                    // One retry with a fresh ID token (the loop asks for one); a second `401` ends the attempt.
                    guard !counts.unauthenticatedRetried else { throw .identityUnavailable }
                    counts.unauthenticatedRetried = true
                case 403:
                    throw .accessEnded
                case 429:
                    let wait = Duration.seconds(retryAfter ?? MatrixSessionExchangeBackoff.defaultRetryAfter)
                    guard counts.rateRetries < MatrixSessionExchangeBackoff.maxRetries else {
                        keep(wait, key: key, counts: counts, owner: nil)
                        throw .rateLimited
                    }
                    counts.rateRetries += 1
                    try await pause(wait, key: key, counts: counts, attempt: attempt)
                default:
                    throw .protocolViolation
                }
            }
        }
    }

    /// `.rateLimited` while a wait kept for the endpoint is not over; another attempt's counts carry on here.
    private func admit(_ key: String, attempt: UUID, counts: inout Counts) throws(MatrixClientFailure) {
        switch deadlines.admit(key, attempt: attempt, now: now()) {
        case .clear: break
        case let .resume(serverErrors, conflictRetried):
            counts.serverErrors = max(counts.serverErrors, serverErrors)
            counts.conflictRetried = counts.conflictRetried || conflictRetried
        case .wait: throw .rateLimited
        }
    }

    /// A fresh ID token for this attempt alone.
    private func freshIDToken() async throws(MatrixClientFailure) -> String {
        let token: String
        do { token = try await idTokens.exchangeIDToken() } catch {
            switch error {
            case .signedOut: throw .signedOut
            case .signedOutNotWiped: throw .signedOutNotWiped
            case .unavailable: throw .identityUnavailable
            }
        }
        // The service refuses an Authorization header over 8 KiB.
        guard (1...8_000).contains(token.utf8.count), token.utf8.allSatisfy({ $0 > 0x20 && $0 < 0x7F }) else {
            throw .identityUnavailable
        }
        return token
    }

    /// Sleeps `duration`. The wait is kept for the endpoint before the sleep starts, so a concurrent attempt
    /// and the next one (a poll, Try again, a reopened channel) honour it too, and it stays kept when the sleep
    /// is interrupted (the channel closed, the app went away). A wait longer than the foreground allows is not
    /// slept: the attempt ends as `.rateLimited` ("Try again in a moment"), never as a fallback. `attempt` is
    /// `nil` for a lost connection's own back-off: the endpoint asked for nothing, so nothing is kept for it.
    private func pause(_ duration: Duration, key: String, counts: Counts, attempt: UUID?) async throws(MatrixClientFailure) {
        guard duration <= .seconds(MatrixSessionExchangeBackoff.longestForegroundSleep) else {
            keep(duration, key: key, counts: counts, owner: nil)
            throw .rateLimited
        }
        if let attempt { keep(duration, key: key, counts: counts, owner: attempt) }
        do { try await sleep(duration) } catch {
            throw fence.isInvalidated ? .signedOut : .transport(.other)
        }
        try fence.checkActive()
    }

    private func keep(_ wait: Duration, key: String, counts: Counts, owner: UUID?) {
        let seconds = Double(wait.components.seconds) + Double(wait.components.attoseconds) / 1e18
        deadlines.keep(key, .init(notBefore: now() + seconds, serverErrors: counts.serverErrors,
                                  conflictRetried: counts.conflictRetried, owner: owner))
    }

    /// The `200` body, checked field by field before anything is stored. A session that fails a check, or
    /// that arrives once the attempt was abandoned (signed out, channel closed, task cancelled), is logged out
    /// at once: the tokens it carries are never kept, and never left behind. The one exception is an abandoned
    /// attempt's valid session for a device a sibling's recovery already owns (`shouldLogoutCancelled` false):
    /// a logout would end that sibling's device, so the session is only dropped. A malformed answer's token is
    /// logged out under the same reservation (its device, or every device of the account when unreadable), and
    /// is skipped when a sibling's session on that device owns the account; it is a `.protocolViolation` in
    /// every case, abandoned or not.
    private func session(from payload: Data, endpoint: MatrixSessionExchangeEndpoint, expectedUserId: String,
                         shouldLogoutCancelled: (_ deviceId: String?, _ accessToken: String) -> Bool) async throws(MatrixClientFailure)
        -> MatrixExchangeResult {
        let leftover: String?
        let failure: MatrixClientFailure
        switch endpoint.decodeSession(payload, expectedUserId: expectedUserId) {
        case let .session(session):
            guard fence.isInvalidated || Task.isCancelled else { return .session(session) }
            (leftover, failure) = (shouldLogoutCancelled(session.deviceId, session.accessToken) ? session.accessToken : nil,
                                   .signedOut)
        // Outside the contract: never the fallback (SRV-ADR-0027 "Availability and fallback" lists what is). Any
        // token it carries is logged out.
        case let .malformed(accessToken, deviceId):
            (leftover, failure) = (accessToken.flatMap { shouldLogoutCancelled(deviceId, $0) ? $0 : nil },
                                   .protocolViolation)
        case let .wrongUser(accessToken): (leftover, failure) = (accessToken, .forbidden)
        }
        if let leftover {
            // Detached: a cancelled caller cannot cut the logout short.
            await Task.detached { [origin = endpoint.origin, loopback, protocolClass] in
                await MatrixRoomClient.logoutStandalone(homeserverOrigin: origin, matrixAccessToken: leftover,
                                                        loopback: loopback, protocolClass: protocolClass)
            }.value
        }
        throw failure
    }

    /// `^[A-Za-z0-9_-]{22,43}$`: 16 to 32 random bytes, base64url without padding.
    static func validInstallationId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        return (22...43).contains(bytes.count) && bytes.allSatisfy {
            (0x30...0x39).contains($0) || (0x41...0x5A).contains($0) || (0x61...0x7A).contains($0) || $0 == 0x2D || $0 == 0x5F
        }
    }
}

/// One exchange request on its own ephemeral session: no redirect followed, no proxy, no cookies, cache
/// or credential storage. A `3xx` is never followed: the bearer reaches only the advertised origin.
final class ExchangeHTTPTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    typealias Submit = @Sendable (() throws(MatrixClientFailure) -> Void) throws(MatrixClientFailure) -> Void

    enum Answer: Sendable, Equatable {
        case refused(MatrixClientFailure)
        case response(status: Int, retryAfter: Int?, body: Data)
        case redirected
        case tooLarge
        case failure(TransportFailure)
    }

    private let protocolClass: URLProtocol.Type?
    private let fence: SessionFence?
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Answer, Never>?
    private var session: URLSession?
    private var expectedURL: URL?
    private var status: Int?
    private var retryAfter: Int?
    private var body = Data()
    private var done = false

    init(protocolClass: URLProtocol.Type?, fence: SessionFence?) {
        self.protocolClass = protocolClass
        self.fence = fence
    }

    /// The hardened configuration, exposed for the test that proves it.
    static func configuration(protocolClass: URLProtocol.Type?) -> URLSessionConfiguration {
        let config = URLSessionConfiguration.ephemeral
        config.connectionProxyDictionary = [:]
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = MatrixSessionExchangeClient.timeout
        config.timeoutIntervalForResource = MatrixSessionExchangeClient.timeout
        if let protocolClass { config.protocolClasses = [protocolClass] }
        return config
    }

    static func request(_ url: URL, bearer: String, body: Data) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: MatrixSessionExchangeClient.timeout)
        request.httpMethod = "POST"
        request.httpShouldHandleCookies = false
        request.setValue("Bearer " + bearer, forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        request.httpBody = body
        return request
    }

    func post(_ url: URL, bearer: String, body requestBody: Data, submit: Submit? = nil) async -> Answer {
        let request = Self.request(url, bearer: bearer, body: requestBody)
        let urlSession = URLSession(configuration: Self.configuration(protocolClass: protocolClass), delegate: self,
                                    delegateQueue: nil)
        let token = fence?.registerCancellation { [weak self] in self?.abandon() }
        defer { fence?.unregisterCancellation(token) }
        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let task = urlSession.dataTask(with: request)
                let cancelled = lock.withLock { () -> Bool in
                    self.continuation = continuation
                    self.session = urlSession
                    self.expectedURL = url
                    return done
                }
                if cancelled { finish(.failure(.other), force: true) }
                else if let submit {
                    do throws(MatrixClientFailure) {
                        try submit { () throws(MatrixClientFailure) in
                            let started = self.lock.withLock {
                                guard !self.done, !Task.isCancelled, self.fence?.isInvalidated != true else { return false }
                                task.resume()
                                return true
                            }
                            if !started { throw .signedOut }
                        }
                    }
                    catch { finish(.refused(error)) }
                } else { task.resume() }
            }
        } onCancel: {
            self.abandon()
        }
    }

    /// The caller gave up (signed out, channel closed, task cancelled). A `200` whose headers already arrived
    /// carries issued credentials: it is read to its end (bounded by the size limit and the timeout) so the
    /// caller can log them out. Anything else ends now.
    private func abandon() {
        let issuing = lock.withLock { status == 200 && !done }
        if !issuing { finish(.failure(.other)) }
    }

    private func finish(_ answer: Answer, force: Bool = false) {
        let (continuation, session): (CheckedContinuation<Answer, Never>?, URLSession?) = lock.withLock {
            guard !done || force else { return (nil, nil) }
            done = true
            defer { self.continuation = nil; self.session = nil }
            return (self.continuation, self.session)
        }
        session?.invalidateAndCancel()
        continuation?.resume(returning: answer)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        // The status decides first. Only a `200` body is read; any other answer is complete with its headers,
        // so an oversized error body can never turn a `403` or `429` into "unavailable". An answer complete
        // with its headers is claimed in the same critical section that reads it: an `abandon()` racing in
        // (the channel closed) can no longer replace a completed `403` with a transport failure.
        let (early, continuation, owned): (Answer?, CheckedContinuation<Answer, Never>?, URLSession?) = lock.withLock {
            let early = earlyAnswer(response)
            guard let early, !done else { return (early, nil, nil) }
            done = true
            defer { self.continuation = nil; self.session = nil }
            return (early, self.continuation, self.session)
        }
        completionHandler(early == nil ? .allow : .cancel)
        guard let early else { return }
        owned?.invalidateAndCancel()
        continuation?.resume(returning: early)
    }

    /// Under `lock`: the answer the headers alone complete, or `nil` for a `200` whose body is read next.
    private func earlyAnswer(_ response: URLResponse) -> Answer? {
        guard let http = response as? HTTPURLResponse,
              http.url?.absoluteString == expectedURL?.absoluteString else { return .redirected }
        if (300...399).contains(http.statusCode) { return .redirected }
        let seconds = (http.value(forHTTPHeaderField: "Retry-After")).flatMap { value -> Int? in
            guard !value.isEmpty, value.count <= 9, value.utf8.allSatisfy({ (0x30...0x39).contains($0) }),
                  let seconds = Int(value), seconds >= 1 else { return nil }
            return seconds
        }
        guard http.statusCode == 200 else {
            return .response(status: http.statusCode, retryAfter: seconds, body: Data())
        }
        guard http.expectedContentLength <= Int64(MatrixSessionExchangeClient.responseByteLimit) else { return .tooLarge }
        status = http.statusCode
        retryAfter = seconds
        return nil
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let overflow = lock.withLock { () -> Bool in
            guard data.count <= MatrixSessionExchangeClient.responseByteLimit - body.count else { return true }
            body.append(data)
            return false
        }
        if overflow { finish(.tooLarge) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let answer: Answer = lock.withLock {
            if let error { return .failure(Self.mapError(error)) }
            guard let status else { return .redirected }
            return .response(status: status, retryAfter: retryAfter, body: body)
        }
        finish(answer)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
        finish(.redirected)
    }

    private static func mapError(_ error: Error) -> TransportFailure {
        switch (error as? URLError)?.code {
        case .timedOut: .timeout
        case .notConnectedToInternet, .networkConnectionLost, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed:
            .offline
        case .serverCertificateUntrusted, .serverCertificateHasBadDate, .serverCertificateHasUnknownRoot,
             .serverCertificateNotYetValid, .secureConnectionFailed:
            .tls
        default: .other
        }
    }
}
