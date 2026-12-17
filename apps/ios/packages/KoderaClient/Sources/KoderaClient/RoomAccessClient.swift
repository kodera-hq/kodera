import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import KoderaDomain

/// Typed failure returned by the room-access token endpoint (`/_kodera/rooms/token`).
public enum RoomAccessProblem: Error, Equatable, Sendable {
    /// Request or response shape violated the room-access contract.
    case malformed
    /// The Matrix access token was rejected (and remained rejected after at most one refresh).
    case unauthenticated
    /// The member is not allowed to join this audio channel (membership, archived, or non-audio).
    case forbidden
    /// Too many token requests; optional retry delay in seconds.
    case rateLimited(retryAfterSeconds: Int?)
    /// Room-access or media service is currently unavailable.
    case unavailable
    /// Network failure, timeout, or refused redirect.
    case network
    /// Fail-closed D-G5 / R2 guard: confidential/E2EE voice is not supported in Voice V1.
    case confidentialVoiceUnavailable
}

/// Outcome of a single Matrix access-token refresh attempt triggered by a 401 from room-access.
public enum RoomAccessRenewalOutcome: Equatable, Sendable {
    case renewed(String)
    case unauthenticated
    case unavailable
    case network
}

/// Short-lived media grant returned by `/_kodera/rooms/token`.
///
/// The media JWT is a bearer secret: it is never persisted and is redacted from every string
/// representation and mirror reflection.
public struct RoomGrant: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let url: URL
    public let token: String
    public let listenOnly: Bool
    public let e2eeRequired: Bool
    public let roomId: String?

    public init(
        url: URL,
        token: String,
        listenOnly: Bool,
        e2eeRequired: Bool = false,
        roomId: String? = nil
    ) {
        self.url = url
        self.token = token
        self.listenOnly = listenOnly
        self.e2eeRequired = e2eeRequired
        self.roomId = roomId
    }

    public var description: String {
        "RoomGrant(url: \(url.absoluteString), token: <redacted>, listenOnly: \(listenOnly), e2eeRequired: \(e2eeRequired), roomId: \(roomId ?? "nil"))"
    }

    public var debugDescription: String { description }

    public var customMirror: Mirror {
        Mirror(
            self,
            children: [
                ("url", url.absoluteString as Any),
                ("token", "<redacted>" as Any),
                ("listenOnly", listenOnly as Any),
                ("e2eeRequired", e2eeRequired as Any),
                ("roomId", (roomId ?? "nil") as Any),
            ] as [(label: String?, value: Any)],
            displayStyle: .struct
        )
    }
}

/// Dependency-free client for `POST {homeserverOrigin}/_kodera/rooms/token`.
///
/// Mirrors the web reference client (`apps/web/src/features/espace/audio/roomAccess.ts`) and enforces:
/// - No HTTP redirects and no HTTP caching (`reloadIgnoringLocalCacheData`).
/// - Printable ASCII Matrix bearer token (`0x21...0x7E`, `<= 2048` bytes) and bounded `!` room ID (`<= 255` bytes).
/// - Strict LiveKit URL validation (`wss:` on or under `server_name`, no explicit port/userinfo/fragment/query, `/` or empty path; `ws:` loopback only in `DEBUG`).
/// - Mandatory D-G5 / R2 fail-closed refusal when `e2ee_required == true`.
/// - At most one Matrix token renewal and retry on `401`.
public struct RoomAccessClient: Sendable {
    public static let tokenPath = "/_kodera/rooms/token"
    public static let maxAccessTokenBytes = 2048
    public static let maxRoomIdBytes = 255
    public static let maxResponseBytes = StrictJSON.byteLimit

    private let loopback: LoopbackPolicy
    private let timeout: TimeInterval
    private let protocolClass: URLProtocol.Type?
    private let fence: SessionFence?

    public init(
        loopback: LoopbackPolicy = .refuse,
        timeout: TimeInterval = 15,
        protocolClass: URLProtocol.Type? = nil,
        fence: SessionFence? = nil
    ) {
        self.loopback = loopback
        self.timeout = timeout
        self.protocolClass = protocolClass
        self.fence = fence
    }

    /// Requests a single short-lived room grant using `accessToken`.
    public func requestRoomToken(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        serverName: String
    ) async throws(RoomAccessProblem) -> RoomGrant {
        if let fence, fence.isInvalidated { throw .unauthenticated }

        let normalizedOrigin = try Self.validatedOrigin(homeserverOrigin, loopback: loopback)
        let validatedServer = try Self.validatedServerName(serverName)
        try Self.validateAccessToken(accessToken)
        try Self.validateRoomId(roomId)

        guard let endpointURL = URL(string: normalizedOrigin + Self.tokenPath),
              let body = try? JSONSerialization.data(withJSONObject: ["room_id": roomId]) else {
            throw .malformed
        }

        let transport = RoomAccessHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: Self.maxResponseBytes,
            fence: fence
        )
        let reply = await transport.post(url: endpointURL, bearerToken: accessToken, body: body)

        switch reply {
        case .redirected, .networkFailure:
            throw .network
        case .tooLarge:
            throw .malformed
        case let .response(status, headers, data):
            switch status {
            case 200:
                return try Self.parseGrant(
                    data: data,
                    serverName: validatedServer,
                    loopback: loopback,
                    roomId: roomId
                )
            case 400:
                throw .malformed
            case 401:
                throw .unauthenticated
            case 403:
                throw .forbidden
            case 429:
                let retryAfter = Self.parseRetryAfterSeconds(data: data, headers: headers)
                throw .rateLimited(retryAfterSeconds: retryAfter)
            default:
                throw .unavailable
            }
        }
    }

    /// Requests a room grant and, on `401`, performs at most one Matrix token renewal + retry.
    public func fetchRoomGrant(
        homeserverOrigin: String,
        roomId: String,
        serverName: String,
        currentToken: @Sendable () async -> String?,
        renewToken: @Sendable (String) async -> RoomAccessRenewalOutcome
    ) async throws(RoomAccessProblem) -> RoomGrant {
        guard let initialToken = await currentToken(), !initialToken.isEmpty else {
            throw .unauthenticated
        }
        do throws(RoomAccessProblem) {
            return try await requestRoomToken(
                homeserverOrigin: homeserverOrigin,
                accessToken: initialToken,
                roomId: roomId,
                serverName: serverName
            )
        } catch {
            guard error == .unauthenticated else { throw error }
        }

        let renewal = await renewToken(initialToken)
        let nextToken: String
        switch renewal {
        case let .renewed(refreshed):
            nextToken = refreshed
        case .unauthenticated:
            throw .unauthenticated
        case .unavailable:
            throw .unavailable
        case .network:
            throw .network
        }

        return try await requestRoomToken(
            homeserverOrigin: homeserverOrigin,
            accessToken: nextToken,
            roomId: roomId,
            serverName: serverName
        )
    }

    // MARK: - Validation & Parsing

    public static func validateAccessToken(_ token: String) throws(RoomAccessProblem) {
        let utf8 = token.utf8
        guard !utf8.isEmpty,
              utf8.count <= maxAccessTokenBytes,
              utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw .malformed
        }
    }

    public static func validateRoomId(_ roomId: String) throws(RoomAccessProblem) {
        let utf8 = roomId.utf8
        guard roomId.hasPrefix("!"),
              utf8.count >= 2,
              utf8.count <= maxRoomIdBytes,
              !roomId.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }),
              !roomId.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) }) else {
            throw .malformed
        }
    }

    public static func validatedMediaURL(
        _ rawURL: String,
        serverName: String,
        loopback: LoopbackPolicy = .refuse
    ) throws(RoomAccessProblem) -> URL {
        let normalizedServer = try validatedServerName(serverName)
        guard !rawURL.isEmpty,
              rawURL.utf8.count <= 2048,
              let components = URLComponents(string: rawURL),
              let scheme = components.scheme?.lowercased(),
              let rawHost = components.host, !rawHost.isEmpty,
              components.user == nil,
              components.password == nil,
              components.fragment == nil,
              components.query == nil,
              components.port == nil,
              components.path.isEmpty || components.path == "/" else {
            throw .malformed
        }

        let host = rawHost.lowercased()
        guard !host.hasPrefix("."), !host.hasSuffix("."), !host.contains("..") else {
            throw .malformed
        }

        if scheme == "wss" {
            guard isHostWithinServerName(host, serverName: normalizedServer),
                  let url = components.url else {
                throw .malformed
            }
            return url
        }

        #if DEBUG
        if scheme == "ws", loopback == .admitForDevelopment, isLoopbackHost(host), let url = components.url {
            return url
        }
        #endif

        throw .malformed
    }

    private static func validatedOrigin(
        _ origin: String,
        loopback: LoopbackPolicy
    ) throws(RoomAccessProblem) -> String {
        do {
            try IssuerAdmission.validateOrigin(origin, loopback: loopback)
        } catch {
            throw .malformed
        }
        var trimmed = origin
        while trimmed.hasSuffix("/") { trimmed.removeLast() }
        return trimmed
    }

    private static func validatedServerName(_ serverName: String) throws(RoomAccessProblem) -> String {
        guard let validated = try? MatrixServerName(serverName) else {
            throw .malformed
        }
        return validated.rawValue.lowercased()
    }

    private static func isHostWithinServerName(_ host: String, serverName: String) -> Bool {
        // Strip optional port from serverName if present (Matrix server_name may contain :port).
        let serverHost = serverName.split(separator: ":", maxSplits: 1).first.map(String.init) ?? serverName
        guard !serverHost.isEmpty else { return false }
        return host == serverHost || host.hasSuffix("." + serverHost)
    }

    #if DEBUG
    private static func isLoopbackHost(_ host: String) -> Bool {
        host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }
    #endif

    private static func parseGrant(
        data: Data,
        serverName: String,
        loopback: LoopbackPolicy,
        roomId: String
    ) throws(RoomAccessProblem) -> RoomGrant {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: maxResponseBytes),
              let object = parsed.object else {
            throw .malformed
        }

        let e2eeRequired: Bool
        if let rawE2ee = object["e2ee_required"] {
            guard case let .boolean(flag) = rawE2ee else { throw .malformed }
            e2eeRequired = flag
        } else {
            e2eeRequired = false
        }

        // Mandatory D-G5 / R2 fail-closed guard: never connect if server mandates E2EE in Voice V1.
        if e2eeRequired {
            throw .confidentialVoiceUnavailable
        }

        guard let rawURL = object["url"]?.string,
              let token = object["token"]?.string,
              !token.isEmpty,
              token.utf8.count <= 8192,
              case let .boolean(listenOnly)? = object["listen_only"] else {
            throw .malformed
        }

        let url = try validatedMediaURL(rawURL, serverName: serverName, loopback: loopback)
        return RoomGrant(url: url, token: token, listenOnly: listenOnly, e2eeRequired: false, roomId: roomId)
    }

    private static func parseRetryAfterSeconds(data: Data, headers: [String: String]) -> Int? {
        if !data.isEmpty,
           let parsed = try? StrictJSON.parse(data, byteLimit: maxResponseBytes),
           let object = parsed.object,
           let raw = object["retry_after_s"] {
            if let integer = raw.integer, integer >= 0, integer <= 86_400 {
                return Int(integer)
            }
            if case let .number(numText) = raw, let doubleVal = Double(numText), doubleVal.isFinite, doubleVal >= 0 {
                return Int(ceil(min(doubleVal, 86_400)))
            }
        }
        for (key, value) in headers where key.casefoldEquals("retry-after") {
            let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
            if let seconds = Int(trimmed), seconds >= 0 {
                return min(seconds, 86_400)
            }
        }
        return nil
    }
}

private extension String {
    func casefoldEquals(_ other: String) -> Bool {
        lowercased() == other.lowercased()
    }
}

/// Ephemeral, redirect-refusing, cache-disabled, byte-bounded HTTP transport for `/_kodera/rooms/token`.
private final class RoomAccessHTTPTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    enum Reply: Sendable {
        case response(status: Int, headers: [String: String], body: Data)
        case redirected
        case tooLarge
        case networkFailure
    }

    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let maxResponseBytes: Int
    private let fence: SessionFence?
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Reply, Never>?
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var fenceToken: UUID?
    private var statusCode: Int?
    private var headers: [String: String] = [:]
    private var body = Data()
    private var finished = false

    init(
        protocolClass: URLProtocol.Type?,
        timeout: TimeInterval,
        maxResponseBytes: Int,
        fence: SessionFence?
    ) {
        self.protocolClass = protocolClass
        self.timeout = timeout
        self.maxResponseBytes = maxResponseBytes
        self.fence = fence
    }

    func post(url: URL, bearerToken: String, body payload: Data) async -> Reply {
        if let fence, fence.isInvalidated { return .networkFailure }

        let config = URLSessionConfiguration.ephemeral
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = timeout
        if let protocolClass {
            config.protocolClasses = [protocolClass]
        }

        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = "POST"
        request.httpBody = payload
        request.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        request.setValue(String(payload.count), forHTTPHeaderField: "Content-Length")

        return await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Reply, Never>) in
                let delegateQueue = OperationQueue()
                delegateQueue.maxConcurrentOperationCount = 1
                let urlSession = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
                let dataTask = urlSession.dataTask(with: request)
                let shouldStart: Bool = lock.withLock {
                    if finished { return false }
                    self.continuation = continuation
                    self.session = urlSession
                    self.task = dataTask
                    return true
                }
                guard shouldStart else {
                    urlSession.invalidateAndCancel()
                    continuation.resume(returning: .networkFailure)
                    return
                }
                if let fence {
                    let token = fence.registerCancellation { [weak self] in
                        self?.complete(.networkFailure)
                    }
                    lock.withLock { self.fenceToken = token }
                }
                dataTask.resume()
            }
        } onCancel: {
            self.complete(.networkFailure)
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        completionHandler(nil)
        complete(.redirected)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            complete(.networkFailure)
            return
        }
        if http.expectedContentLength > Int64(maxResponseBytes) {
            completionHandler(.cancel)
            complete(.tooLarge)
            return
        }
        var normalizedHeaders: [String: String] = [:]
        for (key, value) in http.allHeaderFields {
            if let k = key as? String, let v = value as? String {
                normalizedHeaders[k] = v
            }
        }
        lock.withLock {
            statusCode = http.statusCode
            headers = normalizedHeaders
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let exceeded: Bool = lock.withLock {
            if finished { return false }
            if body.count + data.count > maxResponseBytes {
                return true
            }
            body.append(data)
            return false
        }
        if exceeded {
            complete(.tooLarge)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
        if error != nil {
            complete(.networkFailure)
            return
        }
        let snapshot: (Int?, [String: String], Data) = lock.withLock {
            (statusCode, headers, body)
        }
        guard let code = snapshot.0 else {
            complete(.networkFailure)
            return
        }
        complete(.response(status: code, headers: snapshot.1, body: snapshot.2))
    }

    private func complete(_ reply: Reply) {
        let state: (CheckedContinuation<Reply, Never>?, URLSessionDataTask?, URLSession?, UUID?) = lock.withLock {
            if finished { return (nil, nil, nil, nil) }
            finished = true
            let c = continuation
            let t = task
            let s = session
            let ft = fenceToken
            continuation = nil
            task = nil
            session = nil
            fenceToken = nil
            return (c, t, s, ft)
        }
        if let ft = state.3 {
            fence?.unregisterCancellation(ft)
        }
        state.1?.cancel()
        state.2?.invalidateAndCancel()
        state.0?.resume(returning: reply)
    }
}
