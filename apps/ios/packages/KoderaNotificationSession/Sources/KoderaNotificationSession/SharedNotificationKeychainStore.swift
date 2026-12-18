import CryptoKit
import Foundation
import KoderaDomainCore
import Security

public enum NotificationKeychainFailure: Error, Equatable, Sendable {
    case keychain(OSStatus)
    case invalidRecord
    case claimedForSignOut
}

/// Extension-safe shared session store (`IC-9` + `IC-10`) bridging the main app and
/// `KoderaNotificationService`.
public protocol NotificationSessionStore: Sendable {
    func loadAll() throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    func load(issuer: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord?
    func save(_ record: NotificationSessionRecord) throws(NotificationKeychainFailure)
    /// Atomic `IC-10` claim-before-sign-out: marks matching shared record(s) `claimedForSignOut = true`
    /// and clears refresh token / room hints BEFORE the main app signs out `app` and `notifications` devices.
    @discardableResult
    func claimForSignOut(issuer: String?, nonce: String) throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    func clear(issuer: String) throws(NotificationKeychainFailure)
    func clearAll() throws(NotificationKeychainFailure)
}

/// Keychain-backed shared store for `KoderaNotificationService` (`IC-9`).
///
/// Exact Keychain attributes:
/// - `kSecAttrAccessGroup`: `"<AppIdentifierPrefix>io.kodera.app.notifications"` (zero app groups!)
/// - `kSecAttrService`: `"io.kodera.app.notifications.session"`
/// - `kSecAttrAccessible`: `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`
/// - `kSecAttrSynchronizable`: `kCFBooleanFalse`
/// - `kSecUseDataProtectionKeychain`: `true`
public final class SharedNotificationKeychainStore: NotificationSessionStore, @unchecked Sendable {
    public static let service = "io.kodera.app.notifications.session"
    public static let accessGroupSuffix = "io.kodera.app.notifications"
    public static let defaultTeamPrefix = "UF5852SF57."
    public static let defaultAccessGroup = defaultTeamPrefix + accessGroupSuffix

    private static let gate = NSLock()

    public let service: String
    public let accessGroup: String?
    public let loopback: LoopbackPolicy

    public init(
        service: String = SharedNotificationKeychainStore.service,
        accessGroup: String? = SharedNotificationKeychainStore.defaultAccessGroup,
        loopback: LoopbackPolicy = .refuse
    ) {
        self.service = service
        self.accessGroup = accessGroup
        self.loopback = loopback
    }

    /// Deterministic base64url(SHA-256(issuer)) Keychain account key.
    public static func accountName(for issuer: String) -> String {
        let digest = Data(SHA256.hash(data: Data(issuer.utf8)))
        return digest.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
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

    public func load(issuer: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        return try loadUnlocked(account: Self.accountName(for: issuer))
    }

    public func save(_ record: NotificationSessionRecord) throws(NotificationKeychainFailure) {
        let data = try record.encoded(loopback: loopback)
        let account = Self.accountName(for: record.canonicalIssuer)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        try saveRawUnlocked(data, account: account)
    }

    @discardableResult
    public func claimForSignOut(issuer: String?, nonce: String = UUID().uuidString.lowercased())
        throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        if let issuer {
            let account = Self.accountName(for: issuer)
            guard let existing = try loadUnlocked(account: account) else { return [] }
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            let data = try claimed.encoded(loopback: loopback)
            try saveRawUnlocked(data, account: account)
            return [claimed]
        }
        let accounts = try listAccountsUnlocked()
        var claimedRecords: [NotificationSessionRecord] = []
        for account in accounts {
            guard let existing = try loadUnlocked(account: account) else { continue }
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            let data = try claimed.encoded(loopback: loopback)
            try saveRawUnlocked(data, account: account)
            claimedRecords.append(claimed)
        }
        return claimedRecords
    }

    public func clear(issuer: String) throws(NotificationKeychainFailure) {
        let account = Self.accountName(for: issuer)
        Self.gate.lock()
        defer { Self.gate.unlock() }
        let status = SecItemDelete(queryAttributes(account: account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw .keychain(status)
        }
    }

    public func clearAll() throws(NotificationKeychainFailure) {
        Self.gate.lock()
        defer { Self.gate.unlock() }
        let status = SecItemDelete(queryAttributes(account: nil) as CFDictionary)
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
        let updated = SecItemUpdate(query as CFDictionary, attrs as CFDictionary)
        if updated == errSecSuccess { return }
        guard updated == errSecItemNotFound else { throw .keychain(updated) }
        let added = SecItemAdd(query.merging(attrs) { $1 } as CFDictionary, nil)
        guard added == errSecSuccess else { throw .keychain(added) }
    }
}

/// Thread-safe in-memory store for host unit tests and AppTests.
public final class InMemoryNotificationSessionStore: NotificationSessionStore, @unchecked Sendable {
    private let lock = NSLock()
    private let loopback: LoopbackPolicy
    private var records: [String: Data] = [:]
    private var injectedFailure: NotificationKeychainFailure?

    public init(loopback: LoopbackPolicy = .admitForDevelopment) {
        self.loopback = loopback
    }

    public func setInjectedFailure(_ failure: NotificationKeychainFailure?) {
        lock.withLock { injectedFailure = failure }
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

    public func load(issuer: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord? {
        let key = SharedNotificationKeychainStore.accountName(for: issuer)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        guard let data = records[key] else { return nil }
        return try NotificationSessionRecord.decoded(from: data, loopback: loopback)
    }

    public func save(_ record: NotificationSessionRecord) throws(NotificationKeychainFailure) {
        let data = try record.encoded(loopback: loopback)
        let key = SharedNotificationKeychainStore.accountName(for: record.canonicalIssuer)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        records[key] = data
    }

    @discardableResult
    public func claimForSignOut(issuer: String?, nonce: String = UUID().uuidString.lowercased())
        throws(NotificationKeychainFailure) -> [NotificationSessionRecord]
    {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        if let issuer {
            let key = SharedNotificationKeychainStore.accountName(for: issuer)
            guard let raw = records[key] else { return [] }
            let existing = try NotificationSessionRecord.decoded(from: raw, loopback: loopback)
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            records[key] = try claimed.encoded(loopback: loopback)
            return [claimed]
        }
        var out: [NotificationSessionRecord] = []
        for key in records.keys.sorted() {
            guard let raw = records[key],
                  let existing = try? NotificationSessionRecord.decoded(from: raw, loopback: loopback) else {
                continue
            }
            let claimed = try existing.withClaimedForSignOut(nonce: nonce)
            records[key] = try claimed.encoded(loopback: loopback)
            out.append(claimed)
        }
        return out
    }

    public func clear(issuer: String) throws(NotificationKeychainFailure) {
        let key = SharedNotificationKeychainStore.accountName(for: issuer)
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        records.removeValue(forKey: key)
    }

    public func clearAll() throws(NotificationKeychainFailure) {
        lock.lock()
        defer { lock.unlock() }
        if let failure = injectedFailure { throw failure }
        records.removeAll()
    }
}
