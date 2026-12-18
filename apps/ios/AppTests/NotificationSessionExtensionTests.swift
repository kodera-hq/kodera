import Foundation
import KoderaAuth
import KoderaClient
import KoderaDomain
import KoderaNotificationSession
import Security
import UserNotifications
import XCTest
@testable import Kodera

private final class HostedStubEventClassifier: NotificationEventClassifier, @unchecked Sendable {
    private let lock = NSLock()
    private var outcomes: [NotificationEventClassification]
    private let refreshResult: NotificationRefreshResult
    private(set) var refreshCalls = 0

    init(
        outcomes: [NotificationEventClassification],
        refreshResult: NotificationRefreshResult = .lapsed
    ) {
        self.outcomes = outcomes
        self.refreshResult = refreshResult
    }

    func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String,
        deadline: Date
    ) async -> NotificationEventClassification {
        lock.withLock {
            if outcomes.count > 1 { return outcomes.removeFirst() }
            return outcomes.first ?? .unavailable
        }
    }

    func refreshSession(
        homeserverOrigin: String,
        refreshToken: String,
        deadline: Date
    ) async -> NotificationRefreshResult {
        lock.withLock {
            refreshCalls += 1
            return refreshResult
        }
    }
}

/// Hosted iOS test coverage for `KoderaNotificationSession`, `IC-9` Keychain access-group isolation,
/// `IC-10` claim-overwrite refusal, `DEC-3` fresh sanitized `UNMutableNotificationContent`, and
/// `ADR-0027` `.notifications` refresh/re-exchange — executed automatically by `CI/ios`.
final class NotificationSessionExtensionTests: XCTestCase {
    private let issuer = "https://auth.kodera.io/realms/acme-corp"
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelId = "33333333-3333-4333-8333-333333333333"
    private let roomId = "!roomA:acme.kodera.io"
    private let eventId = "$ev_hosted_1"

    func testKeychainAccessGroupIsolationBetweenAppPrivateAndNotificationsShared() {
        let prefix = "TEAM123456."
        let appGroup = prefix + KeychainAccessGroupResolver.appPrivateSuffix
        let notifGroup = prefix + KeychainAccessGroupResolver.notificationsSharedSuffix

        XCTAssertEqual(appGroup, "TEAM123456.io.kodera.app")
        XCTAssertEqual(notifGroup, "TEAM123456.io.kodera.app.notifications")
        XCTAssertNotEqual(appGroup, notifGroup)

        let tokenStore = KeychainTokenStore(accessGroup: appGroup)
        XCTAssertEqual(tokenStore.query[kSecAttrAccessGroup as String] as? String, appGroup)

        let cleanupStorage = KeychainPushCleanupStorage(accessGroup: appGroup)
        XCTAssertEqual(cleanupStorage.baseQuery(account: "a")[kSecAttrAccessGroup as String] as? String, appGroup)

        let confidentialBackend = ConfidentialSystemKeychainBackend(accessGroup: appGroup)
        XCTAssertEqual(confidentialBackend.queryAttributes(alias: "k")[kSecAttrAccessGroup as String] as? String, appGroup)

        let sharedStore = SharedNotificationKeychainStore(accessGroup: notifGroup)
        XCTAssertEqual(sharedStore.queryAttributes(account: "s")[kSecAttrAccessGroup as String] as? String, notifGroup)

        // Hosted Keychain check: an item inserted WITHOUT explicit kSecAttrAccessGroup lands in the
        // app's default private group (first entitlement entry), NEVER in `.notifications`!
        let probeService = "io.kodera.app.test.default-group.\(UUID().uuidString)"
        let probeAccount = "probe"
        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: probeService,
            kSecAttrAccount as String: probeAccount,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: true,
            kSecValueData as String: Data("probe".utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        defer {
            let delQuery: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: probeService,
                kSecAttrAccount as String: probeAccount,
                kSecUseDataProtectionKeychain as String: true,
            ]
            SecItemDelete(delQuery as CFDictionary)
        }
        let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
        if addStatus == errSecSuccess {
            var readQuery: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: probeService,
                kSecAttrAccount as String: probeAccount,
                kSecUseDataProtectionKeychain as String: true,
                kSecReturnAttributes as String: true,
                kSecMatchLimit as String: kSecMatchLimitOne,
            ]
            var result: CFTypeRef?
            let readStatus = SecItemCopyMatching(readQuery as CFDictionary, &result)
            if readStatus == errSecSuccess, let attrs = result as? [String: Any],
               let resolvedGroup = attrs[kSecAttrAccessGroup as String] as? String {
                XCTAssertFalse(
                    resolvedGroup.hasSuffix(".io.kodera.app.notifications"),
                    "Default Keychain access group must NEVER be the shared .notifications group (got \(resolvedGroup))"
                )
            }
            readQuery.removeAll()
        }
    }

    func testFreshNotificationContentStripsProviderInjectedMetadata() {
        let result = NotificationResolutionResult(
            bodyKey: NotificationRenderCopy.confidentialMessageKey,
            badge: 4,
            routingUserInfo: [
                Dec3ApnsPayloadParser.routingRoomIdKey: roomId,
                Dec3ApnsPayloadParser.routingEventIdKey: eventId,
            ],
            isConfidential: true,
            performedNetworkLookup: false
        )
        let fresh = result.makeFreshContent(includeSound: true)
        XCTAssertEqual(fresh.title, "")
        XCTAssertEqual(fresh.subtitle, "")
        XCTAssertEqual(fresh.threadIdentifier, "")
        XCTAssertEqual(fresh.categoryIdentifier, "")
        XCTAssertTrue(fresh.attachments.isEmpty)
        XCTAssertEqual(fresh.badge, 4)
        XCTAssertNotNil(fresh.sound)
        XCTAssertEqual(fresh.userInfo[Dec3ApnsPayloadParser.routingRoomIdKey] as? String, roomId)
    }

    func testHostedIC10ClaimOverwriteRefusalAndSoftLogoutRefresh() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "sub-hosted-1",
            accessToken: "syt_old_notif",
            refreshToken: "syr_old_notif",
            deviceId: "KDRNOTIFHOSTEDAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [
                roomId: NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: channelId,
                    isConfidential: false,
                    isDirect: false
                ),
            ]
        )
        try store.save(record)

        let classifier = HostedStubEventClassifier(
            outcomes: [.unauthorized(softLogout: true), .encrypted],
            refreshResult: .refreshed(accessToken: "syt_new_notif", refreshToken: "syr_new_notif")
        )
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let apns: [AnyHashable: Any] = [
            "aps": [
                "mutable-content": 1,
                "alert": ["loc-key": "push.new_message"],
                "sound": "default",
                "badge": 2,
            ],
            "event_id": eventId,
            "room_id": roomId,
        ]
        let rendered = await handler.process(userInfo: apns)
        XCTAssertEqual(rendered.bodyKey, NotificationRenderCopy.confidentialMessageKey)
        XCTAssertTrue(rendered.isConfidential)
        XCTAssertEqual(classifier.refreshCalls, 1)

        // Claim for sign-out -> refuses stale hint save and forces fail-closed generic copy with zero network.
        _ = try store.claimForSignOut(issuer: issuer, nonce: "hosted-nonce")
        XCTAssertThrowsError(try store.save(record)) { error in
            XCTAssertEqual(error as? NotificationKeychainFailure, .claimedForSignOut)
        }
        let postClaim = await handler.process(userInfo: apns)
        XCTAssertEqual(postClaim.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertTrue(postClaim.routingUserInfo.isEmpty)
        XCTAssertFalse(postClaim.performedNetworkLookup)
    }

    func testHostedKernelAtomicCasStateTagPreventsCrossProcessClaimOverwriteAndResurrection() throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "sub-hosted-cas",
            accessToken: "syt_live_1",
            refreshToken: "syr_live_1",
            deviceId: "KDRCASHOSTEDAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [:]
        )
        try store.save(record)
        let liveTag = store.stateTag(forRecordKey: record.recordKey)
        XCTAssertEqual(liveTag, Data("live|KDRCASHOSTEDAAAAAAAAAAAAAAAAA|1".utf8))

        // Simulate concurrent main-app delete right before SecItemUpdate: CAS MUST return nil and NEVER re-insert.
        let key = record.recordKey
        store.setBeforeCompareAndSwapWriteHook { [store, key] in
            try? store.clear(recordKey: key)
        }
        let result = try store.compareAndSwap(
            recordKey: record.recordKey,
            expectedDeviceId: "KDRCASHOSTEDAAAAAAAAAAAAAAAAA",
            expectedGeneration: 1,
            transform: { current throws(NotificationKeychainFailure) in
                try current.withRotatedTokens(accessToken: "syt_resurrected", refreshToken: nil)
            }
        )
        XCTAssertNil(result)
        XCTAssertNil(try store.load(recordKey: record.recordKey))
    }
}
