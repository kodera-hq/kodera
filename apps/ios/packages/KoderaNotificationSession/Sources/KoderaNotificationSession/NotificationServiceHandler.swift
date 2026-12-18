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
    /// Always constructs a brand-new `UNMutableNotificationContent` so provider-injected metadata
    /// (`summaryArgument`, `threadIdentifier`, `categoryIdentifier`, `attachments`, `title`) can NEVER survive.
    public func makeFreshContent(includeSound: Bool = true) -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        apply(to: content, includeSound: includeSound)
        return content
    }

    public func apply(to content: UNMutableNotificationContent, includeSound: Bool = true) {
        content.title = ""
        content.subtitle = ""
        content.body = NSString.localizedUserNotificationString(forKey: bodyKey, arguments: nil)
        content.attachments = []
        content.threadIdentifier = ""
        content.categoryIdentifier = ""
        content.userInfo = routingUserInfo
        content.sound = includeSound ? .default : nil
        if let badge {
            content.badge = NSNumber(value: badge)
        } else {
            content.badge = nil
        }
    }
    #endif
}

/// Minimal Matrix event classification returned by the ephemeral NSE client.
public enum NotificationEventClassification: Equatable, Sendable {
    case encrypted
    case ordinary
    case unauthorized(softLogout: Bool)
    case unavailable
}

/// Outcome of a single ephemeral `POST /_matrix/client/v3/refresh` attempt for a `.notifications` device.
public enum NotificationRefreshResult: Equatable, Sendable {
    case refreshed(accessToken: String, refreshToken: String?)
    case lapsed
    case unavailable
}

/// Injectable minimal event classifier + refresh client for the NSE.
public protocol NotificationEventClassifier: Sendable {
    func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String,
        deadline: Date
    ) async -> NotificationEventClassification

    func refreshSession(
        homeserverOrigin: String,
        refreshToken: String,
        deadline: Date
    ) async -> NotificationRefreshResult
}

/// Minimal `URLSessionConfiguration.ephemeral` NSE HTTP client.
///
/// Security bounds:
/// - Ephemeral session: zero cookies, zero cache, zero credential storage, zero proxies
/// - No HTTP redirects followed
/// - Hard `64 KiB` response cap enforced on headers and streaming chunks
/// - Strict origin validation via `IssuerAdmission.validateOrigin`
/// - Single absolute `<= 10s` deadline across event fetch, optional refresh, and all 3 state checks
/// - Checks ALL 4 Kodera protection markers: `m.room.encrypted`, `m.room.encryption`,
///   `io.kodera.room.confidential`, and `io.kodera.room.security`
/// - Treats ANY non-404 state-check failure/timeout as fail-closed `.encrypted` (`push.new_confidential_message`)
public final class EphemeralNotificationEventClassifier: NSObject, NotificationEventClassifier, @unchecked Sendable {
    public static let responseByteLimit = 64 * 1024
    public static let maxDeadlineSeconds: TimeInterval = 10
    public static let minRequestSeconds: TimeInterval = 0.25

    private static let protectedEventTypes: Set<String> = [
        "m.room.encrypted",
        "m.room.encryption",
        "io.kodera.room.confidential",
        "io.kodera.room.security",
    ]
    private static let protectedStateEventTypes: [String] = [
        "m.room.encryption",
        "io.kodera.room.confidential",
        "io.kodera.room.security",
    ]

    private let loopback: LoopbackPolicy
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval

    public init(
        loopback: LoopbackPolicy = .refuse,
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = EphemeralNotificationEventClassifier.maxDeadlineSeconds
    ) {
        self.loopback = loopback
        self.protocolClass = protocolClass
        self.timeout = min(max(timeout, 1), Self.maxDeadlineSeconds)
    }

    public static func makeSessionConfiguration(
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = maxDeadlineSeconds
    ) -> URLSessionConfiguration {
        let clamped = min(max(timeout, minRequestSeconds), maxDeadlineSeconds)
        let config = URLSessionConfiguration.ephemeral
        config.connectionProxyDictionary = [:]
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = clamped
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
        eventId: String,
        deadline: Date
    ) async -> NotificationEventClassification {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              !accessToken.isEmpty, accessToken.utf8.count <= 4096, NotificationSessionRecord.isVisibleASCII(accessToken),
              Dec3ApnsPayloadParser.validRoomId(roomId),
              Dec3ApnsPayloadParser.validEventId(eventId),
              let encodedRoom = Self.percentEncodePathSegment(roomId),
              let encodedEvent = Self.percentEncodePathSegment(eventId) else {
            return .unavailable
        }
        guard let eventRemaining = remainingSeconds(until: deadline) else {
            return .unavailable
        }
        let eventURLString = "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/event/\(encodedEvent)"
        guard eventURLString.hasPrefix(homeserverOrigin + "/_matrix/client/v3/rooms/"),
              let eventURL = URL(string: eventURLString) else {
            return .unavailable
        }

        let eventFetch = await BoundedEphemeralRequest(
            url: eventURL,
            method: "GET",
            bearer: accessToken,
            body: nil,
            protocolClass: protocolClass,
            timeout: eventRemaining
        ).run()

        switch eventFetch {
        case let .http(status, data):
            if status == 401 {
                return .unauthorized(softLogout: Self.isSoftLogout(data))
            }
            guard status == 200,
                  let json = try? JSONSerialization.jsonObject(with: data, options: []) as? [String: Any],
                  let eventType = json["type"] as? String else {
                return .unavailable
            }
            if Self.protectedEventTypes.contains(eventType) {
                return .encrypted
            }
        case .failed:
            return .unavailable
        }

        // Verify ALL 3 room protection state markers within the same absolute deadline.
        // Only an explicit `404` proves a marker is absent; ANY `200` or ANY non-404 failure/timeout
        // fails closed to `.encrypted` (`push.new_confidential_message`), NEVER `.ordinary`!
        for stateType in Self.protectedStateEventTypes {
            guard let stateRemaining = remainingSeconds(until: deadline) else {
                return .encrypted
            }
            let stateURLString = "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/state/\(stateType)"
            guard stateURLString.hasPrefix(homeserverOrigin + "/_matrix/client/v3/rooms/"),
                  let stateURL = URL(string: stateURLString) else {
                return .encrypted
            }
            let stateFetch = await BoundedEphemeralRequest(
                url: stateURL,
                method: "GET",
                bearer: accessToken,
                body: nil,
                protocolClass: protocolClass,
                timeout: stateRemaining
            ).run()
            switch stateFetch {
            case let .http(status, data):
                if status == 404 {
                    continue
                }
                if status == 401 {
                    return .unauthorized(softLogout: Self.isSoftLogout(data))
                }
                // `200` (marker present) OR any non-404 status (`403`, `5xx`, etc.) fails closed to `.encrypted`.
                return .encrypted
            case .failed:
                return .encrypted
            }
        }
        return .ordinary
    }

    public func refreshSession(
        homeserverOrigin: String,
        refreshToken: String,
        deadline: Date
    ) async -> NotificationRefreshResult {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              !refreshToken.isEmpty, refreshToken.utf8.count <= 4096,
              NotificationSessionRecord.isVisibleASCII(refreshToken),
              let remaining = remainingSeconds(until: deadline),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/refresh"),
              let payload = try? JSONSerialization.data(
                  withJSONObject: ["refresh_token": refreshToken],
                  options: [.sortedKeys]
              ) else {
            return .unavailable
        }

        let response = await BoundedEphemeralRequest(
            url: url,
            method: "POST",
            bearer: nil,
            body: payload,
            protocolClass: protocolClass,
            timeout: remaining
        ).run()

        switch response {
        case let .http(status, data):
            if status == 401 || status == 403 {
                return .lapsed
            }
            guard status == 200,
                  let json = try? JSONSerialization.jsonObject(with: data, options: []) as? [String: Any],
                  let access = json["access_token"] as? String,
                  !access.isEmpty, access.utf8.count <= 4096, NotificationSessionRecord.isVisibleASCII(access) else {
                return .unavailable
            }
            let nextRefresh: String?
            if let rawNext = json["refresh_token"] as? String {
                guard !rawNext.isEmpty, rawNext.utf8.count <= 4096,
                      NotificationSessionRecord.isVisibleASCII(rawNext) else {
                    return .unavailable
                }
                nextRefresh = rawNext
            } else {
                nextRefresh = refreshToken
            }
            return .refreshed(accessToken: access, refreshToken: nextRefresh)
        case .failed:
            return .unavailable
        }
    }

    private func remainingSeconds(until deadline: Date) -> TimeInterval? {
        let remaining = min(deadline.timeIntervalSinceNow, timeout)
        guard remaining >= Self.minRequestSeconds else { return nil }
        return remaining
    }

    private static func isSoftLogout(_ data: Data) -> Bool {
        guard let json = try? JSONSerialization.jsonObject(with: data, options: []) as? [String: Any],
              let flag = json["soft_logout"] as? Bool else {
            return false
        }
        return flag
    }

    private static func percentEncodePathSegment(_ value: String) -> String? {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        return value.addingPercentEncoding(withAllowedCharacters: allowed)
    }
}

private final class BoundedEphemeralRequest: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    enum Outcome: Sendable {
        case http(status: Int, body: Data)
        case failed
    }

    private let url: URL
    private let method: String
    private let bearer: String?
    private let requestBody: Data?
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Outcome, Never>?
    private var session: URLSession?
    private var status: Int?
    private var body = Data()
    private var finished = false

    init(
        url: URL,
        method: String,
        bearer: String?,
        body: Data?,
        protocolClass: URLProtocol.Type?,
        timeout: TimeInterval
    ) {
        self.url = url
        self.method = method
        self.bearer = bearer
        self.requestBody = body
        self.protocolClass = protocolClass
        self.timeout = timeout
    }

    func run() async -> Outcome {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        request.httpShouldHandleCookies = false
        if let bearer {
            request.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization")
        }
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        if let requestBody {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = requestBody
        }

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
              !(300...399).contains(http.statusCode),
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
            guard error == nil, let status else { return .failed }
            return .http(status: status, body: body)
        }
        finish(outcome)
    }
}

/// Core `DEC-3` + `IC-10` Notification Service Extension coordinator.
public struct NotificationServiceHandler: Sendable {
    private let store: any NotificationSessionStore
    private let classifier: any NotificationEventClassifier
    private let loopback: LoopbackPolicy
    private let deadlineBudgetSeconds: TimeInterval
    private let clock: @Sendable () -> Date

    public init(
        store: any NotificationSessionStore = SharedNotificationKeychainStore(),
        classifier: any NotificationEventClassifier = EphemeralNotificationEventClassifier(),
        loopback: LoopbackPolicy = .refuse,
        deadlineBudgetSeconds: TimeInterval = EphemeralNotificationEventClassifier.maxDeadlineSeconds,
        clock: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.store = store
        self.classifier = classifier
        self.loopback = loopback
        self.deadlineBudgetSeconds = min(max(deadlineBudgetSeconds, 1), EphemeralNotificationEventClassifier.maxDeadlineSeconds)
        self.clock = clock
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
        guard !payload.isBackgroundWakeup,
              let roomId = payload.roomId,
              let eventId = payload.eventId else {
            return failClosedGeneric(badge: payload.badge)
        }

        guard let records = try? store.loadAll(), !records.isEmpty else {
            return failClosedGeneric(badge: payload.badge)
        }

        // Strict room-hint matching: NEVER guess or select a lone record when no room hint matches!
        guard let matched = selectUniqueHintMatch(from: records, roomId: roomId) else {
            return failClosedGeneric(badge: payload.badge)
        }

        let initialRecord = matched.record
        let hint = matched.hint

        guard initialRecord.role == .notifications, !initialRecord.claimedForSignOut else {
            return failClosedGeneric(badge: payload.badge)
        }

        let routing = Dec3ApnsPayloadParser.sanitizeRoutingUserInfo(
            roomId: roomId,
            eventId: eventId,
            organisationId: hint.organisationId,
            canonicalIssuer: hint.canonicalIssuer,
            channelId: hint.channelId,
            isDirect: hint.isDirect,
            loopback: loopback
        )

        // Known confidential/encrypted room: always emit confidential copy with zero network and zero vault access.
        if hint.isConfidential {
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.confidentialMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: true,
                performedNetworkLookup: false
            )
        }

        // Without a live `.notifications` token (e.g. interactive SSO fallback or awaiting re-exchange),
        // refuse network I/O and fail closed with empty routing so unresolved bindings never misroute.
        guard initialRecord.canPerformNetworkWakeup,
              let initialToken = initialRecord.accessToken,
              let expectedDeviceId = initialRecord.deviceId else {
            return failClosedGeneric(badge: payload.badge)
        }

        let deadline = clock().addingTimeInterval(deadlineBudgetSeconds)

        // Re-verify exact `(recordKey, deviceId, recordGeneration, !claimedForSignOut)` immediately before network I/O.
        guard let preCheck = try? store.load(recordKey: initialRecord.recordKey),
              preCheck.canPerformNetworkWakeup,
              preCheck.deviceId == expectedDeviceId,
              preCheck.recordGeneration == initialRecord.recordGeneration,
              let activeToken = preCheck.accessToken ?? Optional(initialToken) else {
            return failClosedGeneric(badge: payload.badge)
        }

        var currentRecord = preCheck
        var classification = await classifier.classifyEvent(
            homeserverOrigin: currentRecord.homeserverOrigin,
            accessToken: activeToken,
            roomId: roomId,
            eventId: eventId,
            deadline: deadline
        )

        if case let .unauthorized(softLogout) = classification {
            if softLogout, let refreshToken = currentRecord.refreshToken {
                // Re-verify exact IC-10 identity & generation before invoking `/refresh`.
                guard let beforeRefresh = try? store.load(recordKey: currentRecord.recordKey),
                      beforeRefresh.canPerformNetworkWakeup,
                      beforeRefresh.deviceId == expectedDeviceId,
                      beforeRefresh.recordGeneration == currentRecord.recordGeneration else {
                    return failClosedGeneric(badge: payload.badge)
                }
                let refreshOutcome = await classifier.refreshSession(
                    homeserverOrigin: beforeRefresh.homeserverOrigin,
                    refreshToken: refreshToken,
                    deadline: deadline
                )
                switch refreshOutcome {
                case let .refreshed(newAccessToken, newRefreshToken):
                    // Conditional compare-and-set on unchanged `(recordKey, deviceId, recordGeneration, !claimedForSignOut)`.
                    guard let swapped = try? store.compareAndSwap(
                        recordKey: beforeRefresh.recordKey,
                        expectedDeviceId: expectedDeviceId,
                        expectedGeneration: beforeRefresh.recordGeneration,
                        transform: { current throws(NotificationKeychainFailure) in
                            try current.withRotatedTokens(
                                accessToken: newAccessToken,
                                refreshToken: newRefreshToken
                            )
                        }
                    ) else {
                        return failClosedGeneric(badge: payload.badge)
                    }
                    currentRecord = swapped
                    classification = await classifier.classifyEvent(
                        homeserverOrigin: swapped.homeserverOrigin,
                        accessToken: newAccessToken,
                        roomId: roomId,
                        eventId: eventId,
                        deadline: deadline
                    )
                    if case .unauthorized = classification {
                        markNeedsReexchangeIfUnchanged(currentRecord, deviceId: expectedDeviceId)
                        return failClosedGeneric(badge: payload.badge)
                    }
                case .lapsed:
                    markNeedsReexchangeIfUnchanged(beforeRefresh, deviceId: expectedDeviceId)
                    return failClosedGeneric(badge: payload.badge)
                case .unavailable:
                    return failClosedGeneric(badge: payload.badge)
                }
            } else {
                // Hard 401 (no soft_logout) or no refresh token: mark `needsReexchange = true` (wiping tokens).
                markNeedsReexchangeIfUnchanged(currentRecord, deviceId: expectedDeviceId)
                return failClosedGeneric(badge: payload.badge)
            }
        }

        // Re-verify exact `(recordKey, deviceId, recordGeneration, !claimedForSignOut)` AFTER network I/O.
        guard let postCheck = try? store.load(recordKey: currentRecord.recordKey),
              postCheck.canPerformNetworkWakeup,
              postCheck.deviceId == expectedDeviceId,
              postCheck.recordGeneration == currentRecord.recordGeneration else {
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
        case .ordinary:
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: false,
                performedNetworkLookup: true
            )
        case .unavailable, .unauthorized:
            // Unresolved classification: fail closed to generic copy with EMPTY routing metadata.
            return failClosedGeneric(badge: payload.badge)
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
        guard !payload.isBackgroundWakeup,
              let roomId = payload.roomId,
              let records = try? store.loadAll(), !records.isEmpty,
              let matched = selectUniqueHintMatch(from: records, roomId: roomId),
              matched.record.role == .notifications,
              !matched.record.claimedForSignOut else {
            return failClosedGeneric(badge: payload.badge)
        }
        if matched.hint.isConfidential {
            let routing = Dec3ApnsPayloadParser.sanitizeRoutingUserInfo(
                roomId: roomId,
                eventId: payload.eventId,
                organisationId: matched.hint.organisationId,
                canonicalIssuer: matched.hint.canonicalIssuer,
                channelId: matched.hint.channelId,
                isDirect: matched.hint.isDirect,
                loopback: loopback
            )
            return NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.confidentialMessageKey,
                badge: payload.badge,
                routingUserInfo: routing,
                isConfidential: true,
                performedNetworkLookup: false
            )
        }
        // On expiry before classification settled for a non-hinted-confidential room: fail closed with empty routing.
        return failClosedGeneric(badge: payload.badge)
    }

    private func markNeedsReexchangeIfUnchanged(_ record: NotificationSessionRecord, deviceId: String) {
        _ = try? store.compareAndSwap(
            recordKey: record.recordKey,
            expectedDeviceId: deviceId,
            expectedGeneration: record.recordGeneration,
            transform: { current throws(NotificationKeychainFailure) in
                try current.withNeedsReexchange()
            }
        )
    }

    private func selectUniqueHintMatch(
        from records: [NotificationSessionRecord],
        roomId: String
    ) -> (record: NotificationSessionRecord, hint: NotificationRoomHint)? {
        var found: (record: NotificationSessionRecord, hint: NotificationRoomHint)?
        for record in records {
            if let hint = record.roomHints[roomId] {
                if found != nil {
                    // Ambiguous room across multiple records: fail closed.
                    return nil
                }
                found = (record, hint)
            }
        }
        return found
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
