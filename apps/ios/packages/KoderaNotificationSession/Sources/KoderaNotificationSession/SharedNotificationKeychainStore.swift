import CryptoKit
import Foundation
import KoderaDomainCore
import Security

public enum NotificationKeychainFailure: Error, Equatable, Sendable {
    case keychain(OSStatus)
    case invalidRecord
    case claimedForSignOut
}

/// Snapshot returned by `claimForSignOut`: `record` is the persisted claimed record (with tokens
/// and hints wiped from shared Keychain), while `previousAccessToken` / `previousDeviceId` remain
/// in memory solely so the main app can revoke the `.notifications` Matrix device before teardown.
public struct ClaimedNotificationSession: Equatable, Sendable {
    public let record: NotificationSessionRecord
    public let previousAccessToken: String?
    public let previousDeviceId: String?

    public init(
        record: NotificationSessionRecord,
        previousAccessToken: String?,
        previousDeviceId: String?
    ) {
        self.record = record
        self.previousAccessToken = previousAccessToken
        self.previousDeviceId = previousDeviceId
    }
}

/// Extension-safe shared session store (`IC-9` + `IC-10`) bridging the main app and
/// `KoderaNotificationService`.
public protocol NotificationSessionStore: Sendable {
    func loadAll() throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    func load(recordKey: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord?
    func loadAll(issuer: String) throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    func hasAnyRecords() throws(NotificationKeychainFailure) -> Bool
    /// Saves `record`. Refuses to overwrite an existing record with `claimedForSignOut == true`
    /// unless `allowReplacingClaimed == true` (used only when provisioning a fresh post-sign-out session).
    func save(_ record: NotificationSessionRecord, allowReplacingClaimed: Bool) throws(NotificationKeychainFailure)
    /// Atomic compare-and-swap used by the NSE for token rotation and `needsReexchange` marking.
    /// Returns `nil` without writing if the record was claimed, deleted, replaced, or its generation changed.
    @discardableResult
    func compareAndSwap(
        recordKey: String,
        expectedDeviceId: String,
        expectedGeneration: UInt64,
        transform: @Sendable (NotificationSessionRecord) throws(NotificationKeychainFailure) -> NotificationSessionRecord
    ) throws(NotificationKeychainFailure) -> NotificationSessionRecord?
    /// Atomic `IC-10` claim-before-sign-out: marks matching shared record(s) `claimedForSignOut = true`
    /// and wipes stored tokens & room hints BEFORE the main app signs out `app` and `notifications` devices.
    @discardableResult
    func claimForSignOut(issuer: String?, nonce: String) throws(NotificationKeychainFailure) -> [ClaimedNotificationSession]
    func clear(issuer: String) throws(NotificationKeychainFailure)
    func clear(recordKey: String) throws(NotificationKeychainFailure)
    func clearAll() throws(NotificationKeychainFailure)
}

public extension NotificationSessionStore {
    func save(_ record: NotificationSessionRecord) throws(NotificationKeychainFailure) {
        try save(record, allowReplacingClaimed: false)
    }
}

/// Keychain-backed shared store for `KoderaNotificationService` (`IC-9`).
///
/// Exact Keychain attributes:
/// - `kSecAttrAccessGroup`: `"<AppIdentifierPrefix>io.kodera.app.notifications"` resolved at runtime
///   from `Info.plist` `KoderaAppIdentifierPrefix` (zero hardcoded Team IDs, zero app groups!)
/// - `kSecAttrService`: `"io.kodera.app.notifications.session"`
/// - `kSecAttrAccessible`: `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`
/// - `kSecAttrSynchronizable`: `kCFBooleanFalse`
/// - `kSecUseDataProtectionKeychain`: `true`
public final class SharedNotificationKeychainStore: NotificationSessionStore, @unchecked Sendable {
    public static let service = "io.kodera.app.notifications.session"
    public static let accessGroupSuffix = KeychainAccessGroupResolver.notificationsSharedSuffix

    private static let gate = NSLock()
    private static let maxDuplicateRetries = 3

    public let service: String
    public let accessGroup: String?
    public let loopback: LoopbackPolicy

    public init(
        service: String = SharedNotificationKeychainStore.service,
        accessGroup: String? = KeychainAccessGroupResolver.notificationsSharedAccessGroup,
        loopback: LoopbackPolicy = .refuse
    ) {
        self.service = service
        self.accessGroup = accessGroup
        self.loopback = loopback
    }

    public convenience init(
        service: String = SharedNotificationKeychainStore.service,
        bundle: Bundle,
        loopback: LoopbackPolicy = .refuse
    ) {
        self.init(
            service: service,
            accessGroup: KeychainAccessGroupResolver.resolve(suffix: Self.accessGroupSuffix, bundle: bundle),
            loopback: loopback
        )
    }

    /// Deterministic base64url(SHA-256(recordKey)) Keychain account key.
    public static func accountName(forRecordKey recordKey: String) -> String {
        let digest = Data(SHA256.hash(data: Data(recordKey.utf8)))
        return digest.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    public static func accountName(
        canonicalIssuer: String,
        subject: String,
        homeserverOrigin: String
    ) -> String {
        accountName(
            forRecordKey: NotificationSessionRecord.makeRecordKey(
                canonicalIssuer: canonicalIssuer,
                subject: subject,
                homeserverOrigin: homeserverOrigin
            )
        )
    }

    /// Base identity query for this shared Keychain service (exposed for unit verification of `IC-9`).
    public func queryAttributes(account: String? = nil) -> [String: Any] {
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

    /// Write/update attributes enforcing `AfterFirstUnlockThisDeviceOnly` (exposed for `IC-9` tests).
    public func writeAttributes(data: Data) -> [String: Any] {
        [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
    }

    public func loadAll() throws(NotificationKeychainFailure) -> [NotificationSessionRecord] {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        return try loadAllUnlocked()
    }

    public func load(recordKey: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        return try loadUnlocked(account: Self.accountName(forRecordKey: recordKey))
    }

    public func loadAll(issuer: String) throws(NotificationKeychainFailure) -> [NotificationSessionRecord] {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        return try loadAllUnlocked().filter { $0.canonicalIssuer == issuer }
    }

    public func hasAnyRecords() throws(NotificationKeychainFailure) -> Bool {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        return try !listAccountsUnlocked().isEmpty
    }

    public func save(_ record: NotificationSessionRecord, allowReplacingClaimed: Bool = false)
        throws(NotificationKeychainFailure)
    {
        try record.validate(loopback: loopback)
        let account = Self.accountName(forRecordKey: record.recordKey)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        var toStore = record
        if let existing = try loadUnlocked(account: account) {
            if existing.claimedForSignOut && !allowReplacingClaimed {
                throw .claimedForSignOut
            }
            if toStore.recordGeneration <= existing.recordGeneration {
                toStore = try toStore.withGeneration(existing.recordGeneration &+ 1)
            }
        }
        let data = try toStore.encoded(loopback: loopback)
        try saveRawUnlocked(data, account: account)
    }

    @discardableResult
    public func compareAndSwap(
        recordKey: String,
        expectedDeviceId: String,
        expectedGeneration: UInt64,
        transform: @Sendable (NotificationSessionRecord) throws(NotificationKeychainFailure) -> NotificationSessionRecord
    ) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        let account = Self.accountName(forRecordKey: recordKey)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        guard let current = try loadUnlocked(account: account),
              current.role == .notifications,
              !current.claimedForSignOut,
              current.deviceId == expectedDeviceId,
              current.recordGeneration == expectedGeneration else {
            return nil
        }
        var updated = try transform(current)
        if updated.recordGeneration <= current.recordGeneration {
            updated = try updated.withGeneration(current.recordGeneration &+ 1)
        }
        let data = try updated.encoded(loopback: loopback)
        try saveRawUnlocked(data, account: account)
        return updated
    }

    @discardableResult
    public func claimForSignOut(issuer: String?, nonce: String = UUID().uuidString.lowercased())
        throws(NotificationKeychainFailure) -> [ClaimedNotificationSession]
    {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        let accounts = try listAccountsUnlocked()
        var claimedRecords: [ClaimedNotificationSession] = []
        for account in accounts {
            let existing: NotificationSessionRecord
            do throws(NotificationKeychainFailure) {
                guard let loaded = try loadUnlocked(account: account) else { continue }
                existing = loaded
            } catch {
                if case .invalidRecord = error {
                    // Corrupt entry cannot carry a valid issuer; if claiming globally, delete it cleanly.
                    if issuer == nil {
                        try deleteUnlocked(account: account)
                    }
                    continue
                }
                throw error
            }
            if let issuer, existing.canonicalIssuer != issuer {
                continue
            }
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            let data = try claimed.encoded(loopback: loopback)
            try saveRawUnlocked(data, account: account)
            claimedRecords.append(
                ClaimedNotificationSession(
                    record: claimed,
                    previousAccessToken: existing.accessToken,
                    previousDeviceId: existing.deviceId
                )
            )
        }
        return claimedRecords
    }

    public func clear(issuer: String) throws(NotificationKeychainFailure) {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        let accounts = try listAccountsUnlocked()
        for account in accounts {
            do throws(NotificationKeychainFailure) {
                guard let loaded = try loadUnlocked(account: account) else { continue }
                if loaded.canonicalIssuer == issuer {
                    try deleteUnlocked(account: account)
                }
            } catch {
                if case .invalidRecord = error { continue }
                throw error
            }
        }
    }

    public func clear(recordKey: String) throws(NotificationKeychainFailure) {
        let account = Self.accountName(forRecordKey: recordKey)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        try deleteUnlocked(account: account)
    }

    public func clearAll() throws(NotificationKeychainFailure) {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        let status = SecItemDelete(queryAttributes(account: nil) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw .keychain(status)
        }
    }

    private func deleteUnlocked(account: String) throws(NotificationKeychainFailure) {
        let status = SecItemDelete(queryAttributes(account: account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw .keychain(status)
        }
    }

    private func loadUnlocked(account: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        var request = queryAttributes(account: account)
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let data = result as? Data else { throw .keychain(errSecDecode) }
        return try NotificationSessionRecord.decoded(from: data, loopback: loopback)
    }

    private func listAccountsUnlocked() throws(NotificationKeychainFailure) -> [String] {
        var request = queryAttributes(account: nil)
        request[kSecReturnAttributes as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let rows = result as? [[String: Any]] else { throw .keychain(errSecDecode) }
        return rows.compactMap { $0[kSecAttrAccount as String] as? String }.sorted()
    }

    private func loadAllUnlocked() throws(NotificationKeychainFailure) -> [NotificationSessionRecord] {
        var records: [NotificationSessionRecord] = []
        for account in try listAccountsUnlocked() {
            if let record = try? loadUnlocked(account: account) {
                records.append(record)
            }
        }
        return records
    }

    private func saveRawUnlocked(_ data: Data, account: String) throws(NotificationKeychainFailure) {
        let query = queryAttributes(account: account)
        let attrs = writeAttributes(data: data)
        var lastStatus: OSStatus = errSecSuccess
        for _ in 0..<Self.maxDuplicateRetries {
            let updated = SecItemUpdate(query as CFDictionary, attrs as CFDictionary)
            if updated == errSecSuccess { return }
            if updated != errSecItemNotFound {
                throw .keychain(updated)
            }
            let added = SecItemAdd(query.merging(attrs) { $1 } as CFDictionary, nil)
            if added == errSecSuccess { return }
            lastStatus = added
            if added != errSecDuplicateItem {
                throw .keychain(added)
            }
            // Cross-process creation race: loop and update the item the peer process just inserted.
        }
        throw .keychain(lastStatus)
    }
}

/// Thread-safe in-memory store for host unit tests and AppTests.
public final class InMemoryNotificationSessionStore: NotificationSessionStore, @unchecked Sendable {
    private let lock = NSLock()
    private let loopback: LoopbackPolicy
    private var records: [String: Data] = [:]
    private var injectedFailure: NotificationKeychainFailure?
    private var injectedClearFailure: NotificationKeychainFailure?

    public init(loopback: LoopbackPolicy = .admitForDevelopment) {
        self.loopback = loopback
    }

    public func setInjectedFailure(_ failure: NotificationKeychainFailure?) {
        lock.withLock { injectedFailure = failure }
    }

    public func setInjectedClearFailure(_ failure: NotificationKeychainFailure?) {
        lock.withLock { injectedClearFailure = failure }
    }

    public func loadAll() throws(NotificationKeychainFailure) -> [NotificationSessionRecord] {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        var list: [NotificationSessionRecord] = []
        for key in records.keys.sorted() {
            if let data = records[key], let record = try? NotificationSessionRecord.decoded(from: data, loopback: loopback) {
                list.append(record)
            }
        }
        return list
    }

    public func load(recordKey: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        let key = SharedNotificationKeychainStore.accountName(forRecordKey: recordKey)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        guard let data = records[key] else { return nil }
        return try NotificationSessionRecord.decoded(from: data, loopback: loopback)
    }

    public func loadAll(issuer: String) throws(NotificationKeychainFailure) -> [NotificationSessionRecord] {
        try loadAll().filter { $0.canonicalIssuer == issuer }
    }

    public func hasAnyRecords() throws(NotificationKeychainFailure) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        return !records.isEmpty
    }

    public func save(_ record: NotificationSessionRecord, allowReplacingClaimed: Bool = false)
        throws(NotificationKeychainFailure)
    {
        try record.validate(loopback: loopback)
        let key = SharedNotificationKeychainStore.accountName(forRecordKey: record.recordKey)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        var toStore = record
        if let existingData = records[key],
           let existing = try? NotificationSessionRecord.decoded(from: existingData, loopback: loopback) {
            if existing.claimedForSignOut && !allowReplacingClaimed {
                throw .claimedForSignOut
            }
            if toStore.recordGeneration <= existing.recordGeneration {
                toStore = try toStore.withGeneration(existing.recordGeneration &+ 1)
            }
        }
        records[key] = try toStore.encoded(loopback: loopback)
    }

    @discardableResult
    public func compareAndSwap(
        recordKey: String,
        expectedDeviceId: String,
        expectedGeneration: UInt64,
        transform: @Sendable (NotificationSessionRecord) throws(NotificationKeychainFailure) -> NotificationSessionRecord
    ) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        let key = SharedNotificationKeychainStore.accountName(forRecordKey: recordKey)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        guard let raw = records[key],
              let current = try? NotificationSessionRecord.decoded(from: raw, loopback: loopback),
              current.role == .notifications,
              !current.claimedForSignOut,
              current.deviceId == expectedDeviceId,
              current.recordGeneration == expectedGeneration else {
            return nil
        }
        var updated = try transform(current)
        if updated.recordGeneration <= current.recordGeneration {
            updated = try updated.withGeneration(current.recordGeneration &+ 1)
        }
        records[key] = try updated.encoded(loopback: loopback)
        return updated
    }

    @discardableResult
    public func claimForSignOut(issuer: String?, nonce: String = UUID().uuidString.lowercased())
        throws(NotificationKeychainFailure) -> [ClaimedNotificationSession]
    {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        var out: [ClaimedNotificationSession] = []
        for key in records.keys.sorted() {
            guard let raw = records[key],
                  let existing = try? NotificationSessionRecord.decoded(from: raw, loopback: loopback) else {
                continue
            }
            if let issuer, existing.canonicalIssuer != issuer {
                continue
            }
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            records[key] = try claimed.encoded(loopback: loopback)
            out.append(
                ClaimedNotificationSession(
                    record: claimed,
                    previousAccessToken: existing.accessToken,
                    previousDeviceId: existing.deviceId
                )
            )
        }
        return out
    }

    public func clear(issuer: String) throws(NotificationKeychainFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedClearFailure ?? injectedFailure { throw failure }
        for key in Array(records.keys) {
            if let raw = records[key],
               let existing = try? NotificationSessionRecord.decoded(from: raw, loopback: loopback),
               existing.canonicalIssuer == issuer {
                records.removeValue(forKey: key)
            }
        }
    }

    public func clear(recordKey: String) throws(NotificationKeychainFailure) {
        let key = SharedNotificationKeychainStore.accountName(forRecordKey: recordKey)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedClearFailure ?? injectedFailure { throw failure }
        records.removeValue(forKey: key)
    }

    public func clearAll() throws(NotificationKeychainFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedClearFailure ?? injectedFailure { throw failure }
        records.removeAll()
    }
}
