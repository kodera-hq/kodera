import Foundation
import KoderaDomainCore
#if canImport(UserNotifications)
import UserNotifications
#endif

public enum NotificationRenderCopy {
    public static let genericMessageKey = "push.new_message"
    public static let confidentialMessageKey = "push.new_confidential_message"

    public static func fallbackText(for key: String) -> String {
        switch key {
        case confidentialMessageKey: "New confidential message"
        default: "New message"
        }
    }
}

/// Output produced by the Notification Service Extension handler.
/// Carries only localized generic copy keys and sanitized opaque routing IDs — zero plaintext.
public struct NotificationResolutionResult: Equatable, Sendable {
    public let bodyKey: String
    public let badge: Int?
    public let routingUserInfo: [String: String]
    public let isConfidential: Bool
    public let performedNetworkLookup: Bool

    public init(
        bodyKey: String,
        badge: Int?,
        routingUserInfo: [String: String],
        isConfidential: Bool,
        performedNetworkLookup: Bool
    ) {
        self.bodyKey = bodyKey
        self.badge = badge
        self.routingUserInfo = routingUserInfo
        self.isConfidential = isConfidential
        self.performedNetworkLookup = performedNetworkLookup
    }

    #if canImport(UserNotifications)
    public func apply(to content: UNMutableNotificationContent) {
        content.title = ""
        content.subtitle = ""
        content.body = NSString.localizedUserNotificationString(forKey: bodyKey, arguments: nil)
        content.attachments = []
        content.userInfo = routingUserInfo
        if let badge {
            content.badge = NSNumber(value: badge)
        }
    }
    #endif
}

/// Minimal Matrix event classification returned by the ephemeral NSE client.
public enum NotificationEventClassification: Equatable, Sendable {
    case encrypted
    case ordinary
    case unavailable
}

/// Injectable minimal event classifier for the NSE.
public protocol NotificationEventClassifier: Sendable {
    func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String
    ) async -> NotificationEventClassification
}

/// Minimal `URLSessionConfiguration.ephemeral` NSE HTTP client.
///
/// Security bounds:
/// - Ephemeral session: zero cookies, zero cache, zero credential storage, zero proxies
/// - No HTTP redirects followed
/// - Hard `64 KiB` response cap enforced on headers and streaming chunks
/// - Strict origin validation via `IssuerAdmission.validateOrigin`
/// - Bounded `<= 10s` timeout leaving ample margin inside Apple's 30s NSE window
/// - Extracts ONLY event `type` (`"m.room.encrypted"` / `"m.room.encryption"`) — never message plaintext or sender
public final class EphemeralNotificationEventClassifier: NSObject, NotificationEventClassifier, URLSessionDataDelegate, @unchecked Sendable {
    public static let responseByteLimit = 64 * 1024
    public static let requestTimeoutSeconds: TimeInterval = 8
    public static let resourceTimeoutSeconds: TimeInterval = 10

    private let loopback: LoopbackPolicy
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval

    public init(
        loopback: LoopbackPolicy = .refuse,
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = EphemeralNotificationEventClassifier.resourceTimeoutSeconds
    ) {
        self.loopback = loopback
        self.protocolClass = protocolClass
        self.timeout = min(max(timeout, 1), Self.resourceTimeoutSeconds)
    }

    public static func makeSessionConfiguration(
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = resourceTimeoutSeconds
    ) -> URLSessionConfiguration {
        let clamped = min(max(timeout, 1), resourceTimeoutSeconds)
        let config = URLSessionConfiguration.ephemeral
        config.connectionProxyDictionary = [:]
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = min(clamped, requestTimeoutSeconds)
        config.timeoutIntervalForResource = clamped
        if let protocolClass {
            config.protocolClasses = [protocolClass]
        }
        return config
    }

    public func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String
    ) async -> NotificationEventClassification {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              !accessToken.isEmpty, accessToken.utf8.count <= 4096, NotificationSessionRecord.isVisibleASCII(accessToken),
              Dec3ApnsPayloadParser.validRoomId(roomId),
              Dec3ApnsPayloadParser.validEventId(eventId),
              let encodedRoom = Self.percentEncodePathSegment(roomId),
              let encodedEvent = Self.percentEncodePathSegment(eventId) else {
            return .unavailable
        }
        let eventURLString = "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/event/\(encodedEvent)"
        guard eventURLString.hasPrefix(homeserverOrigin + "/_matrix/client/v3/rooms/"),
              let eventURL = URL(string: eventURLString) else {
            return .unavailable
        }

        let eventFetch = await BoundedEphemeralGet(
            url: eventURL,
            bearer: accessToken,
            protocolClass: protocolClass,
            timeout: timeout
        ).run()

        guard case let .ok(data) = eventFetch,
              let json = try? JSONSerialization.jsonObject(with: data, options: []) as? [String: Any],
              let eventType = json["type"] as? String else {
            return .unavailable
        }
        if eventType == "m.room.encrypted" || eventType == "m.room.encryption" {
            return .encrypted
        }

        // Also check room encryption state so an ordinary-typed event in an encrypted room still fails closed to confidential copy.
        let encURLString = "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/state/m.room.encryption"
        if encURLString.hasPrefix(homeserverOrigin + "/_matrix/client/v3/rooms/"),
           let encURL = URL(string: encURLString) {
            let stateFetch = await BoundedEphemeralGet(
                url: encURL,
                bearer: accessToken,
                protocolClass: protocolClass,
                timeout: min(timeout, 4)
            ).run()
            if case let .ok(stateData) = stateFetch,
               let stateJson = try? JSONSerialization.jsonObject(with: stateData, options: []) as? [String: Any],
               let algorithm = stateJson["algorithm"] as? String, !algorithm.isEmpty {
                return .encrypted
            }
        }
        return .ordinary
    }

    private static func percentEncodePathSegment(_ value: String) -> String? {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        return value.addingPercentEncoding(withAllowedCharacters: allowed)
    }
}

private final class BoundedEphemeralGet: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    enum Outcome: Sendable {
        case ok(Data)
        case failed
    }

    private let url: URL
    private let bearer: String
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Outcome, Never>?
    private var session: URLSession?
    private var status: Int?
    private var body = Data()
    private var finished = false

    init(url: URL, bearer: String, protocolClass: URLProtocol.Type?, timeout: TimeInterval) {
        self.url = url
        self.bearer = bearer
        self.protocolClass = protocolClass
        self.timeout = timeout
    }

    func run() async -> Outcome {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = "GET"
        request.httpShouldHandleCookies = false
        request.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")

        let urlSession = URLSession(
            configuration: EphemeralNotificationEventClassifier.makeSessionConfiguration(
                protocolClass: protocolClass,
                timeout: timeout
            ),
            delegate: self,
            delegateQueue: nil
        )
        return await withTaskCancellationHandler {
            await withCheckedContinuation { cont in
                let shouldStart = lock.withLock { () -> Bool in
                    guard !finished else { return false }
                    self.continuation = cont
                    self.session = urlSession
                    return true
                }
                if shouldStart {
                    urlSession.dataTask(with: request).resume()
                } else {
                    urlSession.invalidateAndCancel()
                    cont.resume(returning: .failed)
                }
            }
        } onCancel: {
            self.finish(.failed)
        }
    }

    private func finish(_ outcome: Outcome) {
        let (cont, sess): (CheckedContinuation<Outcome, Never>?, URLSession?) = lock.withLock {
            guard !finished else { return (nil, nil) }
            finished = true
            defer {
                continuation = nil
                session = nil
            }
            return (continuation, session)
        }
        sess?.invalidateAndCancel()
        cont?.resume(returning: outcome)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        completionHandler(nil)
        finish(.failed)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse,
              http.url?.absoluteString == url.absoluteString,
              http.statusCode == 200,
              http.expectedContentLength <= Int64(EphemeralNotificationEventClassifier.responseByteLimit) else {
            completionHandler(.cancel)
            finish(.failed)
            return
        }
        lock.withLock { status = http.statusCode }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let overflow = lock.withLock { () -> Bool in
            guard data.count <= EphemeralNotificationEventClassifier.responseByteLimit - body.count else {
                return true
            }
            body.append(data)
            return false
        }
        if overflow {
            finish(.failed)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let outcome: Outcome = lock.withLock {
            guard error == nil, status == 200 else { return .failed }
            return .ok(body)
        }
        finish(outcome)
    }
}

/// Core `DEC-3` + `IC-10` Notification Service Extension coordinator.
public struct NotificationServiceHandler: Sendable {
    private let store: any NotificationSessionStore
    private let classifier: any NotificationEventClassifier
    private let loopback: LoopbackPolicy

    public init(
        store: any NotificationSessionStore = SharedNotificationKeychainStore(),
        classifier: any NotificationEventClassifier = EphemeralNotificationEventClassifier(),
        loopback: LoopbackPolicy = .refuse
    ) {
        self.store = store
        self.classifier = classifier
        self.loopback = loopback
    }

    /// Processes an incoming APNs payload with strict `DEC-3` fail-closed rendering and `IC-10`
    /// sign-out claim enforcement.
    public func process(userInfo: [AnyHashable: Any]) async -> NotificationResolutionResult {
        guard let payload = Dec3ApnsPayloadParser.parse(userInfo: userInfo) else {
            return failClosedGeneric(badge: nil)
        }
        return await process(payload: payload)
    }

    public func process(payload: Dec3ApnsPayload) async -> NotificationResolutionResult {

        guard let records = try? store.loadAll(), !records.isEmpty else {
            return failClosedGeneric(badge: payload.badge)
        }

        let matched = selectRecord(from: records, roomId: payload.roomId)
        guard let record = matched.record, record.canPerformNetworkWakeup else {
            // IC-10: Missing record, wrong role, or claimedForSignOut == true -> refuse all network and fail closed.
            return failClosedGeneric(badge: payload.badge)
        }

        let routing = Dec3ApnsPayloadParser.sanitizeRoutingUserInfo(
            roomId: payload.roomId,
            eventId: payload.eventId,
            organisationId: matched.hint?.organisationId ?? record.organisationId,
            canonicalIssuer: matched.hint?.canonicalIssuer ?? record.canonicalIssuer,
            channelId: matched.hint?.channelId,
            isDirect: matched.hint?.isDirect,
            loopback: loopback
        )

        // Known confidential/encrypted room: always emit confidential copy with zero network and zero vault access.
        if matched.hint?.isConfidential == true {
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.confidentialMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: true,
                performedNetworkLookup: false
            )
        }

        // Without both room_id and event_id, fail closed to generic copy without network traffic.
        guard let roomId = payload.roomId, let eventId = payload.eventId else {
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: false,
                performedNetworkLookup: false
            )
        }

        // Re-check IC-10 immediately before starting network I/O (including record deletion during sign-out).
        guard let refreshed = try? store.load(issuer: record.canonicalIssuer),
              refreshed.canPerformNetworkWakeup else {
            return failClosedGeneric(badge: payload.badge)
        }

        let classification = await classifier.classifyEvent(
            homeserverOrigin: refreshed.homeserverOrigin,
            accessToken: refreshed.accessToken,
            roomId: roomId,
            eventId: eventId
        )

        // Re-check IC-10 after network I/O so a sign-out race never attaches stale routing metadata.
        guard let postCheck = try? store.load(issuer: record.canonicalIssuer),
              postCheck.canPerformNetworkWakeup else {
            return failClosedGeneric(badge: payload.badge)
        }

        switch classification {
        case .encrypted:
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.confidentialMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: true,
                performedNetworkLookup: true
            )
        case .ordinary, .unavailable:
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: false,
                performedNetworkLookup: true
            )
        }
    }

    /// Synchronous fail-closed fallback for `serviceExtensionTimeWillExpire()`. Never performs network I/O.
    public func expiredFallback(userInfo: [AnyHashable: Any]) -> NotificationResolutionResult {
        guard let payload = Dec3ApnsPayloadParser.parse(userInfo: userInfo) else {
            return failClosedGeneric(badge: nil)
        }
        return expiredFallback(payload: payload)
    }

    public func expiredFallback(payload: Dec3ApnsPayload) -> NotificationResolutionResult {
        guard let records = try? store.loadAll(), !records.isEmpty else {
            return failClosedGeneric(badge: payload.badge)
        }
        let matched = selectRecord(from: records, roomId: payload.roomId)
        guard let record = matched.record, record.canPerformNetworkWakeup else {
            return failClosedGeneric(badge: payload.badge)
        }
        let isConfidential = matched.hint?.isConfidential == true
        let routing = Dec3ApnsPayloadParser.sanitizeRoutingUserInfo(
            roomId: payload.roomId,
            eventId: payload.eventId,
            organisationId: matched.hint?.organisationId ?? record.organisationId,
            canonicalIssuer: matched.hint?.canonicalIssuer ?? record.canonicalIssuer,
            channelId: matched.hint?.channelId,
            isDirect: matched.hint?.isDirect,
            loopback: loopback
        )
        return NotificationResolutionResult(
            bodyKey: isConfidential ? NotificationRenderCopy.confidentialMessageKey : NotificationRenderCopy.genericMessageKey,
            badge: payload.badge,
            routingUserInfo: routing,
            isConfidential: isConfidential,
            performedNetworkLookup: false
        )
    }

    private func selectRecord(
        from records: [NotificationSessionRecord],
        roomId: String?
    ) -> (record: NotificationSessionRecord?, hint: NotificationRoomHint?) {
        if let roomId {
            for record in records {
                if let hint = record.roomHints[roomId] {
                    return (record, hint)
                }
            }
        }
        if records.count == 1 {
            return (records[0], nil)
        }
        // Multiple records without a matching room hint: refuse cross-space guessing and fail closed.
        return (nil, nil)
    }

    private func failClosedGeneric(badge: Int?) -> NotificationResolutionResult {
        NotificationResolutionResult(
            bodyKey: NotificationRenderCopy.genericMessageKey,
            badge: badge,
            routingUserInfo: [:],
            isConfidential: false,
            performedNetworkLookup: false
        )
    }
}
