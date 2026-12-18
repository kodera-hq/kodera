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
        createdAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.id = id ?? Self.deterministicId(
            appId: appId,
            pushkey: pushkey,
            coreDeviceId: coreDeviceId,
            issuer: issuer,
            matrixHomeserverOrigin: matrixHomeserverOrigin
        )
        self.appId = appId
        self.pushkey = pushkey
        self.coreDeviceId = coreDeviceId
        self.issuer = issuer
        self.organisationId = organisationId
        self.matrixHomeserverOrigin = matrixHomeserverOrigin
        self.matrixAccessToken = matrixAccessToken
        self.corePending = corePending ?? (coreDeviceId != nil)
        self.matrixPending = matrixPending ?? (matrixHomeserverOrigin != nil && matrixAccessToken != nil)
        self.createdAtMs = createdAtMs
    }

    public var isComplete: Bool { !corePending && !matrixPending }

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
            matrixAccessToken: nil,
            corePending: corePending,
            matrixPending: false,
            createdAtMs: createdAtMs
        )
    }

    public static func deterministicId(
        appId: String,
        pushkey: String,
        coreDeviceId: String?,
        issuer: String?,
        matrixHomeserverOrigin: String?
    ) -> String {
        let joined = [
            appId,
            pushkey,
            coreDeviceId ?? "",
            issuer ?? "",
            matrixHomeserverOrigin ?? "",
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

/// Keychain-backed storage for pending push cleanup records:
/// `AfterFirstUnlockThisDeviceOnly`, non-synchronizable, Data Protection Keychain.
public struct KeychainPushCleanupStorage: PushCleanupStorage {
    public static let service = "io.kodera.app.push.cleanup"
    public let service: String

    public init(service: String = KeychainPushCleanupStorage.service) {
        self.service = service
    }

    public func baseQuery(account: String? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: true,
        ]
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
        let updated = SecItemUpdate(query as CFDictionary, attrs as CFDictionary)
        if updated == errSecSuccess { return }
        guard updated == errSecItemNotFound else { throw .keychain(updated) }
        let added = SecItemAdd(query.merging(attrs) { $1 } as CFDictionary, nil)
        guard added == errSecSuccess else { throw .keychain(added) }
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

    public init() {}

    public func listAccounts() throws(PushCleanupStorageFailure) -> [String] {
        lock.withLock { entries.keys.sorted() }
    }

    public func load(account: String) throws(PushCleanupStorageFailure) -> Data? {
        lock.withLock { entries[account] }
    }

    public func save(_ data: Data, account: String) throws(PushCleanupStorageFailure) {
        lock.withLock { entries[account] = data }
    }

    public func remove(account: String) throws(PushCleanupStorageFailure) {
        _ = lock.withLock { entries.removeValue(forKey: account) }
    }

    public func wipeAll() throws(PushCleanupStorageFailure) {
        lock.withLock { entries.removeAll() }
    }
}

/// Durable, serialized cleanup queue for Core push subscriptions and Matrix pushers.
///
/// Guarantees:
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

    public init(
        storage: any PushCleanupStorage = KeychainPushCleanupStorage(),
        loopback: LoopbackPolicy = .refuse,
        clockMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.storage = storage
        self.loopback = loopback
        self.clockMs = clockMs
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

    /// Replays all pending cleanups. Handlers return `true` when the remote side confirmed deletion
    /// (or terminal `403`/`404`/`410`/`401 M_UNKNOWN_TOKEN`), or `false` on transient outage.
    public func replay(
        deleteCore: @Sendable (PendingPushCleanup) async -> Bool,
        deleteMatrix: @Sendable (PendingPushCleanup) async -> Bool
    ) async -> Bool {
        let accounts: [String] = Self.gate.withLock {
            (try? storage.listAccounts()) ?? []
        }
        var allCleared = true
        let now = clockMs()

        for account in accounts {
            // Re-read under gate before Core leg so concurrent supersessions are observed.
            let beforeCore: PendingPushCleanup? = Self.gate.withLock {
                guard let data = try? storage.load(account: account) else { return nil }
                guard let loaded = try? decode(data) else {
                    // Permanently corrupted entry: purge so it cannot wedge sign-out forever.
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
                    mergeAndPersist(id: initial.id, clearCore: true, clearMatrix: false)
                } else {
                    allCleared = false
                }
            }

            // Re-read under gate before Matrix leg so concurrent supersedeMatrixCleanup is observed!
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

            if matrixCandidate.matrixPending {
                let matrixCleared = await deleteMatrix(matrixCandidate)
                if matrixCleared {
                    mergeAndPersist(id: matrixCandidate.id, clearCore: coreCleared, clearMatrix: true)
                } else {
                    allCleared = false
                }
            }
        }

        return allCleared && !hasPending()
    }

    private func mergeAndPersist(id: String, clearCore: Bool, clearMatrix: Bool) {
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
            createdAtMs: createdAtNum.int64Value
        )
        try validate(record)
        return record
    }
}
