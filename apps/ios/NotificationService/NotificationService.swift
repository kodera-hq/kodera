import Foundation
import KoderaDomainCore
import KoderaNotificationSession
import UserNotifications

private final class MutableContentBox: @unchecked Sendable {
    let content: UNMutableNotificationContent
    init(_ content: UNMutableNotificationContent) { self.content = content }
}

/// Extension-safe Notification Service Extension (`IO4`, `DEC-3`, `IC-9`, `IC-10`).
///
/// Links ONLY `KoderaDomain` and `KoderaNotificationSession`. Never touches vault keys,
/// OIDC tokens, or `KoderaCryptoFFI`, and always fails closed on error or expiry.
final class NotificationService: UNNotificationServiceExtension, @unchecked Sendable {
    private let lock = NSLock()
    private var pendingHandler: ((UNNotificationContent) -> Void)?
    private var activeTask: Task<Void, Never>?
    private var pendingPayload: Dec3ApnsPayload?

    private let handler = NotificationServiceHandler(
        store: SharedNotificationKeychainStore(loopback: .refuse),
        classifier: EphemeralNotificationEventClassifier(loopback: .refuse),
        loopback: .refuse
    )

    override func didReceive(
        _ request: UNNotificationRequest,
        withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void
    ) {
        let contentBox = MutableContentBox(
            (request.content.mutableCopy() as? UNMutableNotificationContent) ?? UNMutableNotificationContent()
        )
        guard let payload = Dec3ApnsPayloadParser.parse(userInfo: request.content.userInfo) else {
            let fallback = NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: nil,
                routingUserInfo: [:],
                isConfidential: false,
                performedNetworkLookup: false
            )
            fallback.apply(to: contentBox.content)
            contentHandler(contentBox.content)
            return
        }

        lock.lock()
        pendingHandler = contentHandler
        pendingPayload = payload
        activeTask?.cancel()
        lock.unlock()

        let task = Task { [weak self, handler, payload, contentBox] in
            let result = await handler.process(payload: payload)
            guard let self else { return }
            result.apply(to: contentBox.content)
            self.deliverOnce(contentBox.content)
        }

        lock.lock()
        activeTask = task
        lock.unlock()
    }

    override func serviceExtensionTimeWillExpire() {
        let (task, payload): (Task<Void, Never>?, Dec3ApnsPayload?) = lock.withLock {
            let t = activeTask
            activeTask = nil
            return (t, pendingPayload)
        }
        task?.cancel()

        let fallback: NotificationResolutionResult
        if let payload {
            fallback = handler.expiredFallback(payload: payload)
        } else {
            fallback = NotificationResolutionResult(
                bodyKey: NotificationRenderCopy.genericMessageKey,
                badge: nil,
                routingUserInfo: [:],
                isConfidential: false,
                performedNetworkLookup: false
            )
        }
        let content = UNMutableNotificationContent()
        fallback.apply(to: content)
        deliverOnce(content)
    }

    private func deliverOnce(_ content: UNNotificationContent) {
        let completion: ((UNNotificationContent) -> Void)? = lock.withLock {
            defer {
                pendingHandler = nil
                activeTask = nil
                pendingPayload = nil
            }
            return pendingHandler
        }
        completion?(content)
    }
}
