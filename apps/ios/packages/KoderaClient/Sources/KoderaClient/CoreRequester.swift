import Foundation

// Covers 500 channels with 1,024 four-byte UTF-8 topic scalars and bounded metadata.
let coreResponseByteLimit = 4 * 1024 * 1024
// FFI-ADR-0002 bounded pre-parse response cap for confidential relay endpoints (512 KiB).
let confidentialResponseByteLimit = 524_288
// Largest confidential POST body (`read-operation` wrapping `commit-epoch` of 786,432 B).
let confidentialRequestByteLimit = 787_456
let confidentialMaxSafeInteger: UInt64 = 9_007_199_254_740_991
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import KoderaDomain

/// Passive internal test observations. Counts are logical Data counts, never capacity or process memory.
struct CoreBodyObservation: Sendable {
    enum Phase: Equatable, Sendable { case completeBody, retained, headerAccepted, headerRejected, overflow, terminal, sessionDrained }
    let attempt: UUID
    let sequence: Int
    let phase: Phase
    let retained: Int
    let incoming: Int
}

/// Why an access token could not be supplied.
public enum AccessTokenFailure: Error, Equatable, Sendable {
    /// The grant is gone (refused refresh, revoked, never signed in). The stored state is already wiped.
    case signedOut
    /// The grant is gone, as for `signedOut`, but its stored copy could not be deleted from this device.
    case signedOutNotWiped
    /// The identity provider could not be reached; the stored state is kept.
    case unavailable
}

/// The session ended, but its stored copy could not be deleted from this device. The caller must say so,
/// and make sure the copy is never resumed.
public struct SessionNotWiped: Error, Equatable, Sendable {
    public init() {}
}

/// An access token, and the session that served it.
public struct AccessToken: Sendable {
    public let value: String
    /// Opaque to Core clients: handed back to `endSessionLocally(servedBy:)`, so a refusal ends the session
    /// that served the token and never one that replaced it.
    public let session: UInt64

    public init(value: String, session: UInt64) {
        self.value = value
        self.session = session
    }
}

/// The sign-in owner, seen from Core clients. Implementations never log or expose tokens otherwise.
public protocol AccessTokenProvider: Sendable {
    /// A currently valid access token, refreshed first when it has expired or when `forceRefresh` is set.
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken
    /// The member's explicit sign-out: wipe the stored state, then revoke the refresh token. The session
    /// is over either way; the error says the stored copy is still on the device.
    func signOut() async throws(SessionNotWiped)
    /// End the session that served a token on this device only: wipe the stored state and ask the provider
    /// nothing, since revocation would end the member's sessions on their other devices too. Nothing
    /// happens when that session has already ended. The error is `signOut()`'s.
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped)
}

/// Closed set of HTTP methods admitted on confidential relay routes.
enum ConfidentialHTTPMethod: String, Sendable {
    case get = "GET"
    case post = "POST"
    case delete = "DELETE"
}

/// Preserved response headers for confidential relay endpoints.
struct CoreConfidentialHeaders: Equatable, Sendable {
    let contentType: String?
    let retryAfter: String?
    let requestId: String?
    let nextVerificationRevision: String?
    let nextBackupEpoch: String?
    let idempotencyReplayed: String?

    init(
        contentType: String? = nil,
        retryAfter: String? = nil,
        requestId: String? = nil,
        nextVerificationRevision: String? = nil,
        nextBackupEpoch: String? = nil,
        idempotencyReplayed: String? = nil
    ) {
        self.contentType = contentType
        self.retryAfter = retryAfter
        self.requestId = requestId
        self.nextVerificationRevision = nextVerificationRevision
        self.nextBackupEpoch = nextBackupEpoch
        self.idempotencyReplayed = idempotencyReplayed
    }

    init(from response: HTTPURLResponse) {
        contentType = response.value(forHTTPHeaderField: "Content-Type")
        retryAfter = response.value(forHTTPHeaderField: "Retry-After")
        requestId = response.value(forHTTPHeaderField: "X-Request-Id")
        nextVerificationRevision = response.value(forHTTPHeaderField: "X-Kodera-Next-Verification-Revision")
        nextBackupEpoch = response.value(forHTTPHeaderField: "X-Kodera-Next-Backup-Epoch")
        idempotencyReplayed = response.value(forHTTPHeaderField: "Idempotency-Replayed")
    }
}

/// What one authorised confidential relay request came to, preserving problem bodies and relay headers.
enum CoreConfidentialReply: Equatable, Sendable {
    /// Core answered with any status other than 401 (including 403/409/410/429/503) within `confidentialResponseByteLimit`.
    case answered(status: Int, body: Data, headers: CoreConfidentialHeaders)
    /// Request or response exceeded confidential byte limits.
    case tooLarge
    /// Path, query, or idempotency key was refused before any token was asked for.
    case pathRefused
    /// The session ended: Core refused a freshly refreshed token, or the refresh itself was refused.
    case signedOut
    /// The session ended, as for `signedOut`, but its stored copy could not be deleted from this device.
    case signedOutNotWiped
    /// The identity provider could not be reached for a token; nothing was sent to Core.
    case identityUnavailable
    /// Core answered with a redirect, which is never followed.
    case redirected
    /// The request did not complete, or (`.other`) the call was cancelled or the requester was invalidated.
    case transport(TransportFailure)
}

/// What one authorised Core request came to, before its caller reads the body.
enum CoreReply: Equatable, Sendable {
    /// Core answered with a status other than 401 or 403, and a body within `coreResponseByteLimit`.
    case answered(status: Int, body: Data)
    /// Core's answer was over `coreResponseByteLimit`; nothing of it is handed on.
    case tooLarge
    /// The path could leave the Core origin. It was refused before any token was asked for, and nothing
    /// was sent.
    case pathRefused
    /// 403: no access. It is not retried, and the session is kept.
    case forbidden
    /// The session ended: Core refused a freshly refreshed token, or the refresh itself was refused.
    case signedOut
    /// The session ended, as for `signedOut`, but its stored copy could not be deleted from this device.
    case signedOutNotWiped
    /// The identity provider could not be reached for a token; nothing was sent to Core.
    case identityUnavailable
    /// Core answered with a redirect, which is never followed.
    case redirected
    /// The request did not complete, or (`.other`) the call was cancelled or the requester was invalidated.
    case transport(TransportFailure)
}

/// The one path every authorised Core request takes, so the refusal policy lives in one place.
///
/// It is bound to one Core origin, validated once when it is built, and a request names only a path on
/// it: a path that could leave the origin is refused before any token is asked for, so the bearer token
/// is only ever sent to that origin. The app builds one requester per signed-in session, hands it to
/// every Core client of that session, and invalidates it when it leaves that session: from then on the
/// requester asks for no token and sends no request (see `invalidate()`).
///
/// The bearer comes from the sign-in owner. A 401 earns exactly one forced refresh and one retry; a second
/// 401 ends the session that served the refused token, on this device only and without revoking, and never
/// one that replaced it. A 403 is "no access", with no retry and no sign-out. Each request goes out on its
/// own ephemeral session with no cookies, cache or credential storage, and no redirect is followed, so the
/// token cannot be forwarded to another origin.
public actor CoreRequester {
    private let origin: String
    private let tokens: any AccessTokenProvider
    private let tokenBinding = TokenBindingBox()
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let observeBody: (@Sendable (CoreBodyObservation) -> Void)?
    /// Set by `invalidate()`. Behind a lock rather than on the actor, so the owner closes the requester
    /// synchronously as it leaves the session, before any later call can reach the actor.
    private let closed = ClosedFlag()

    /// Throws when `coreApiOrigin` is not an origin `IssuerAdmission.validateOrigin` admits.
    public init(coreApiOrigin: String, loopback: LoopbackPolicy, tokens: any AccessTokenProvider) throws {
        try self.init(coreApiOrigin: coreApiOrigin, loopback: loopback, tokens: tokens, protocolClass: nil, timeout: 15,
                      observeBody: nil)
    }

    /// `protocolClass` is the test seam; production callers cannot supply a fixture transport.
    init(coreApiOrigin: String, loopback: LoopbackPolicy, tokens: any AccessTokenProvider,
         protocolClass: URLProtocol.Type?, timeout: TimeInterval,
         observeBody: (@Sendable (CoreBodyObservation) -> Void)? = nil) throws {
        try IssuerAdmission.validateOrigin(coreApiOrigin, loopback: loopback)
        origin = coreApiOrigin
        self.tokens = tokens
        self.protocolClass = protocolClass
        self.timeout = timeout
        self.observeBody = observeBody
    }

    /// One separate requester for the detached realm owner, using the same admitted Core origin.
    public nonisolated func replacingTokens(_ tokens: any AccessTokenProvider, loopback: LoopbackPolicy) throws -> CoreRequester {
        try CoreRequester(coreApiOrigin: origin, loopback: loopback, tokens: tokens, protocolClass: protocolClass,
                          timeout: timeout)
    }

    /// Binds this requester in place to a scoped `AccessTokenProvider` (for example, an owner-generation
    /// bound wrapper) without replacing the `CoreRequester` instance identity.
    public nonisolated func bindTokens(_ scopedTokens: any AccessTokenProvider) {
        tokenBinding.set(scopedTokens)
    }

    private nonisolated var effectiveTokens: any AccessTokenProvider {
        tokenBinding.get() ?? tokens
    }

    /// Closes the requester for good, once its session is left. Every later `get(path:)` asks for no token
    /// and sends nothing (`.transport(.other)`). A request in flight stops at its next check: before the
    /// forced refresh, before each send and before a local session end. A request already sent is not
    /// cancelled; its answer comes back, but nothing more is sent or ended for it. Idempotent.
    public nonisolated func invalidate() { closed.close() }

    /// Whether `invalidate()` has run; an invalidated requester starts nothing more.
    public nonisolated var isInvalidated: Bool { closed.isClosed }

    /// `GET` of `path` on the Core origin, such as `/api/v1/me`.
    func get(path: String) async -> CoreReply {
        await get(path: path, query: [])
    }

    /// `GET` of `path` with a strictly validated Core pagination query (`cursor`, `limit`).
    func get(path: String, query: [(String, String)]) async -> CoreReply {
        await send(method: "GET", path: path, query: query, jsonBody: nil, idempotencyKey: nil)
    }

    /// Bounded JSON POST through the same origin, owner, refresh and response policy as GET.
    func post(path: String, jsonBody: Data, idempotencyKey: String? = nil) async -> CoreReply {
        guard jsonBody.count <= StrictJSON.byteLimit else { return .tooLarge }
        return await send(method: "POST", path: path, query: [], jsonBody: jsonBody, idempotencyKey: idempotencyKey)
    }

    /// Bounded JSON PUT through the same origin, owner, refresh and response policy as GET.
    func put(path: String, jsonBody: Data) async -> CoreReply {
        guard jsonBody.count <= StrictJSON.byteLimit else { return .tooLarge }
        return await send(method: "PUT", path: path, query: [], jsonBody: jsonBody, idempotencyKey: nil)
    }

    /// Authorised DELETE on the Core origin without request body.
    func delete(path: String) async -> CoreReply {
        await send(method: "DELETE", path: path, query: [], jsonBody: nil, idempotencyKey: nil)
    }

    /// Authorised confidential relay request with explicit per-endpoint body cap (up to `787_456` B),
    /// strict pre-parse response cap (`524_288` B), and preserved relay headers + problem bodies.
    func sendConfidential(
        method: ConfidentialHTTPMethod,
        path: String,
        query: [(String, String)] = [],
        jsonBody: Data? = nil,
        maxRequestBytes: Int = confidentialRequestByteLimit,
        idempotencyKey: String? = nil
    ) async -> CoreConfidentialReply {
        guard maxRequestBytes >= 0, maxRequestBytes <= confidentialRequestByteLimit else { return .pathRefused }
        if let jsonBody, jsonBody.count > maxRequestBytes { return .tooLarge }
        guard Self.staysOnOrigin(path),
              Self.isConfidentialPath(path),
              let encodedQuery = Self.encodeAdmittedQuery(query, path: path),
              Self.admitsIdempotencyKey(idempotencyKey),
              let url = URL(string: origin + path + encodedQuery) else { return .pathRefused }
        guard !closed.isClosed else { return .transport(.other) }
        let tokenSource = effectiveTokens
        let first: AccessToken
        do { first = try await tokenSource.accessToken(forceRefresh: false) }
        catch { return Self.confidentialReply(error) }
        switch await attemptConfidential(
            url, method: method.rawValue, token: first.value, jsonBody: jsonBody, idempotencyKey: idempotencyKey
        ) {
        case let .done(reply): return reply
        case .unauthorized: break
        }
        guard !closed.isClosed else { return .transport(.other) }
        let second: AccessToken
        do { second = try await tokenSource.accessToken(forceRefresh: true) }
        catch { return Self.confidentialReply(error) }
        switch await attemptConfidential(
            url, method: method.rawValue, token: second.value, jsonBody: jsonBody, idempotencyKey: idempotencyKey
        ) {
        case let .done(reply): return reply
        case .unauthorized:
            switch await endSession(servedBy: second.session) {
            case .signedOut: return .signedOut
            case .signedOutNotWiped: return .signedOutNotWiped
            default: return .transport(.other)
            }
        }
    }

    private func send(
        method: String,
        path: String,
        query: [(String, String)],
        jsonBody: Data?,
        idempotencyKey: String?
    ) async -> CoreReply {
        guard Self.staysOnOrigin(path),
              let encodedQuery = Self.encodeAdmittedQuery(query, path: path),
              Self.admitsIdempotencyKey(idempotencyKey),
              let url = URL(string: origin + path + encodedQuery) else { return .pathRefused }
        guard !closed.isClosed else { return .transport(.other) }
        let tokenSource = effectiveTokens
        let first: AccessToken
        do { first = try await tokenSource.accessToken(forceRefresh: false) }
        catch { return Self.reply(error) }
        switch await attempt(url, method: method, token: first.value, jsonBody: jsonBody, idempotencyKey: idempotencyKey) {
        case let .done(reply): return reply
        case .unauthorized: break
        }
        // The refreshed grant may belong to a session that replaced this one: an invalidated requester asks
        // for nothing more.
        guard !closed.isClosed else { return .transport(.other) }
        let second: AccessToken
        do { second = try await tokenSource.accessToken(forceRefresh: true) }
        catch { return Self.reply(error) }
        switch await attempt(url, method: method, token: second.value, jsonBody: jsonBody, idempotencyKey: idempotencyKey) {
        case let .done(reply): return reply
        case .unauthorized: return await endSession(servedBy: second.session)
        }
    }

    /// Core refused a freshly refreshed token: the session that served it ends on this device. A request
    /// cancelled by then, or whose requester was invalidated, ends nothing: its caller has moved on (a
    /// sign-out, a new sign-in) and the answer belongs to a session that may already be gone. A late local
    /// end would otherwise wipe, without revoking, a session the member is signing out of.
    func endSession(servedBy session: UInt64) async -> CoreReply {
        guard !Task.isCancelled, !closed.isClosed else { return .transport(.other) }
        do throws(SessionNotWiped) { try await effectiveTokens.endSessionLocally(servedBy: session) }
        catch { return .signedOutNotWiped }
        return .signedOut
    }

    /// A path is `/` and one or more segments of unreserved characters (RFC 3986: letters, digits, `-`,
    /// `.`, `_`, `~`), with no empty, `.` or `..` segment. Everything else is refused: an absolute URL or
    /// a path without its leading `/` (which would extend the host), `//host`, dot segments, and `@`, `\`,
    /// `:`, `%` (every encoded variant), `?`, `#`, spaces and non-ASCII. A query, when a Core call needs
    /// one, is added here with its own rule.
    static func staysOnOrigin(_ path: String) -> Bool {
        let bytes = Array(path.utf8)
        guard bytes.first == UInt8(ascii: "/") else { return false }
        for segment in bytes.dropFirst().split(separator: UInt8(ascii: "/"), omittingEmptySubsequences: false) {
            guard !segment.isEmpty else { return false }
            guard !segment.elementsEqual(".".utf8), !segment.elementsEqual("..".utf8) else { return false }
            guard segment.allSatisfy(isUnreserved) else { return false }
        }
        return true
    }

    private static func isUnreserved(_ byte: UInt8) -> Bool {
        switch byte {
        case UInt8(ascii: "a")...UInt8(ascii: "z"), UInt8(ascii: "A")...UInt8(ascii: "Z"),
             UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "-"), UInt8(ascii: "."), UInt8(ascii: "_"),
             UInt8(ascii: "~"):
            true
        default: false
        }
    }

    static func encodeAdmittedQuery(_ query: [(String, String)], path: String? = nil) -> String? {
        guard !query.isEmpty else { return "" }
        let isConfidential = path.map(isConfidentialPath) == true
        let isEnvelopes = isConfidentialEnvelopesPath(path)
        let isDiscovery = isConfidentialDiscoveryPath(path)
        if path == "/api/v1/proximity/nearby", query.contains(where: { !["workspace_id", "event_scope"].contains($0.0) }) { return nil }
        if isConfidential {
            if isEnvelopes {
                guard query.allSatisfy({ ["deviceId", "after"].contains($0.0) }) else { return nil }
            } else if isDiscovery {
                guard query.allSatisfy({ $0.0 == "deviceId" }) else { return nil }
            } else {
                // No other confidential route admits query parameters.
                return nil
            }
        }
        var seen: Set<String> = []
        var parts: [String] = []
        parts.reserveCapacity(query.count)
        for (name, value) in query {
            guard seen.insert(name).inserted else { return nil }
            switch name {
            case "workspace_id":
                guard path == "/api/v1/proximity/nearby", TrustPolicy.canonicalNonNilUUID(value) else { return nil }
                parts.append(name + "=" + value)
            case "event_scope":
                guard path == "/api/v1/proximity/nearby", (1...32).contains(value.utf8.count),
                      value.utf8.first.map({ (97...122).contains($0) || (48...57).contains($0) }) == true,
                      value.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 95 || $0 == 45 }) else { return nil }
                parts.append(name + "=" + value)
            case "deviceId":
                guard isEnvelopes || isDiscovery, TrustPolicy.canonicalNonNilUUID(value) else { return nil }
                parts.append("deviceId=" + value)
            case "after":
                guard isEnvelopes, isPlainSafeDecimal(value) else { return nil }
                parts.append("after=" + value)
            case "cursor":
                guard !isConfidential else { return nil }
                let bytes = Array(value.utf8)
                guard (1...512).contains(bytes.count) else { return nil }
                var encoded = ""
                encoded.reserveCapacity(bytes.count + 8)
                for byte in bytes {
                    if isUnreserved(byte) {
                        encoded.append(Character(UnicodeScalar(byte)))
                    } else if byte == UInt8(ascii: ":") {
                        encoded.append("%3A")
                    } else {
                        return nil
                    }
                }
                parts.append("cursor=" + encoded)
            case "limit":
                guard !isConfidential else { return nil }
                let bytes = Array(value.utf8)
                guard !bytes.isEmpty,
                      bytes.first != UInt8(ascii: "0"),
                      bytes.allSatisfy({ (UInt8(ascii: "0")...UInt8(ascii: "9")).contains($0) }),
                      let parsed = Int(value),
                      (1...200).contains(parsed) else {
                    return nil
                }
                parts.append("limit=" + value)
            default:
                return nil
            }
        }
        return "?" + parts.joined(separator: "&")
    }

    static func isConfidentialPath(_ path: String) -> Bool {
        let segments = path.split(separator: "/", omittingEmptySubsequences: false)
        guard segments.count >= 7,
              segments[0].isEmpty,
              segments[1] == "api",
              segments[2] == "v1",
              segments[3] == "organisations",
              TrustPolicy.canonicalNonNilUUID(String(segments[4])),
              segments[5] == "confidential",
              !segments[6].isEmpty else { return false }
        return true
    }

    static func isConfidentialEnvelopesPath(_ path: String?) -> Bool {
        guard let path else { return false }
        let segments = path.split(separator: "/", omittingEmptySubsequences: false)
        return segments.count == 9
            && segments[0].isEmpty
            && segments[1] == "api"
            && segments[2] == "v1"
            && segments[3] == "organisations"
            && TrustPolicy.canonicalNonNilUUID(String(segments[4]))
            && segments[5] == "confidential"
            && segments[6] == "rooms"
            && TrustPolicy.canonicalNonNilUUID(String(segments[7]))
            && segments[8] == "envelopes"
    }

    static func isConfidentialDiscoveryPath(_ path: String?) -> Bool {
        guard let path else { return false }
        let segments = path.split(separator: "/", omittingEmptySubsequences: false)
        return segments.count == 9
            && segments[0].isEmpty
            && segments[1] == "api"
            && segments[2] == "v1"
            && segments[3] == "organisations"
            && TrustPolicy.canonicalNonNilUUID(String(segments[4]))
            && segments[5] == "confidential"
            && segments[6] == "rooms"
            && TrustPolicy.canonicalNonNilUUID(String(segments[7]))
            && segments[8] == "discovery"
    }

    static func isPlainSafeDecimal(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard !bytes.isEmpty else { return false }
        if bytes.count == 1 { return bytes[0] >= UInt8(ascii: "0") && bytes[0] <= UInt8(ascii: "9") }
        guard bytes[0] >= UInt8(ascii: "1") && bytes[0] <= UInt8(ascii: "9"),
              bytes.allSatisfy({ $0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9") }),
              let parsed = UInt64(value),
              parsed <= confidentialMaxSafeInteger else { return false }
        return true
    }

    static func admitsIdempotencyKey(_ idempotencyKey: String?) -> Bool {
        guard let idempotencyKey else { return true }
        return TrustPolicy.canonicalNonNilUUID(idempotencyKey)
    }

    private static func reply(_ failure: AccessTokenFailure) -> CoreReply {
        switch failure {
        case .signedOut: .signedOut
        case .signedOutNotWiped: .signedOutNotWiped
        case .unavailable: .identityUnavailable
        }
    }

    private static func confidentialReply(_ failure: AccessTokenFailure) -> CoreConfidentialReply {
        switch failure {
        case .signedOut: .signedOut
        case .signedOutNotWiped: .signedOutNotWiped
        case .unavailable: .identityUnavailable
        }
    }

    private enum Attempt { case done(CoreReply), unauthorized }
    private enum ConfidentialAttempt { case done(CoreConfidentialReply), unauthorized }

    private func buildRequest(
        _ url: URL,
        method: String,
        token: String,
        jsonBody: Data?,
        idempotencyKey: String?
    ) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        if let jsonBody {
            request.httpBody = jsonBody
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        if let idempotencyKey {
            request.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
        }
        request.httpShouldHandleCookies = false
        request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        request.setValue("application/json, application/problem+json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        return request
    }

    private func attempt(
        _ url: URL,
        method: String,
        token: String,
        jsonBody: Data?,
        idempotencyKey: String?
    ) async -> Attempt {
        // Checked again here: the requester may have been invalidated while the token was fetched.
        guard !Task.isCancelled, !closed.isClosed else { return .done(.transport(.other)) }
        let request = buildRequest(url, method: method, token: token, jsonBody: jsonBody, idempotencyKey: idempotencyKey)
        let result = await BearerTransport(
            protocolClass: protocolClass, timeout: timeout, byteLimit: coreResponseByteLimit, observeBody: observeBody
        ).perform(request)
        switch result {
        case let .failure(reason): return .done(.transport(reason))
        case .redirected: return .done(.redirected)
        case .tooLarge: return .done(.tooLarge)
        case let .response(status, body, _):
            switch status {
            case 401: return .unauthorized
            case 403: return .done(.forbidden)
            default: return .done(.answered(status: status, body: body))
            }
        }
    }

    private func attemptConfidential(
        _ url: URL,
        method: String,
        token: String,
        jsonBody: Data?,
        idempotencyKey: String?
    ) async -> ConfidentialAttempt {
        guard !Task.isCancelled, !closed.isClosed else { return .done(.transport(.other)) }
        let request = buildRequest(url, method: method, token: token, jsonBody: jsonBody, idempotencyKey: idempotencyKey)
        let result = await BearerTransport(
            protocolClass: protocolClass, timeout: timeout, byteLimit: confidentialResponseByteLimit, observeBody: observeBody
        ).perform(request)
        switch result {
        case let .failure(reason): return .done(.transport(reason))
        case .redirected: return .done(.redirected)
        case .tooLarge: return .done(.tooLarge)
        case let .response(status, body, headers):
            if status == 401 { return .unauthorized }
            return .done(.answered(status: status, body: body, headers: headers))
        }
    }
}

/// One request on its own ephemeral session: no cookies, cache or credential storage, and no redirect is
/// ever followed, so a bearer token cannot be forwarded to another origin.
private final class BearerTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    enum Result: Sendable {
        case response(status: Int, body: Data, headers: CoreConfidentialHeaders)
        case redirected
        case tooLarge
        case failure(TransportFailure)
    }
    private typealias Sink = @Sendable (CoreBodyObservation) -> Void
    private struct Delivery { let sink: Sink?; let event: CoreBodyObservation }
    private struct Finish {
        let continuation: CheckedContinuation<Result, Never>
        let result: Result
        let task: URLSessionDataTask?
        let session: URLSession?
        let event: Delivery
    }
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let byteLimit: Int
    private let lock = NSLock()
    private var observeBody: Sink?
    private let attempt = UUID()
    private var sequence = 0
    private var body = Data()
    private var status: Int?
    private var headers = CoreConfidentialHeaders()
    private var expectedURL: URL?
    private var task: URLSessionDataTask?
    private var session: URLSession?
    private var continuation: CheckedContinuation<Result, Never>?
    private var selected = false
    private var cancelled = false

    init(protocolClass: URLProtocol.Type?, timeout: TimeInterval,
         byteLimit: Int = coreResponseByteLimit,
         observeBody: (@Sendable (CoreBodyObservation) -> Void)?) {
        self.protocolClass = protocolClass
        self.timeout = timeout
        self.byteLimit = byteLimit
        self.observeBody = observeBody
    }

    /// Called only while the body/terminal state lock is held. Delivery always happens outside it.
    private func eventLocked(_ phase: CoreBodyObservation.Phase, incoming: Int = 0) -> Delivery {
        sequence += 1
        return Delivery(sink: observeBody, event: CoreBodyObservation(attempt: attempt, sequence: sequence,
            phase: phase, retained: body.count, incoming: incoming))
    }
    private func emit(_ value: Delivery?) { if let value { value.sink?(value.event) } }

    private func selectLocked(_ result: Result) -> Finish? {
        guard !selected, let continuation else { return nil }
        selected = true
        let finish = Finish(continuation: continuation, result: result, task: task, session: session,
                            event: eventLocked(.terminal))
        self.continuation = nil; task = nil; session = nil; expectedURL = nil; status = nil
        body = Data()
        return finish
    }
    private func finish(_ value: Finish?) {
        guard let value else { return }
        emit(value.event)
        value.task?.cancel()
        value.session?.invalidateAndCancel()
        value.continuation.resume(returning: value.result)
    }
    private func cancel() {
        let value = lock.withLock { cancelled = true; return selectLocked(.failure(.other)) }
        finish(value)
    }

    func perform(_ request: URLRequest) async -> Result {
        let settings = URLSessionConfiguration.ephemeral
        settings.urlCache = nil
        settings.httpCookieStorage = nil
        settings.urlCredentialStorage = nil
        settings.httpShouldSetCookies = false
        settings.requestCachePolicy = .reloadIgnoringLocalCacheData
        settings.timeoutIntervalForRequest = timeout
        settings.timeoutIntervalForResource = timeout
        if let protocolClass { settings.protocolClasses = [protocolClass] }
        let session = URLSession(configuration: settings, delegate: self, delegateQueue: nil)
        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let task = session.dataTask(with: request)
                let value = lock.withLock {
                    self.session = session; self.task = task; self.continuation = continuation
                    expectedURL = request.url
                    return cancelled ? selectLocked(.failure(.other)) : nil
                }
                if let value { finish(value) } else { task.resume() }
            }
        } onCancel: { self.cancel() }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        let action: (Delivery?, Finish?, Bool) = lock.withLock {
            guard !selected else { return (nil, nil, false) }
            guard let response = response as? HTTPURLResponse,
                  response.url?.absoluteString == expectedURL?.absoluteString else {
                return (nil, selectLocked(.redirected), false)
            }
            guard response.expectedContentLength <= Int64(byteLimit) else {
                let observation = eventLocked(.headerRejected)
                return (observation, selectLocked(.tooLarge), false)
            }
            status = response.statusCode
            headers = CoreConfidentialHeaders(from: response)
            return (eventLocked(.headerAccepted), nil, true)
        }
        emit(action.0)
        completionHandler(action.2 ? .allow : .cancel)
        finish(action.1)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let action: (Delivery?, Finish?) = lock.withLock {
            guard !selected else { return (nil, nil) }
            guard data.count <= byteLimit - body.count else {
                let observation = eventLocked(.overflow, incoming: data.count)
                return (observation, selectLocked(.tooLarge))
            }
            body.append(data)
            return (eventLocked(.retained, incoming: data.count), nil)
        }
        emit(action.0)
        finish(action.1)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let value = lock.withLock {
            if let error { return selectLocked(.failure(Self.reason(error))) }
            guard let status else { return selectLocked(.redirected) }
            return selectLocked(.response(status: status, body: body, headers: headers))
        }
        finish(value)
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        let observation = lock.withLock { let event = eventLocked(.sessionDrained); observeBody = nil; return event }
        emit(observation)
    }

    private static func reason(_ error: Error) -> TransportFailure {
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

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        let value = lock.withLock { selectLocked(.redirected) }
        completionHandler(nil)
        finish(value)
    }
}

/// Set once, read from any thread.
private final class ClosedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var isClosed: Bool { lock.withLock { value } }
    func close() { lock.withLock { value = true } }
}

private final class TokenBindingBox: @unchecked Sendable {
    private let lock = NSLock()
    private var scoped: (any AccessTokenProvider)?
    func get() -> (any AccessTokenProvider)? { lock.withLock { scoped } }
    func set(_ value: any AccessTokenProvider) { lock.withLock { scoped = value } }
}
