import Foundation
import KoderaClient
import KoderaDomain
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// The build-time switch for the Matrix session exchange (SRV-ADR-0027, plan slice IO2).
///
/// Off in this slice: a build cut before IO3 never exchanges, so no exchanged session can exist without
/// IO3's sign-out rule. IO3 turns it on. While it is off no tenant is read for the exchange and no exchange
/// request is ever made, whatever Core advertises.
public enum MatrixSessionExchangeSwitch {
    public static let isCompiledOn = false
}

/// A forced refresh's ID token, once per exchange attempt: never reused across calls (IO1).
public protocol ExchangeIDTokenSource: Sendable {
    func exchangeIDToken() async throws(AccessTokenFailure) -> String
}

extension KoderaSignInService: ExchangeIDTokenSource {}

/// The client's waits (SRV-ADR-0027 "Availability and fallback").
public enum MatrixSessionExchangeBackoff {
    /// Consecutive `502`/`503`/`504` (or transport) retries before the endpoint counts as unavailable.
    public static let maxRetries = 3
    /// The wait an answer without `Retry-After` stands for.
    public static let defaultRetryAfter = 15
    /// A `Retry-After` longer than this is not slept through in the foreground: the attempt ends as if its
    /// retries were spent, and the member can try again later.
    public static let longestWait = 300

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

/// The exchange's own composition: the switch, whether the interactive fallback works on this platform,
/// and the wait seams tests replace.
public struct MatrixSessionExchangeWiring: Sendable {
    public let isEnabled: Bool
    /// B13's native callbacks in Synapse's `sso.client_whitelist` and the iOS scene-lifecycle fix must both
    /// have merged before the sign-in sheet may stand in for an unavailable exchange. Until then the member
    /// sees "Messages are not available yet" with Retry, never a broken sheet.
    public let interactiveFallbackAvailable: Bool
    let sleep: @Sendable (Duration) async throws -> Void
    let unit: @Sendable () -> Double

    public static let production = MatrixSessionExchangeWiring(
        isEnabled: MatrixSessionExchangeSwitch.isCompiledOn, interactiveFallbackAvailable: false)

    public init(isEnabled: Bool, interactiveFallbackAvailable: Bool,
                sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                unit: @escaping @Sendable () -> Double = { Double.random(in: 0..<1) }) {
        self.isEnabled = isEnabled
        self.interactiveFallbackAvailable = interactiveFallbackAvailable
        self.sleep = sleep
        self.unit = unit
    }

    /// `nil` while the switch is off: the transport then keeps today's path and never asks Core about the
    /// exchange. Otherwise every attempt reads Core's tenant first and sends nothing unless it advertises a
    /// URL that passes the check.
    public func makeExchanger(
        lookup: @escaping @Sendable () async -> TenantExchangeLookup,
        installationId: @escaping @Sendable () throws -> String,
        idTokens: any ExchangeIDTokenSource,
        expectedUserId: String,
        fence: SessionFence,
        loopback: LoopbackPolicy,
        protocolClass: URLProtocol.Type? = nil
    ) -> MatrixSessionExchanger? {
        guard isEnabled else { return nil }
        let wiring = self
        return { _ throws(MatrixClientFailure) -> MatrixExchangeResult in
            try fence.checkActive()
            guard case let .advertised(endpoint) = await lookup() else { return .notOffered }
            try fence.checkActive()
            let id: String
            do { id = try installationId() } catch { throw .identityUnavailable }
            let client = MatrixSessionExchangeClient(endpoint: endpoint, installationId: id, idTokens: idTokens,
                fence: fence, loopback: loopback, protocolClass: protocolClass, sleep: wiring.sleep, unit: wiring.unit)
            return try await client.exchange(expectedUserId: expectedUserId)
        }
    }
}

/// One exchange for one homeserver: the answer table of SRV-ADR-0027 and `matrix-session.openapi.yaml`.
///
/// | Answer | What the client does |
/// |---|---|
/// | `200` | checks every field and that `user_id` is the member's on `server_name`; a session that fails is logged out |
/// | `3xx`, `404`, `405` | unavailable: the fallback rule |
/// | `409` | waits `Retry-After`, retries once with a fresh ID token, then unavailable |
/// | `502`, `503`, `504`, transport | back-off (about 15, 30, 60 s with jitter, a longer `Retry-After` honoured), unavailable after the third retry |
/// | `401` | `.identityUnavailable`; never falls back, and is not Core's `401`: the Core session is untouched |
/// | `403` | `.forbidden`: access to this homeserver ended; never falls back |
/// | `429` | waits `Retry-After` and retries; `.rateLimited` once the retries are spent; never falls back |
/// | other | `.protocolViolation` |
public struct MatrixSessionExchangeClient: Sendable {
    public static let role = "app"
    static let responseByteLimit = 65_536
    static let timeout: TimeInterval = 15

    let endpoint: MatrixSessionExchangeEndpoint
    let installationId: String
    let idTokens: any ExchangeIDTokenSource
    let fence: SessionFence
    let loopback: LoopbackPolicy
    let protocolClass: URLProtocol.Type?
    let sleep: @Sendable (Duration) async throws -> Void
    let unit: @Sendable () -> Double

    public func exchange(expectedUserId: String) async throws(MatrixClientFailure) -> MatrixExchangeResult {
        guard Self.validInstallationId(installationId),
              (try? MatrixUserId(expectedUserId)) != nil,
              expectedUserId.hasSuffix(":" + endpoint.serverName) else { throw .invalidInput }
        // Only the app role: iOS asks for no notifications session until the extension ships (B2, ruling 2).
        let body = Data(#"{"installation_id":"\#(installationId)","role":"\#(Self.role)"}"#.utf8)
        var retries = 0
        var conflictRetried = false
        var rateRetries = 0
        while true {
            try fence.checkActive()
            let idToken = try await freshIDToken()
            try fence.checkActive()
            let answer = await ExchangeHTTPTransport(protocolClass: protocolClass, fence: fence)
                .post(endpoint.url, bearer: idToken, body: body)
            try fence.checkActive()
            switch answer {
            case .redirected, .tooLarge:
                return .unavailable
            case let .failure(reason):
                guard retries < MatrixSessionExchangeBackoff.maxRetries else { throw .transport(reason) }
                retries += 1
                guard try await wait(MatrixSessionExchangeBackoff.delay(retry: retries, retryAfter: nil, unit: unit()))
                else { throw .transport(reason) }
            case let .response(status, retryAfter, payload):
                switch status {
                case 200:
                    return try await session(from: payload, expectedUserId: expectedUserId)
                case 404, 405:
                    return .unavailable
                case 409:
                    guard !conflictRetried else { return .unavailable }
                    conflictRetried = true
                    guard try await wait(.seconds(retryAfter ?? 30)) else { return .unavailable }
                case 502, 503, 504:
                    guard retries < MatrixSessionExchangeBackoff.maxRetries else { return .unavailable }
                    retries += 1
                    guard try await wait(MatrixSessionExchangeBackoff.delay(retry: retries, retryAfter: retryAfter,
                                                                           unit: unit())) else { return .unavailable }
                case 401:
                    throw .identityUnavailable
                case 403:
                    throw .forbidden
                case 429:
                    guard rateRetries < MatrixSessionExchangeBackoff.maxRetries else { throw .rateLimited }
                    rateRetries += 1
                    guard try await wait(.seconds(retryAfter ?? MatrixSessionExchangeBackoff.defaultRetryAfter))
                    else { throw .rateLimited }
                default:
                    throw .protocolViolation
                }
            }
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

    /// False when the wait is longer than the foreground allows. A cancelled wait ends the attempt.
    private func wait(_ duration: Duration) async throws(MatrixClientFailure) -> Bool {
        guard duration <= .seconds(MatrixSessionExchangeBackoff.longestWait * 6 / 5) else { return false }
        do { try await sleep(duration) } catch {
            throw fence.isInvalidated ? .signedOut : .transport(.other)
        }
        try fence.checkActive()
        return true
    }

    /// The `200` body, checked field by field before anything is stored. A session that fails a check is
    /// logged out at once: the tokens it carries are never kept.
    private func session(from payload: Data, expectedUserId: String) async throws(MatrixClientFailure)
        -> MatrixExchangeResult {
        let leftover: String?
        let failure: MatrixClientFailure?
        switch endpoint.decodeSession(payload, expectedUserId: expectedUserId) {
        case let .session(session):
            guard fence.isInvalidated else { return .session(session) }
            (leftover, failure) = (session.accessToken, .signedOut)
        // Outside the contract: the endpoint counts as unavailable.
        case let .malformed(accessToken): (leftover, failure) = (accessToken, nil)
        case let .wrongUser(accessToken): (leftover, failure) = (accessToken, .forbidden)
        }
        if let leftover {
            await MatrixRoomClient.logoutStandalone(homeserverOrigin: endpoint.origin, matrixAccessToken: leftover,
                                                    loopback: loopback, protocolClass: protocolClass)
        }
        if let failure { throw failure }
        return .unavailable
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
    enum Answer: Sendable, Equatable {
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

    func post(_ url: URL, bearer: String, body requestBody: Data) async -> Answer {
        let request = Self.request(url, bearer: bearer, body: requestBody)
        let urlSession = URLSession(configuration: Self.configuration(protocolClass: protocolClass), delegate: self,
                                    delegateQueue: nil)
        let token = fence?.registerCancellation { [weak self] in self?.finish(.failure(.other)) }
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
                if cancelled { finish(.failure(.other), force: true) } else { task.resume() }
            }
        } onCancel: {
            self.finish(.failure(.other))
        }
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
        let refusal: Answer? = lock.withLock {
            guard let http = response as? HTTPURLResponse,
                  http.url?.absoluteString == expectedURL?.absoluteString else { return .redirected }
            if (300...399).contains(http.statusCode) { return .redirected }
            guard http.expectedContentLength <= Int64(MatrixSessionExchangeClient.responseByteLimit) else { return .tooLarge }
            status = http.statusCode
            retryAfter = (http.value(forHTTPHeaderField: "Retry-After")).flatMap { value in
                guard !value.isEmpty, value.count <= 9, value.utf8.allSatisfy({ (0x30...0x39).contains($0) }),
                      let seconds = Int(value), seconds >= 1 else { return nil }
                return seconds
            }
            return nil
        }
        completionHandler(refusal == nil ? .allow : .cancel)
        if let refusal { finish(refusal) }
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
