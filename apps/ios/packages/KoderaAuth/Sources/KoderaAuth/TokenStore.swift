import Foundation
import KoderaDomain
import Security

public enum TokenStoreFailure: Error, Equatable, Sendable {
    case keychain(OSStatus)
}

/// Where the serialised grant lives between launches.
public protocol TokenStore: Sendable {
    func load() throws(TokenStoreFailure) -> Data?
    func save(_ data: Data) throws(TokenStoreFailure)
    func wipe() throws(TokenStoreFailure)
}

/// Tests and previews only: nothing survives the process.
public final class InMemoryTokenStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    public init(_ data: Data? = nil) { self.data = data }
    public func load() throws(TokenStoreFailure) -> Data? { lock.withLock { data } }
    public func save(_ data: Data) throws(TokenStoreFailure) { lock.withLock { self.data = data } }
    public func wipe() throws(TokenStoreFailure) { lock.withLock { data = nil } }
}

/// One generic-password item, readable after the first unlock, bound to this device: it is never
/// synchronised to iCloud Keychain and never restored onto another device from a backup.
public struct KeychainTokenStore: TokenStore {
    public let service: String
    public let account: String
    public let accessGroup: String?

    public init(
        service: String = "io.kodera.app.session",
        account: String = "core",
        accessGroup: String? = KeychainAccessGroupResolver.appPrivateAccessGroup
    ) {
        self.service = service
        self.account = account
        self.accessGroup = accessGroup
    }

    /// The item's identity. `kSecUseDataProtectionKeychain` makes macOS honour the same attributes as iOS.
    public var query: [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: true,
        ]
        if let accessGroup {
            q[kSecAttrAccessGroup as String] = accessGroup
        }
        return q
    }

    /// What `save` writes over an existing item: the grant and its accessibility, nothing else.
    func updateAttributes(_ data: Data) -> [String: Any] {
        [kSecValueData as String: data,
         kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
    }

    func addAttributes(_ data: Data) -> [String: Any] {
        query.merging(updateAttributes(data)) { $1 }
    }

    public func load() throws(TokenStoreFailure) -> Data? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let data = result as? Data else { throw .keychain(errSecDecode) }
        return data
    }

    /// Updates the item in place, and adds it only when there is none: a rotated grant never passes
    /// through a moment with no item, where a crash would lose the session.
    public func save(_ data: Data) throws(TokenStoreFailure) {
        let updated = SecItemUpdate(query as CFDictionary, updateAttributes(data) as CFDictionary)
        if updated == errSecSuccess { return }
        guard updated == errSecItemNotFound else { throw .keychain(updated) }
        let added = SecItemAdd(addAttributes(data) as CFDictionary, nil)
        if added == errSecSuccess { return }
        if added == errSecDuplicateItem {
            let retried = SecItemUpdate(query as CFDictionary, updateAttributes(data) as CFDictionary)
            guard retried == errSecSuccess else { throw .keychain(retried) }
            return
        }
        throw .keychain(added)
    }

    static func accounts(
        in service: String,
        accessGroup: String? = KeychainAccessGroupResolver.appPrivateAccessGroup
    ) throws(TokenStoreFailure) -> [String] {
        var request = Self(service: service, accessGroup: accessGroup).query
        request.removeValue(forKey: kSecAttrAccount as String)
        request[kSecReturnAttributes as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        guard status == errSecSuccess else { throw .keychain(status) }
        guard let rows = result as? [[String: Any]] else { throw .keychain(errSecDecode) }
        return rows.compactMap { $0[kSecAttrAccount as String] as? String }
    }

    static func wipeService(
        _ service: String,
        accessGroup: String? = KeychainAccessGroupResolver.appPrivateAccessGroup
    ) throws(TokenStoreFailure) {
        var request = Self(service: service, accessGroup: accessGroup).query
        request.removeValue(forKey: kSecAttrAccount as String)
        let status = SecItemDelete(request as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw .keychain(status) }
    }

    public func wipe() throws(TokenStoreFailure) {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw .keychain(status) }
    }
}
