import CryptoKit
import Foundation
import KoderaDomain
import Security

/// Durable pending push unregistration record persisted whenever a Core `DELETE` or Matrix
/// `/_matrix/client/v3/pushers/set` (`kind: null`) cannot complete immediately.
public struct PendingPushCleanup: Equatable, Sendable {
    public let id: String
    public let appId: String
    public let pushkey: String
    public let coreDeviceId: String?
    public let issuer: String?
    public let organisationId: String?
    public let matrixHomeserverOrigin: String?
    public let matrixAccessToken: String?
    public let corePending: Bool
    public let matrixPending: Bool
    public let matrixLogoutPending: Bool
    public let createdAtMs: Int64

    public init(
        id: String? = nil,
        appId: String,
        pushkey: String,
        coreDeviceId: String? = nil,
        issuer: String? = nil,
        organisationId: String? = nil,
        matrixHomeserverOrigin: String? = nil,
        matrixAccessToken: String? = nil,
        corePending: Bool? = nil,
        matrixPending: Bool? = nil,
        matrixLogoutPending: Bool = false,
        createdAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.id = id ?? Self.deterministicId(
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: coreDeviceId,
            issuer: issuer,
            matrixHomeserverOrigin: matrixHomeserverOrigin,
            isLogout: matrixLogoutPending
        )
        self.appId = appId
        self.pushkey = pushkey
        self.coreDeviceId = coreDeviceId
        self.issuer = issuer
        self.organisationId = organisationId
        self.matrixHomeserverOrigin = matrixHomeserverOrigin
        self.matrixAccessToken = matrixAccessToken
        self.corePending = corePending ?? (coreDeviceId != nil)
        self.matrixPending = matrixPending ?? (!matrixLogoutPending && matrixHomeserverOrigin != nil && matrixAccessToken != nil)
        self.matrixLogoutPending = matrixLogoutPending
        self.createdAtMs = createdAtMs
    }

    public var isComplete: Bool { !corePending && !matrixPending && !matrixLogoutPending }

    public func isExpired(nowMs: Int64, ttlMs: Int64 = PushCleanupStore.maxPendingAgeMs) -> Bool {
        createdAtMs <= 0 || (nowMs > createdAtMs && (nowMs - createdAtMs) >= ttlMs)
    }

    public func markCoreDone() -> PendingPushCleanup {
        PendingPushCleanup(
            id: id,
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: coreDeviceId,
            issuer: issuer,
            organisationId: organisationId,
            matrixHomeserverOrigin: matrixHomeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            corePending: false,
            matrixPending: matrixPending,
            matrixLogoutPending: matrixLogoutPending,
            createdAtMs: createdAtMs
        )
    }

    public func markMatrixDone() -> PendingPushCleanup {
        PendingPushCleanup(
            id: id,
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: coreDeviceId,
            issuer: issuer,
            organisationId: organisationId,
            matrixHomeserverOrigin: matrixHomeserverOrigin,
            matrixAccessToken: matrixLogoutPending ? matrixAccessToken : nil,
            corePending: corePending,
            matrixPending: false,
            matrixLogoutPending: matrixLogoutPending,
            createdAtMs: createdAtMs
        )
    }

    public func markMatrixLogoutDone() -> PendingPushCleanup {
        PendingPushCleanup(
            id: id,
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: coreDeviceId,
            issuer: issuer,
            organisationId: organisationId,
            matrixHomeserverOrigin: matrixHomeserverOrigin,
            matrixAccessToken: matrixPending ? matrixAccessToken : nil,
            corePending: corePending,
            matrixPending: matrixPending,
            matrixLogoutPending: false,
            createdAtMs: createdAtMs
        )
    }

    public static func deterministicId(
        appId: String,
        pushkey: String,
        coreDeviceId: String?,
        issuer: String?,
        matrixHomeserverOrigin: String?,
        isLogout: Bool = false
    ) -> String {
        let joined = [
            appId,
            pushkey,
            coreDeviceId ?? "",
            issuer ?? "",
            matrixHomeserverOrigin ?? "",
            isLogout ? "logout" : "push",
        ].joined(separator: "\u{0000}")
        let digest = SHA256.hash(data: Data(joined.utf8))
        return digest.map { byte in
            let hi = byte >> 4
            let lo = byte & 0x0F
            let c1: Character = hi < 10 ? Character(UnicodeScalar(48 + hi)) : Character(UnicodeScalar(87 + hi))
            let c2: Character = lo < 10 ? Character(UnicodeScalar(48 + lo)) : Character(UnicodeScalar(87 + lo))
            return "\(c1)\(c2)"
        }.joined()
    }
}

public enum PushCleanupStorageFailure: Error, Equatable, Sendable {
    case keychain(OSStatus)
    case invalidEntry
}

public protocol PushCleanupStorage: Sendable {
    func listAccounts() throws(PushCleanupStorageFailure) -> [String]
    func load(account: String) throws(PushCleanupStorageFailure) -> Data?
    func save(_ data: Data, account: String) throws(PushCleanupStorageFailure)
    func remove(account: String) throws(PushCleanupStorageFailure)
    func wipeAll() throws(PushCleanupStorageFailure)
}

/// Keychain-backed storage for app-private push cleanup & ownership records:
/// explicit app-private `kSecAttrAccessGroup` (`<AppIdentifierPrefix>io.kodera.app`),
/// `AfterFirstUnlockThisDeviceOnly`, non-synchronizable, Data Protection Keychain.
public struct KeychainPushCleanupStorage: PushCleanupStorage {
    public static let service = "io.kodera.app.push.cleanup"
    public static let ownershipService = "io.kodera.app.push.ownership"
    private static let maxDuplicateRetries = 3

    public let service: String
    public let accessGroup: String?

    public init(
        service: String = KeychainPushCleanupStorage.service,
        accessGroup: String? = KeychainAccessGroupResolver.appPrivateAccessGroup
    ) {
        self.service = service
        self.accessGroup = accessGroup
    }

    public func baseQuery(account: String? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: true,
        ]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }
        if let account {
            query[kSecAttrAccount as String] = account
        }
        return query
    }

    public func writeAttributes(_ data: Data) -> [String: Any] {
        [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
    }

    public func listAccounts() throws(PushCleanupStorageFailure) -> [String] {
        var req = baseQuery(account: nil)
        req[kSecReturnAttributes as String] = true
        req[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(req as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let rows = result as? [[String: Any]] else { throw .keychain(errSecDecode) }
        return rows.compactMap { $0[kSecAttrAccount as String] as? String }.sorted()
    }

    public func load(account: String) throws(PushCleanupStorageFailure) -> Data? {
        var req = baseQuery(account: account)
        req[kSecReturnData as String] = true
        req[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(req as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let data = result as? Data else { throw .keychain(errSecDecode) }
        return data
    }

    public func save(_ data: Data, account: String) throws(PushCleanupStorageFailure) {
        let query = baseQuery(account: account)
        let attrs = writeAttributes(data)
        var lastStatus: OSStatus = errSecSuccess
        for _ in 0..<Self.maxDuplicateRetries {
            let updated = SecItemUpdate(query as CFDictionary, attrs as CFDictionary)
            if updated == errSecSuccess { return }
            if updated != errSecItemNotFound { throw .keychain(updated) }
            let added = SecItemAdd(query.merging(attrs) { $1 } as CFDictionary, nil)
            if added == errSecSuccess { return }
            lastStatus = added
            if added != errSecDuplicateItem { throw .keychain(added) }
        }
        throw .keychain(lastStatus)
    }

    public func remove(account: String) throws(PushCleanupStorageFailure) {
        let status = SecItemDelete(baseQuery(account: account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw .keychain(status) }
    }

    public func wipeAll() throws(PushCleanupStorageFailure) {
        let status = SecItemDelete(baseQuery(account: nil) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw .keychain(status) }
    }
}

/// Thread-safe in-memory storage for unit tests and AppTests.
public final class InMemoryPushCleanupStorage: PushCleanupStorage, @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [String: Data] = [:]
    private var injectedFailure: PushCleanupStorageFailure?

    public init() {}

    public func setInjectedFailure(_ failure: PushCleanupStorageFailure?) {
        lock.withLock { injectedFailure = failure }
    }

    public func listAccounts() throws(PushCleanupStorageFailure) -> [String] {
        lock.lock()
        defer { lock.unlock() }
        if let injectedFailure { throw injectedFailure }
        return entries.keys.sorted()
    }

    public func load(account: String) throws(PushCleanupStorageFailure) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        if let injectedFailure { throw injectedFailure }
        return entries[account]
    }

    public func save(_ data: Data, account: String) throws(PushCleanupStorageFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let injectedFailure { throw injectedFailure }
        entries[account] = data
    }

    public func remove(account: String) throws(PushCleanupStorageFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let injectedFailure { throw injectedFailure }
        entries.removeValue(forKey: account)
    }

    public func wipeAll() throws(PushCleanupStorageFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let injectedFailure { throw injectedFailure }
        entries.removeAll()
    }
}

/// Async FIFO mutual-exclusion gate that serializes remote DELETE operations against competing
/// registrations so a stale in-flight DELETE can never revoke a freshly re-registered subscription or pusher.
actor PushOperationSerializer {
    private var isLocked = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func runExclusive<T: Sendable>(_ operation: @Sendable () async -> T) async -> T {
        await acquire()
        defer { release() }
        return await operation()
    }

    private func acquire() async {
        if !isLocked {
            isLocked = true
            return
        }
        await withCheckedContinuation { continuation in
            waiters.append(continuation)
        }
    }

    private func release() {
        if let next = waiters.first {
            waiters.removeFirst()
            next.resume()
        } else {
            isLocked = false
        }
    }
}

/// Durable, serialized cleanup queue for Core push subscriptions and Matrix pushers.
///
/// Guarantees:
/// - Remote DELETE legs and external registration operations sharing `runExclusive` never overlap
///   in flight (no lock-drop race letting a stale DELETE revoke a newly re-registered pusher!).
/// - Concurrent `supersedeCoreCleanup` / `supersedeMatrixCleanup` and `replay` never race or
///   clobber each other: every leg is re-read under `gate` before sending and merged under `gate`
///   after completion.
/// - Abandoned entries past the 7-day TTL are purged so stale Matrix access tokens never linger.
/// - Terminal `403`/`404`/`410` and Matrix `401 M_UNKNOWN_TOKEN` clear the corresponding leg.
public final class PushCleanupStore: @unchecked Sendable {
    public static let maxPendingAgeMs: Int64 = 7 * 24 * 60 * 60 * 1000
    public static let maxEntryBytes = 32 * 1024

    private static let gate = NSLock()

    private let storage: any PushCleanupStorage
    private let loopback: LoopbackPolicy
    private let clockMs: @Sendable () -> Int64
    private let serializer = PushOperationSerializer()

    public init(
        storage: any PushCleanupStorage = KeychainPushCleanupStorage(),
        loopback: LoopbackPolicy = .refuse,
        clockMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.storage = storage
        self.loopback = loopback
        self.clockMs = clockMs
    }

    /// Runs a push registration or teardown step mutually excluded from any in-flight remote DELETE replay.
    public func runExclusive<T: Sendable>(_ work: @Sendable () async -> T) async -> T {
        await serializer.runExclusive(work)
    }

    public func enqueue(_ cleanup: PendingPushCleanup) throws(PushCleanupStorageFailure) {
        try validate(cleanup)
        guard !cleanup.isComplete else { return }
        let data = try encode(cleanup)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        try storage.save(data, account: cleanup.id)
    }

    public func pending() -> [PendingPushCleanup] {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let accounts = try? storage.listAccounts() else { return [] }
        var out: [PendingPushCleanup] = []
        for account in accounts {
            if let data = try? storage.load(account: account),
               let record = try? decode(data) {
                out.append(record)
            }
        }
        return out
    }

    public func hasPending() -> Bool {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let accounts = try? storage.listAccounts() else { return true }
        return !accounts.isEmpty
    }

    public func wipeAll() throws(PushCleanupStorageFailure) {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        try storage.wipeAll()
    }

    /// Supersedes any pending Core `DELETE` cleanup obligation for `(issuer, coreDeviceId)` once a
    /// fresh/restored Core subscription is confirmed active (e.g. after rollback or re-registration).
    @discardableResult
    public func supersedeCoreCleanup(issuer: String?, coreDeviceId: String) -> Int {
        guard TrustPolicy.canonicalNonNilUUID(coreDeviceId) else { return 0 }
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let accounts = try? storage.listAccounts() else { return 0 }
        var count = 0
        for account in accounts {
            guard let data = try? storage.load(account: account),
                  let loaded = try? decode(data) else { continue }
            let issuerMatches = issuer == nil || loaded.issuer == nil || loaded.issuer == issuer
            if loaded.corePending && loaded.coreDeviceId == coreDeviceId && issuerMatches {
                let updated = loaded.markCoreDone()
                if writeOrRemoveUnlocked(updated) {
                    count += 1
                }
            }
        }
        return count
    }

    /// Supersedes any pending Matrix `/pushers/set` (`kind: null`) cleanup obligation for
    /// `(homeserverOrigin, pushkey, appId)` once a fresh/restored pusher is confirmed active.
    @discardableResult
    public func supersedeMatrixCleanup(
        homeserverOrigin: String,
        pushkey: String,
        appId: String = ApnsPushSubscriptionPayload.defaultAppId
    ) -> Int {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let accounts = try? storage.listAccounts() else { return 0 }
        var count = 0
        for account in accounts {
            guard let data = try? storage.load(account: account),
                  let loaded = try? decode(data) else { continue }
            if loaded.matrixPending
                && loaded.matrixHomeserverOrigin == homeserverOrigin
                && loaded.pushkey == pushkey
                && loaded.appId == appId
            {
                let updated = loaded.markMatrixDone()
                if writeOrRemoveUnlocked(updated) {
                    count += 1
                }
            }
        }
        return count
    }

    /// Replays all pending cleanups serialized under the store's operation mutex.
    /// Handlers return `true` when the remote side confirmed deletion (or terminal
    /// `403`/`404`/`410`/`401 M_UNKNOWN_TOKEN`/retired issuer grant), or `false` on transient outage.
    public func replay(
        deleteCore: @escaping @Sendable (PendingPushCleanup) async -> Bool,
        deleteMatrix: @escaping @Sendable (PendingPushCleanup) async -> Bool,
        logoutMatrix: (@Sendable (PendingPushCleanup) async -> Bool)? = nil
    ) async -> Bool {
        await serializer.runExclusive { [self] in
            await self.replayLocked(deleteCore: deleteCore, deleteMatrix: deleteMatrix, logoutMatrix: logoutMatrix)
        }
    }

    /// Internal replay invoked when the caller already holds `runExclusive`.
    public func replayWhileExclusive(
        deleteCore: @Sendable (PendingPushCleanup) async -> Bool,
        deleteMatrix: @Sendable (PendingPushCleanup) async -> Bool,
        logoutMatrix: (@Sendable (PendingPushCleanup) async -> Bool)? = nil
    ) async -> Bool {
        await replayLocked(deleteCore: deleteCore, deleteMatrix: deleteMatrix, logoutMatrix: logoutMatrix)
    }

    private func replayLocked(
        deleteCore: @Sendable (PendingPushCleanup) async -> Bool,
        deleteMatrix: @Sendable (PendingPushCleanup) async -> Bool,
        logoutMatrix: (@Sendable (PendingPushCleanup) async -> Bool)?
    ) async -> Bool {
        let accounts: [String] = Self.gate.withLock {
            (try? storage.listAccounts()) ?? []
        }
        var allCleared = true
        let now = clockMs()

        for account in accounts {
            let beforeCore: PendingPushCleanup? = Self.gate.withLock {
                guard let data = try? storage.load(account: account) else { return nil }
                guard let loaded = try? decode(data) else {
                    try? storage.remove(account: account)
                    return nil
                }
                if loaded.isExpired(nowMs: now) || loaded.isComplete {
                    try? storage.remove(account: account)
                    return nil
                }
                return loaded
            }
            guard let initial = beforeCore else { continue }

            var coreCleared = !initial.corePending
            if initial.corePending {
                coreCleared = await deleteCore(initial)
                if coreCleared {
                    mergeAndPersist(id: initial.id, clearCore: true, clearMatrix: false, clearMatrixLogout: false)
                } else {
                    allCleared = false
                }
            }

            let beforeMatrix: PendingPushCleanup? = Self.gate.withLock {
                guard let data = try? storage.load(account: account),
                      let loaded = try? decode(data) else { return nil }
                if loaded.isExpired(nowMs: clockMs()) || loaded.isComplete {
                    try? storage.remove(account: account)
                    return nil
                }
                return loaded
            }
            guard let matrixCandidate = beforeMatrix else { continue }

            var matrixCleared = !matrixCandidate.matrixPending
            if matrixCandidate.matrixPending {
                matrixCleared = await deleteMatrix(matrixCandidate)
                if matrixCleared {
                    mergeAndPersist(id: matrixCandidate.id, clearCore: coreCleared, clearMatrix: true, clearMatrixLogout: false)
                } else {
                    allCleared = false
                }
            }

            let beforeLogout: PendingPushCleanup? = Self.gate.withLock {
                guard let data = try? storage.load(account: account),
                      let loaded = try? decode(data) else { return nil }
                if loaded.isExpired(nowMs: clockMs()) || loaded.isComplete {
                    try? storage.remove(account: account)
                    return nil
                }
                return loaded
            }
            if let logoutCandidate = beforeLogout, logoutCandidate.matrixLogoutPending {
                let logoutOk = await (logoutMatrix?(logoutCandidate) ?? false)
                if logoutOk {
                    mergeAndPersist(id: logoutCandidate.id, clearCore: coreCleared, clearMatrix: matrixCleared, clearMatrixLogout: true)
                } else {
                    allCleared = false
                }
            }
        }

        return allCleared && !hasPending()
    }

    private func mergeAndPersist(id: String, clearCore: Bool, clearMatrix: Bool, clearMatrixLogout: Bool) {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let data = try? storage.load(account: id),
              var current = try? decode(data) else { return }
        if clearCore && current.corePending {
            current = current.markCoreDone()
        }
        if clearMatrix && current.matrixPending {
            current = current.markMatrixDone()
        }
        if clearMatrixLogout && current.matrixLogoutPending {
            current = current.markMatrixLogoutDone()
        }
        _ = writeOrRemoveUnlocked(current)
    }

    private func writeOrRemoveUnlocked(_ record: PendingPushCleanup) -> Bool {
        if record.isComplete {
            return (try? storage.remove(account: record.id)) != nil
        }
        guard let data = try? encode(record) else { return false }
        return (try? storage.save(data, account: record.id)) != nil
    }

    private func validate(_ record: PendingPushCleanup) throws(PushCleanupStorageFailure) {
        guard !record.id.isEmpty, record.id.utf8.count == 64,
              ApnsPushSubscriptionPayload.isValidAppId(record.appId),
              !record.pushkey.isEmpty, record.pushkey.utf8.count <= 2048 else {
            throw .invalidEntry
        }
        if let dev = record.coreDeviceId, !TrustPolicy.canonicalNonNilUUID(dev) {
            throw .invalidEntry
        }
        if let origin = record.matrixHomeserverOrigin,
           (try? IssuerAdmission.validateOrigin(origin, loopback: loopback)) == nil {
            throw .invalidEntry
        }
    }

    private func encode(_ record: PendingPushCleanup) throws(PushCleanupStorageFailure) -> Data {
        var dict: [String: Any] = [
            "id": record.id,
            "appId": record.appId,
            "pushkey": record.pushkey,
            "corePending": record.corePending,
            "matrixPending": record.matrixPending,
            "matrixLogoutPending": record.matrixLogoutPending,
            "createdAtMs": record.createdAtMs,
        ]
        if let v = record.coreDeviceId { dict["coreDeviceId"] = v }
        if let v = record.issuer { dict["issuer"] = v }
        if let v = record.organisationId { dict["organisationId"] = v }
        if let v = record.matrixHomeserverOrigin { dict["matrixHomeserverOrigin"] = v }
        if let v = record.matrixAccessToken { dict["matrixAccessToken"] = v }
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys]),
              data.count <= Self.maxEntryBytes else {
            throw .invalidEntry
        }
        return data
    }

    private func decode(_ data: Data) throws(PushCleanupStorageFailure) -> PendingPushCleanup {
        guard !data.isEmpty, data.count <= Self.maxEntryBytes,
              let dict = (try? JSONSerialization.jsonObject(with: data, options: [])) as? [String: Any],
              let id = dict["id"] as? String,
              let appId = dict["appId"] as? String,
              let pushkey = dict["pushkey"] as? String,
              let corePending = dict["corePending"] as? Bool,
              let matrixPending = dict["matrixPending"] as? Bool,
              let createdAtNum = dict["createdAtMs"] as? NSNumber else {
            throw .invalidEntry
        }
        let record = PendingPushCleanup(
            id: id,
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: dict["coreDeviceId"] as? String,
            issuer: dict["issuer"] as? String,
            organisationId: dict["organisationId"] as? String,
            matrixHomeserverOrigin: dict["matrixHomeserverOrigin"] as? String,
            matrixAccessToken: dict["matrixAccessToken"] as? String,
            corePending: corePending,
            matrixPending: matrixPending,
            matrixLogoutPending: (dict["matrixLogoutPending"] as? Bool) ?? false,
            createdAtMs: createdAtNum.int64Value
        )
        try validate(record)
        return record
    }
}

/// Durable app-private push ownership snapshot persisted in Keychain so cold recovery reconstructs
/// pending APNs tokens, Core subscriptions, and Matrix pushers even after a crash.
public struct PersistedPushOwnership: Equatable, Sendable {
    public struct CoreRegistration: Equatable, Sendable {
        public let issuer: String
        public let deviceId: String
        public let token: String
        public let confirmed: Bool
        public init(issuer: String, deviceId: String, token: String, confirmed: Bool = false) {
            self.issuer = issuer
            self.deviceId = deviceId
            self.token = token
            self.confirmed = confirmed
        }
    }

    public struct MatrixPusher: Equatable, Sendable {
        public let homeserverOrigin: String
        public let pushkey: String
        public let appId: String
        public let accessToken: String
        public let deviceId: String
        public let organisationId: String
        public let canonicalIssuer: String
        public init(
            homeserverOrigin: String,
            pushkey: String,
            appId: String,
            accessToken: String,
            deviceId: String,
            organisationId: String,
            canonicalIssuer: String
        ) {
            self.homeserverOrigin = homeserverOrigin
            self.pushkey = pushkey
            self.appId = appId
            self.accessToken = accessToken
            self.deviceId = deviceId
            self.organisationId = organisationId
            self.canonicalIssuer = canonicalIssuer
        }
    }

    public struct PendingNotificationLogout: Equatable, Sendable {
        public let homeserverOrigin: String
        public let accessToken: String
        public let deviceId: String
        public let canonicalIssuer: String
        public let organisationId: String?
        public init(
            homeserverOrigin: String,
            accessToken: String,
            deviceId: String,
            canonicalIssuer: String,
            organisationId: String? = nil
        ) {
            self.homeserverOrigin = homeserverOrigin
            self.accessToken = accessToken
            self.deviceId = deviceId
            self.canonicalIssuer = canonicalIssuer
            self.organisationId = organisationId
        }
    }

    public var apnsDeviceToken: String?
    public var coreRegistration: CoreRegistration?
    public var matrixPusher: MatrixPusher?
    public var pendingNotificationLogouts: [PendingNotificationLogout]

    public init(
        apnsDeviceToken: String? = nil,
        coreRegistration: CoreRegistration? = nil,
        matrixPusher: MatrixPusher? = nil,
        pendingNotificationLogouts: [PendingNotificationLogout] = []
    ) {
        self.apnsDeviceToken = apnsDeviceToken
        self.coreRegistration = coreRegistration
        self.matrixPusher = matrixPusher
        self.pendingNotificationLogouts = pendingNotificationLogouts
    }
}

/// Keychain-backed store for `PersistedPushOwnership` (app-private access group, non-sync, DP Keychain).
public final class PushOwnershipStore: @unchecked Sendable {
    private static let account = "active-ownership"
    private let storage: any PushCleanupStorage
    private let lock = NSLock()

    public init(
        storage: any PushCleanupStorage = KeychainPushCleanupStorage(service: KeychainPushCleanupStorage.ownershipService)
    ) {
        self.storage = storage
    }

    public func load() -> PersistedPushOwnership {
        lock.lock()
        defer { lock.unlock() }
        guard let data = try? storage.load(account: Self.account),
              let dict = (try? JSONSerialization.jsonObject(with: data, options: [])) as? [String: Any] else {
            return PersistedPushOwnership()
        }
        let token = dict["apnsDeviceToken"] as? String
        var core: PersistedPushOwnership.CoreRegistration?
        if let c = dict["core"] as? [String: Any],
           let issuer = c["issuer"] as? String,
           let deviceId = c["deviceId"] as? String,
           let cToken = c["token"] as? String {
            core = .init(
                issuer: issuer,
                deviceId: deviceId,
                token: cToken,
                confirmed: (c["confirmed"] as? Bool) ?? false
            )
        }
        var matrix: PersistedPushOwnership.MatrixPusher?
        if let m = dict["matrix"] as? [String: Any],
           let origin = m["homeserverOrigin"] as? String,
           let pushkey = m["pushkey"] as? String,
           let appId = m["appId"] as? String,
           let access = m["accessToken"] as? String,
           let deviceId = m["deviceId"] as? String,
           let orgId = m["organisationId"] as? String,
           let issuer = m["canonicalIssuer"] as? String {
            matrix = .init(
                homeserverOrigin: origin,
                pushkey: pushkey,
                appId: appId,
                accessToken: access,
                deviceId: deviceId,
                organisationId: orgId,
                canonicalIssuer: issuer
            )
        }
        var pendingLogouts: [PersistedPushOwnership.PendingNotificationLogout] = []
        if let arr = dict["pendingNotificationLogouts"] as? [[String: Any]] {
            for item in arr {
                guard let origin = item["homeserverOrigin"] as? String,
                      let access = item["accessToken"] as? String,
                      let deviceId = item["deviceId"] as? String,
                      let issuer = item["canonicalIssuer"] as? String else { continue }
                pendingLogouts.append(.init(
                    homeserverOrigin: origin,
                    accessToken: access,
                    deviceId: deviceId,
                    canonicalIssuer: issuer,
                    organisationId: item["organisationId"] as? String
                ))
            }
        }
        return PersistedPushOwnership(
            apnsDeviceToken: token,
            coreRegistration: core,
            matrixPusher: matrix,
            pendingNotificationLogouts: pendingLogouts
        )
    }

    public func save(_ ownership: PersistedPushOwnership) throws(PushCleanupStorageFailure) {
        var dict: [String: Any] = [:]
        if let token = ownership.apnsDeviceToken {
            dict["apnsDeviceToken"] = token
        }
        if let c = ownership.coreRegistration {
            dict["core"] = [
                "issuer": c.issuer,
                "deviceId": c.deviceId,
                "token": c.token,
                "confirmed": c.confirmed,
            ]
        }
        if let m = ownership.matrixPusher {
            dict["matrix"] = [
                "homeserverOrigin": m.homeserverOrigin,
                "pushkey": m.pushkey,
                "appId": m.appId,
                "accessToken": m.accessToken,
                "deviceId": m.deviceId,
                "organisationId": m.organisationId,
                "canonicalIssuer": m.canonicalIssuer,
            ]
        }
        if !ownership.pendingNotificationLogouts.isEmpty {
            dict["pendingNotificationLogouts"] = ownership.pendingNotificationLogouts.map { item -> [String: Any] in
                var entry: [String: Any] = [
                    "homeserverOrigin": item.homeserverOrigin,
                    "accessToken": item.accessToken,
                    "deviceId": item.deviceId,
                    "canonicalIssuer": item.canonicalIssuer,
                ]
                if let orgId = item.organisationId {
                    entry["organisationId"] = orgId
                }
                return entry
            }
        }
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys]) else {
            throw .invalidEntry
        }
        lock.lock()
        defer { lock.unlock() }
        try storage.save(data, account: Self.account)
    }

    public func wipeAll() throws(PushCleanupStorageFailure) {
        lock.lock()
        defer { lock.unlock() }
        try storage.wipeAll()
    }
}
