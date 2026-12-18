import Foundation
import KoderaDomain
import Security
import CryptoKit
import Darwin

public struct ConfidentialKeychainFailure: Error, Sendable {
    public let status: OSStatus
    public init(_ status: OSStatus) { self.status = status }
}

/// Implementations must honour device-only, non-synchronising custody. Nil means permanent absence;
/// interaction-not-allowed must be thrown, never converted into absence.
public protocol ConfidentialKeychainBackend: Sendable {
    func read(_ alias: String) throws -> Data?
    func write(_ data: Data, alias: String) throws
    func delete(_ alias: String) throws
    func aliases(prefix: String) throws -> [String]
    func createSecureEnclaveKey(_ alias: String) throws
    func wrap(_ data: Data, keyAlias: String) throws -> Data
    func unwrap(_ data: Data, keyAlias: String) throws -> Data
    func deleteKey(_ alias: String) throws
    func keyExists(_ alias: String) throws -> Bool
    func keyAliases(prefix: String) throws -> [String]
}

public struct ConfidentialSystemKeychainBackend: ConfidentialKeychainBackend {
    public let accessGroup: String?

    public init(accessGroup: String? = KeychainAccessGroupResolver.appPrivateAccessGroup) {
        self.accessGroup = accessGroup
    }

    public func queryAttributes(alias: String) -> [String: Any] {
        query(alias)
    }

    private func query(_ alias: String) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: ConfidentialVaultNamespace.keychainService,
            kSecAttrAccount as String: alias,
            kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true,
        ]
        if let accessGroup {
            q[kSecAttrAccessGroup as String] = accessGroup
        }
        return q
    }
    private func checked(_ status: OSStatus, absentOK: Bool = false) throws {
        guard status == errSecSuccess || (absentOK && status == errSecItemNotFound) else {
            throw ConfidentialKeychainFailure(status)
        }
    }
    public func read(_ alias: String) throws -> Data? {
        var q = query(alias)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        try checked(status)
        guard let data = result as? Data else { throw ConfidentialKeychainFailure(errSecDecode) }
        return data
    }
    public func write(_ data: Data, alias: String) throws {
        let attributes: [String: Any] = [kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query(alias) as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var q = query(alias)
            q.merge(attributes) { _, value in value }
            let added = SecItemAdd(q as CFDictionary, nil)
            if added == errSecDuplicateItem {
                try checked(SecItemUpdate(query(alias) as CFDictionary, attributes as CFDictionary))
            } else {
                try checked(added)
            }
        } else { try checked(status) }
    }
    public func delete(_ alias: String) throws { try checked(SecItemDelete(query(alias) as CFDictionary), absentOK: true) }
    public func aliases(prefix: String) throws -> [String] {
        var q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: ConfidentialVaultNamespace.keychainService,
            kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true,
            kSecReturnAttributes as String: true, kSecMatchLimit as String: kSecMatchLimitAll]
        if let accessGroup {
            q[kSecAttrAccessGroup as String] = accessGroup
        }
        // Service scoping prevents enumeration/deletion of session custody.
        var result: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        try checked(status)
        guard let rows = result as? [[String: Any]] else { throw ConfidentialKeychainFailure(errSecDecode) }
        return rows.compactMap { $0[kSecAttrAccount as String] as? String }.filter { $0.hasPrefix(prefix) }
    }
    private func keyQuery(_ alias: String) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassKey, kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
            kSecAttrApplicationTag as String: Data(alias.utf8), kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true,
        ]
        if let accessGroup {
            q[kSecAttrAccessGroup as String] = accessGroup
        }
        return q
    }
    public func createSecureEnclaveKey(_ alias: String) throws {
        var error: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(nil,
                kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly, [], &error) else {
            _ = error?.takeRetainedValue()
            throw ConfidentialKeychainFailure(errSecNotAvailable)
        }
        var privateKeyAttrs: [String: Any] = [
            kSecAttrIsPermanent as String: true,
            kSecAttrApplicationTag as String: Data(alias.utf8),
            kSecAttrAccessControl as String: access,
            kSecAttrSynchronizable as String: false,
        ]
        if let accessGroup {
            privateKeyAttrs[kSecAttrAccessGroup as String] = accessGroup
        }
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256, kSecAttrTokenID as String: kSecAttrTokenIDSecureEnclave,
            kSecUseDataProtectionKeychain as String: true,
            kSecPrivateKeyAttrs as String: privateKeyAttrs,
        ]
        guard SecKeyCreateRandomKey(attributes as CFDictionary, &error) != nil else {
            throw ConfidentialKeychainFailure(OSStatus(truncatingIfNeeded: error.map { CFErrorGetCode($0.takeRetainedValue()) } ?? Int(errSecNotAvailable)))
        }
    }
    private func key(_ alias: String) throws -> SecKey {
        var q = keyQuery(alias)
        q[kSecReturnRef as String] = true
        var result: CFTypeRef?
        try checked(SecItemCopyMatching(q as CFDictionary, &result))
        guard let result, CFGetTypeID(result) == SecKeyGetTypeID() else {
            throw ConfidentialKeychainFailure(errSecDecode)
        }
        return (result as! SecKey)
    }
    public func wrap(_ data: Data, keyAlias: String) throws -> Data {
        guard let publicKey = SecKeyCopyPublicKey(try key(keyAlias)) else {
            throw ConfidentialKeychainFailure(errSecInvalidKeyRef)
        }
        var error: Unmanaged<CFError>?
        guard let wrapped = SecKeyCreateEncryptedData(publicKey,
            .eciesEncryptionCofactorVariableIVX963SHA256AESGCM, data as CFData, &error) else {
            throw ConfidentialKeychainFailure(OSStatus(truncatingIfNeeded: error.map { CFErrorGetCode($0.takeRetainedValue()) } ?? Int(errSecNotAvailable)))
        }
        return wrapped as Data
    }
    public func unwrap(_ data: Data, keyAlias: String) throws -> Data {
        var error: Unmanaged<CFError>?
        guard let plain = SecKeyCreateDecryptedData(try key(keyAlias),
            .eciesEncryptionCofactorVariableIVX963SHA256AESGCM, data as CFData, &error) else {
            throw ConfidentialKeychainFailure(OSStatus(truncatingIfNeeded: error.map { CFErrorGetCode($0.takeRetainedValue()) } ?? Int(errSecInvalidKeyRef)))
        }
        return plain as Data
    }
    public func deleteKey(_ alias: String) throws { try checked(SecItemDelete(keyQuery(alias) as CFDictionary), absentOK: true) }
    public func keyAliases(prefix: String) throws -> [String] {
        var query: [String: Any] = [kSecClass as String: kSecClassKey,
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
            kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true,
            kSecReturnAttributes as String: true, kSecMatchLimit as String: kSecMatchLimitAll]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        try checked(status)
        guard let rows = result as? [[String: Any]] else { throw ConfidentialKeychainFailure(errSecDecode) }
        return rows.compactMap { row -> String? in
            guard let tag = row[kSecAttrApplicationTag as String] as? Data else { return nil }
            return String(data: tag, encoding: .utf8)
        }.filter { $0.hasPrefix(prefix) }
    }
    public func keyExists(_ alias: String) throws -> Bool {
        do { _ = try key(alias); return true }
        catch let failure as ConfidentialKeychainFailure where failure.status == errSecItemNotFound { return false }
    }
}

public struct ConfidentialStagedHostSecret: Sendable {
    public let id: String
    public let bytes: ConfidentialSecretBytes
}

/// A new wrap is persisted alongside the old wrap. Promotion is allowed only after the caller has
/// durably committed the re-sealed KMVE1. Interrupted promotion retains the old wrap for recovery.
public final class ConfidentialHostSecretCustody: @unchecked Sendable {
    private let backend: any ConfidentialKeychainBackend
    private static let lock = NSLock()
    private let executor = ConfidentialVaultExecutor()
    private let asyncExecutor = ConfidentialVaultExecutor()
    private struct Wrapped: Codable { let keyAlias: String; let ciphertext: Data }
    private enum Mode: String, Codable { case enclave = "se-wrapped", fallback = "kc-secret" }
    private struct Identity: Codable, Equatable {
        let mode: Mode
        let digest: Data
        let keyAlias: String?
    }
    private struct RotationState: Codable {
        let stageID: String
        let previous: Identity
        var staged: Identity?
    }
    public init(backend: any ConfidentialKeychainBackend = ConfidentialSystemKeychainBackend()) { self.backend = backend }
    private func serialized<T>(_ work: () throws -> T) throws -> T {
        try executor.execute { try Self.lock.withLock(work) }
    }
    private func prefix(_ id: String) throws -> String {
        try ConfidentialVaultNamespace.validateID(id)
        return ConfidentialVaultNamespace.keyAliasPrefix + id + "."
    }
    private func mapped<T>(persisted: Bool, _ work: () throws -> T) throws -> T {
        do { return try work() }
        catch let error as ConfidentialVaultError { throw error }
        catch let error as ConfidentialKeychainFailure {
            if error.status == errSecInteractionNotAllowed {
                throw ConfidentialVaultError.hostCipherUnavailable
            }
            throw persisted ? ConfidentialVaultError.restoreRequired : .hostCipherUnavailable
        } catch { throw persisted ? ConfidentialVaultError.restoreRequired : .hostCipherUnavailable }
    }
    private func load(_ prefix: String) throws -> ConfidentialSecretBytes? {
        let wrappedData = try backend.read(prefix + "se-wrapped")
        let fallbackData = try backend.read(prefix + "kc-secret")
        var mode: Mode = wrappedData != nil ? .enclave : .fallback
        if wrappedData != nil, fallbackData != nil,
           let journal = try backend.read(prefix + "rotation-state"),
           let staged = try JSONDecoder().decode(RotationState.self, from: journal).staged {
            mode = staged.mode
        }
        if mode == .enclave, let data = wrappedData {
            guard data.count <= 4096 else { throw ConfidentialVaultError.restoreRequired }
            let wrapped = try JSONDecoder().decode(Wrapped.self, from: data)
            guard wrapped.keyAlias.hasPrefix(prefix), !wrapped.keyAlias.contains("/") else {
                throw ConfidentialVaultError.restoreRequired
            }
            return try ConfidentialSecretBytes(backend.unwrap(wrapped.ciphertext, keyAlias: wrapped.keyAlias))
        }
        if let data = fallbackData { return try ConfidentialSecretBytes(data) }
        return nil
    }
    private func create(_ prefix: String) throws -> ConfidentialSecretBytes {
        let secret = try ConfidentialSecretBytes(initializing: { buffer in
            guard let base = buffer.baseAddress,
                  SecRandomCopyBytes(kSecRandomDefault, buffer.count, base) == errSecSuccess else {
                throw ConfidentialVaultError.hostCipherUnavailable
            }
        })
        // Security.framework requires Data at the wrap boundary; erase our temporary copy.
        var data = secret.withUnsafeBytes { Data($0) }
        defer { data.resetBytes(in: data.startIndex..<data.endIndex) }
        let id = UUID().uuidString
        let alias = prefix + "se-key." + id, reference = prefix + "key-ref." + id
        try backend.write(Data(alias.utf8), alias: reference)
        do { try backend.createSecureEnclaveKey(alias) }
        catch let failure as ConfidentialKeychainFailure where
            [errSecNotAvailable, errSecUnimplemented, errSecParam].contains(failure.status) {
            try backend.deleteKey(alias)
            try backend.delete(reference)
            try backend.write(data, alias: prefix + "kc-secret")
            return secret
        }
        let ciphertext = try backend.wrap(data, keyAlias: alias)
        try backend.write(JSONEncoder().encode(Wrapped(keyAlias: alias, ciphertext: ciphertext)), alias: prefix + "se-wrapped")
        return secret
    }
    private func identity(_ data: Data, mode: Mode, prefix: String) throws -> Identity {
        let alias: String?
        if mode == .enclave {
            guard data.count <= 4096 else { throw ConfidentialVaultError.restoreRequired }
            let wrap = try JSONDecoder().decode(Wrapped.self, from: data)
            guard wrap.keyAlias.hasPrefix(prefix), !wrap.keyAlias.contains("/") else {
                throw ConfidentialVaultError.restoreRequired
            }
            alias = wrap.keyAlias
        } else {
            guard data.count == 32 else { throw ConfidentialVaultError.restoreRequired }
            alias = nil
        }
        return Identity(mode: mode, digest: Data(SHA256.hash(data: data)), keyAlias: alias)
    }
    private func activeIdentity(_ p: String) throws -> Identity {
        let wrapped = try backend.read(p + Mode.enclave.rawValue)
        let fallback = try backend.read(p + Mode.fallback.rawValue)
        guard (wrapped == nil) != (fallback == nil) else { throw ConfidentialVaultError.hostStorageConflict }
        if let wrapped { return try identity(wrapped, mode: .enclave, prefix: p) }
        guard let fallback else { throw ConfidentialVaultError.restoreRequired }
        return try identity(fallback, mode: .fallback, prefix: p)
    }
    @available(*, noasync, message: "Use loadOrCreateAsync from asynchronous contexts")
    public func loadOrCreate(vaultId: String, persistedBlobsExist: Bool) throws -> ConfidentialSecretBytes {
        try serialized {
            let p = try prefix(vaultId)
            return try mapped(persisted: persistedBlobsExist) {
                do {
                    if let bytes = try load(p) { return bytes }
                } catch {
                    // A locked device must never be treated as permanent loss.
                    if let failure = error as? ConfidentialKeychainFailure,
                       failure.status == errSecInteractionNotAllowed { throw failure }
                    guard !persistedBlobsExist else { throw error }
                    guard try backend.read(p + "rotation-state") == nil else {
                        throw ConfidentialVaultError.restoreRequired
                    }
                    try wipe(p)
                    return try create(p)
                }
                guard !persistedBlobsExist else { throw ConfidentialVaultError.restoreRequired }
                let aliases = try backend.aliases(prefix: p)
                guard aliases.allSatisfy({ $0.hasPrefix(p + "key-ref.") }) else { throw ConfidentialVaultError.restoreRequired }
                let orphanKeys = try backend.keyAliases(prefix: p)
                if !aliases.isEmpty || !orphanKeys.isEmpty { try wipe(p) }
                return try create(p)
            }
        }
    }
    @available(*, noasync, message: "Use stageRotatedHostSecretAsync from asynchronous contexts")
    public func stageRotatedHostSecret(vaultId: String) throws -> ConfidentialStagedHostSecret {
        try serialized {
            let p = try prefix(vaultId)
            return try mapped(persisted: true) {
                if let journal = try backend.read(p + "rotation-state") {
                    let prior = try JSONDecoder().decode(RotationState.self, from: journal)
                    guard prior.staged == nil else { throw ConfidentialVaultError.hostStorageConflict }
                    try ConfidentialVaultNamespace.validateID(prior.stageID)
                    try wipe(p + "staged." + prior.stageID + ".")
                    try backend.delete(p + "rotation-state")
                }
                guard try load(p) != nil else { throw ConfidentialVaultError.restoreRequired }
                let id = UUID().uuidString, staged = p + "staged." + id + "."
                var state = try RotationState(stageID: id, previous: activeIdentity(p), staged: nil)
                // Reserve the single flight before any staged key can become durable.
                try backend.write(JSONEncoder().encode(state), alias: p + "rotation-state")
                do {
                    let bytes = try create(staged)
                    state.staged = try activeIdentity(staged)
                    try backend.write(JSONEncoder().encode(state), alias: p + "rotation-state")
                    return ConfidentialStagedHostSecret(id: id, bytes: bytes)
                } catch {
                    try? wipe(staged)
                    try? backend.delete(p + "rotation-state")
                    throw error
                }
            }
        }
    }
    /// Recovers a completed stage whose identifier was not durably recorded by the caller.
    public func pendingRotationStageID(vaultId: String) throws -> String? {
        try serialized {
            let p = try prefix(vaultId)
            return try mapped(persisted: true) {
                guard let journal = try backend.read(p + "rotation-state") else { return nil }
                let state = try JSONDecoder().decode(RotationState.self, from: journal)
                guard state.staged != nil else { return nil }
                try ConfidentialVaultNamespace.validateID(state.stageID)
                return state.stageID
            }
        }
    }
    @available(*, noasync, message: "Use loadStagedHostSecretAsync from asynchronous contexts")
    public func loadStagedHostSecret(vaultId: String, stageID: String) throws -> ConfidentialSecretBytes {
        try serialized {
            try ConfidentialVaultNamespace.validateID(stageID)
            let staged = try prefix(vaultId) + "staged." + stageID + "."
            return try mapped(persisted: true) {
                guard let bytes = try load(staged) else { throw ConfidentialVaultError.restoreRequired }
                return bytes
            }
        }
    }
    @available(*, noasync, message: "Use commitRotatedHostSecretAsync from asynchronous contexts")
    public func commitRotatedHostSecret(vaultId: String, stageID: String,
                                       verifyDurableReseal: () throws -> Bool) throws {
        // The verifier may acquire the store lock. Never call it while holding custody's lock:
        // teardown acquires store then custody in the opposite direction.
        guard try verifyDurableReseal() else { throw ConfidentialVaultError.hostStorageConflict }
        try serialized {
            try ConfidentialVaultNamespace.validateID(stageID)
            let p = try prefix(vaultId), staged = p + "staged." + stageID + "."
            try mapped(persisted: true) {
                guard let journal = try backend.read(p + "rotation-state") else {
                    throw ConfidentialVaultError.hostStorageConflict
                }
                let state = try JSONDecoder().decode(RotationState.self, from: journal)
                guard state.stageID == stageID, let next = state.staged else {
                    throw ConfidentialVaultError.hostStorageConflict
                }
                var previousPresent = false, promoted = false
                for mode in [Mode.enclave, .fallback] {
                    if let data = try backend.read(p + mode.rawValue) {
                        let current = try identity(data, mode: mode, prefix: p)
                        guard current == state.previous || current == next else {
                            throw ConfidentialVaultError.hostStorageConflict
                        }
                        previousPresent = previousPresent || current == state.previous
                        promoted = promoted || current == next
                    }
                }
                guard previousPresent || promoted else { throw ConfidentialVaultError.hostStorageConflict }
                if !promoted {
                    guard let data = try backend.read(staged + next.mode.rawValue),
                          try identity(data, mode: next.mode, prefix: p) == next else {
                        throw ConfidentialVaultError.restoreRequired
                    }
                    let retired = p + "retired." + state.previous.mode.rawValue
                    if previousPresent, try backend.read(retired) == nil,
                       let old = try backend.read(p + state.previous.mode.rawValue) {
                        try backend.write(old, alias: retired)
                    }
                    try backend.write(data, alias: p + next.mode.rawValue)
                }
                // A crash between promotion and this deletion must replay the deletion too.
                let opposite: Mode = next.mode == .enclave ? .fallback : .enclave
                try backend.delete(p + opposite.rawValue)
                if let oldAlias = state.previous.keyAlias, oldAlias != next.keyAlias {
                    guard oldAlias.hasPrefix(p) else { throw ConfidentialVaultError.restoreRequired }
                    try backend.deleteKey(oldAlias)
                    guard try !backend.keyExists(oldAlias) else { throw ConfidentialVaultError.hostCipherUnavailable }
                }
                for mode in [Mode.enclave, .fallback] { try backend.delete(p + "retired." + mode.rawValue) }
                // Move the surviving registry entry outside staged custody before removing that namespace.
                if let alias = next.keyAlias {
                    try backend.write(Data(alias.utf8), alias: p + "key-ref." + stageID)
                }
                for ref in try backend.aliases(prefix: p) where ref.contains(".key-ref.") {
                    guard let data = try backend.read(ref), let alias = String(data: data, encoding: .utf8),
                          alias.hasPrefix(p) else { throw ConfidentialVaultError.restoreRequired }
                    if alias != next.keyAlias {
                        try backend.deleteKey(alias)
                        try backend.delete(ref)
                    }
                }
                for alias in try backend.aliases(prefix: staged) { try backend.delete(alias) }
                // This is the last mutation: replay no longer needs staged items once promoted.
                try backend.delete(p + "rotation-state")
            }
        }
    }
    @available(*, noasync, message: "Use rollbackStagedHostSecretAsync from asynchronous contexts")
    public func rollbackStagedHostSecret(vaultId: String, stageID: String) throws {
        try serialized {
            try ConfidentialVaultNamespace.validateID(stageID)
            let p = try prefix(vaultId)
            try mapped(persisted: true) {
                guard let journal = try backend.read(p + "rotation-state") else {
                    throw ConfidentialVaultError.hostStorageConflict
                }
                let state = try JSONDecoder().decode(RotationState.self, from: journal)
                guard state.stageID == stageID else { throw ConfidentialVaultError.hostStorageConflict }
                let staged = p + "staged." + stageID + "."
                for mode in [Mode.enclave, .fallback] {
                    if let active = try backend.read(p + mode.rawValue) {
                        let current = try identity(active, mode: mode, prefix: p)
                        let stagedData = try backend.read(staged + mode.rawValue)
                        if current == state.staged || (mode == .enclave && current.keyAlias?.hasPrefix(staged) == true)
                            || active == stagedData {
                            throw ConfidentialVaultError.hostStorageConflict
                        }
                    }
                }
                try wipe(staged)
                try backend.delete(p + "rotation-state")
            }
        }
    }
    private func wipe(_ p: String) throws {
        var failed = false
        var aliases: [String] = [], keys = Set<String>()
        do { aliases = try backend.aliases(prefix: p) } catch { failed = true }
        do { keys.formUnion(try backend.keyAliases(prefix: p)) } catch { failed = true }
        for alias in aliases where alias.contains(".key-ref.") {
            do {
                guard let data = try backend.read(alias), let keyAlias = String(data: data, encoding: .utf8),
                      keyAlias.hasPrefix(p) else { failed = true; continue }
                keys.insert(keyAlias)
            } catch { failed = true }
        }
        for alias in keys {
            do { try backend.deleteKey(alias) } catch { failed = true }
        }
        for alias in aliases {
            do { try backend.delete(alias) } catch { failed = true }
        }
        for alias in keys {
            do { if try backend.keyExists(alias) { failed = true } } catch { failed = true }
        }
        do { if try !backend.aliases(prefix: p).isEmpty { failed = true } } catch { failed = true }
        do { if try !backend.keyAliases(prefix: p).isEmpty { failed = true } } catch { failed = true }
        if failed { throw ConfidentialVaultError.teardownIncomplete }
    }
    @available(*, noasync, message: "Use wipeCustodyAsync from asynchronous contexts")
    public func wipeCustody(vaultId: String) throws {
        try serialized {
            do { try wipe(prefix(vaultId)) }
            catch { throw ConfidentialVaultError.teardownIncomplete }
        }
    }

    public func loadOrCreateAsync(vaultId: String, persistedBlobsExist: Bool) async throws -> ConfidentialSecretBytes {
        try await asyncExecutor.run { try self.loadOrCreate(vaultId: vaultId, persistedBlobsExist: persistedBlobsExist) }
    }
    public func stageRotatedHostSecretAsync(vaultId: String) async throws -> ConfidentialStagedHostSecret {
        try await asyncExecutor.run { try self.stageRotatedHostSecret(vaultId: vaultId) }
    }
    public func loadStagedHostSecretAsync(vaultId: String, stageID: String) async throws -> ConfidentialSecretBytes {
        try await asyncExecutor.run { try self.loadStagedHostSecret(vaultId: vaultId, stageID: stageID) }
    }
    public func commitRotatedHostSecretAsync(vaultId: String, stageID: String,
        verifyDurableReseal: @escaping @Sendable () throws -> Bool) async throws {
        try await asyncExecutor.run {
            try self.commitRotatedHostSecret(vaultId: vaultId, stageID: stageID, verifyDurableReseal: verifyDurableReseal)
        }
    }
    public func rollbackStagedHostSecretAsync(vaultId: String, stageID: String) async throws {
        try await asyncExecutor.run { try self.rollbackStagedHostSecret(vaultId: vaultId, stageID: stageID) }
    }
    public func wipeCustodyAsync(vaultId: String) async throws {
        try await asyncExecutor.run { try self.wipeCustody(vaultId: vaultId) }
    }
}
