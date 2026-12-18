import Foundation
import KoderaDomainCore
import KoderaNotificationSession
import UserNotifications

/// Extension-safe Notification Service Extension (`IO4`, `DEC-3`, `IC-9`, `IC-10`).
///
/// Links ONLY `KoderaDomainCore` and `KoderaNotificationSession`. Never touches vault keys,
/// OIDC tokens, or `KoderaCryptoFFI`, binds every request to an isolated per-request UUID token
/// to prevent cross-request misdelivery, and always constructs a fresh `UNMutableNotificationContent`
/// failing closed on error or expiry.
final class NotificationService: UNNotificationServiceExtension, @unchecked Sendable {
    private struct ActiveRequest {
        let id: UUID
        let payload: Dec3ApnsPayload
        let contentHandler: (UNNotificationContent) -> Void
        var task: Task<Void, Never>?
    }

    private let lock = NSLock()
    private var pendingRequests: [UUID: ActiveRequest] = [:]

    private let handler = NotificationServiceHandler(
        store: SharedNotificationKeychainStore(loopback: .refuse),
        classifier: EphemeralNotificationEventClassifier(loopback: .refuse),
        loopback: .refuse
    )

    override func didReceive(
        _ request: UNNotificationRequest,
        withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void
    ) {
        guard let payload = Dec3ApnsPayloadParser.parse(userInfo: request.content.userInfo) else {
            let fallback = NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: nil,
                routingUserInfo: [:],
                isConfidential: false,
                performedNetworkLookup: false
            )
            contentHandler(fallback.makeFreshContent(includeSound: true))
            return
        }

        let requestId = UUID()
        lock.withLock {
            pendingRequests[requestId] = ActiveRequest(
                id: requestId,
                payload: payload,
                contentHandler: contentHandler,
                task: nil
            )
        }

        let task = Task { [weak self, handler, payload, requestId] in
            let result = await handler.process(payload: payload)
            guard let self else { return }
            self.deliverOnce(requestId: requestId, content: result.makeFreshContent(includeSound: true))
        }

        let shouldCancelImmediately: Bool = lock.withLock {
            guard var active = pendingRequests[requestId] else {
                return true
            }
            active.task = task
            pendingRequests[requestId] = active
            return false
        }
        if shouldCancelImmediately {
            task.cancel()
        }
    }

    override func serviceExtensionTimeWillExpire() {
        // Atomically reserve and drain all pending requests BEFORE cancelling any tasks so a late
        // task completion can NEVER race or deliver into another request's handler.
        let expired: [ActiveRequest] = lock.withLock {
            let snapshot = Array(pendingRequests.values)
            pendingRequests.removeAll()
            return snapshot
        }
        for active in expired {
            active.task?.cancel()
            let fallback = handler.expiredFallback(payload: active.payload)
            active.contentHandler(fallback.makeFreshContent(includeSound: true))
        }
    }

    private func deliverOnce(requestId: UUID, content: UNNotificationContent) {
        let completion: ((UNNotificationContent) -> Void)? = lock.withLock {
            pendingRequests.removeValue(forKey: requestId)?.contentHandler
        }
        completion?(content)
    }
}
