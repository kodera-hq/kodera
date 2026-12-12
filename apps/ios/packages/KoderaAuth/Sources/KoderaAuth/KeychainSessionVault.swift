import CryptoKit
import Foundation
import KoderaDomain

/// The authenticated account selects the KDV2 slot. Organisation and local device ID are used
/// only to authenticate an existing KDV1 item during migration.
public struct SessionVaultBinding: Sendable {
    public let issuer, organisationId, deviceId: String
    public let account: VaultAccount

    public init(issuer: String, account: VaultAccount, organisationId: String, deviceId: String) {
        self.issuer = issuer
        self.account = account
        self.organisationId = organisationId
        self.deviceId = deviceId
    }
}

public struct KeychainSessionVault: Sendable {
    static let legacyService = "io.kodera.app.session.vault"
    static let service = legacyService + ".v2"
    let keyStore, sealedStore: any TokenStore
    let item: @Sendable (String) -> any TokenStore
    private let retireLegacy: @Sendable () throws -> Void
    private let wipeItems: @Sendable () throws -> Void
    /// Hosted tests only: told as a seal starts, before it waits for the lock.
    private let willSeal: (@Sendable () -> Void)?
    // Also orders independently constructed vaults using the same Keychain service.
    private static let gate = NSLock()

    public init() {
        keyStore = KeychainTokenStore(service: Self.legacyService, account: "kdv1-key")
        sealedStore = KeychainTokenStore(service: Self.legacyService, account: "kdv1-sealed")
        item = { KeychainTokenStore(service: Self.service, account: $0) }
        wipeItems = { try KeychainTokenStore.wipeService(Self.service) }
        willSeal = nil
        // Both KDV1 items have this dedicated service. Delete the pair in one Keychain operation.
        retireLegacy = { try KeychainTokenStore.wipeService(Self.legacyService) }
    }

    /// Isolated item namespace for previews and hosted tests.
    public init(keyStore: any TokenStore, sealedStore: any TokenStore) {
        let items = MemoryVaultItems()
        self.init(keyStore: keyStore, sealedStore: sealedStore, item: items.item, wipeItems: items.wipe)
    }

    /// Previews and hosted tests whose items the caller provides (a hosted test makes one Keychain write fail).
    /// `willSeal` is told as each seal starts, before it waits for the lock.
    public init(keyStore: any TokenStore, sealedStore: any TokenStore,
                items: @escaping @Sendable (String) -> any TokenStore, wipe: @escaping @Sendable () throws -> Void,
                willSeal: (@Sendable () -> Void)? = nil) {
        self.init(keyStore: keyStore, sealedStore: sealedStore, item: items, wipeItems: wipe, willSeal: willSeal)
    }

    init(keyStore: any TokenStore, sealedStore: any TokenStore,
         item: @escaping @Sendable (String) -> any TokenStore, wipeItems: @escaping @Sendable () throws -> Void,
         willSeal: (@Sendable () -> Void)? = nil) {
        self.keyStore = keyStore
        self.sealedStore = sealedStore
        self.item = item
        self.wipeItems = wipeItems
        self.willSeal = willSeal
        // Independently injected stores have no atomic multi-item delete. Retire the
        // ciphertext and keep the old test key until wipe.
        self.retireLegacy = { try sealedStore.wipe() }
    }

    static func accountName(_ issuer: String) -> String {
        IssuerVaultEntry.base64url(Data(SHA256.hash(data: Data(issuer.utf8))))
    }

    private func key(for name: String, create: Bool) throws -> Data {
        let store = item("key-" + name)
        if let key = try store.load() {
            guard key.count == 32 else { throw KoderaMobileFfiError.invalidInput }
            return key
        }
        guard create else { throw KoderaMobileFfiError.authenticationFailed }
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        try store.save(key)
        return key
    }

    /// Publish the complete entry before deleting the legacy ciphertext. If deletion is
    /// interrupted, authenticate both copies on retry and keep the committed KDV2 bytes.
    /// `allowUnreadableSession: false` checks the bound row before anything is written: a strict open that throws
    /// leaves the stored bytes as they were (no installation ID minted, no legacy item retired). The check is
    /// the caller's too (`validateRecord`): a row that decodes but that the app would refuse fails it as well.
    private func prepare(_ binding: SessionVaultBinding, allowUnreadableSession: Bool = true,
                         validateRecord: ((MatrixSessionRecord) -> Bool)? = nil) throws -> (IssuerVaultEntry, Data) {
        let name = Self.accountName(binding.issuer)
        let store = item(name)
        let stored = try store.load()
        var entry = try stored.map(IssuerVaultEntry.decode) ?? IssuerVaultEntry(issuer: binding.issuer, installationId: nil)
        guard entry.issuer == binding.issuer else { throw KoderaMobileFfiError.invalidInput }
        let needsId = entry.installationId == nil
        if needsId {
            let random = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
            entry = try entry.withInstallationId(IssuerVaultEntry.base64url(random))
        }
        let legacy = try sealedStore.load()
        let legacyKey = try legacy.flatMap { _ in try keyStore.load() }
        // With a stored entry the key is only read, never created.
        let key = try key(for: name, create: stored == nil)
        if !allowUnreadableSession, let sealed = entry.sessions[binding.account] {
            let record = try Self.record(sealed, binding, key)
            if let validateRecord, !validateRecord(record) { throw KoderaMobileFfiError.invalidInput }
        }
        var migrated: Data?
        var retire = false
        if let legacy, let legacyKey {
            if let sealed = entry.sessions[binding.account] {
                // A delete may have been interrupted. Retire only a verified duplicate.
                if let record = try? Self.record(sealed, binding, key),
                   let old = try? Kdv1SessionVaultCodec.open(organisationId: binding.organisationId,
                       deviceId: binding.deviceId, keyData: legacyKey, sealed: legacy),
                   let original = try? MatrixSessionRecord.fromPersistedSession(old, account: binding.account,
                       issuedAtMs: record.issuedAtMs) {
                    retire = try original.encoded() == record.encoded()
                }
            } else {
                do {
                    migrated = try Kdv2SessionVaultCodec.migrateSession(legacy, organisationId: binding.organisationId,
                        deviceId: binding.deviceId, legacyKey: legacyKey, issuer: binding.issuer, account: binding.account,
                        key: key, issuedAtMs: Self.nowMs)
                } catch KoderaMobileFfiError.authenticationFailed, KoderaMobileFfiError.invalidInput,
                        KoderaMobileFfiError.invalidJSON, KoderaMobileFfiError.capacityExceeded,
                        is Kdv2SessionVaultCodec.FrameError {
                    // This global legacy item may belong to a different workspace.
                }
            }
        }
        if let migrated {
            try entry.insert(migrated, for: binding.account)
            retire = true
        }
        if needsId || migrated != nil { try store.save(entry.encoded()) }
        if retire { try retireLegacy() }
        return (entry, key)
    }

    private static var nowMs: UInt64 { UInt64(Date().timeIntervalSince1970 * 1000) }

    private static func record(_ sealed: Data, _ binding: SessionVaultBinding, _ key: Data) throws -> MatrixSessionRecord {
        try MatrixSessionRecord.decode(Kdv2SessionVaultCodec.open(sealed, issuer: binding.issuer, account: binding.account, key: key))
    }

    /// `allowUnreadableSession: false` throws for a stored row that cannot be opened (tampered ciphertext,
    /// another binding) or decoded, instead of reading it as an empty slot: a caller that would write into
    /// an empty slot then never writes over it. `validateRecord` (strict opens only) is the caller's own check
    /// of that row, run before anything is written: a row it refuses throws the same way, with the stored
    /// bytes untouched.
    public func open(_ binding: SessionVaultBinding, isActive: () -> Bool = { true },
                     allowUnreadableSession: Bool = true,
                     validateRecord: ((MatrixSessionRecord) -> Bool)? = nil) throws -> (installationId: String, session: MatrixSessionRecord?) {
        try Self.gate.withLock {
            guard isActive() else { throw CancellationError() }
            let (entry, key) = try prepare(binding, allowUnreadableSession: allowUnreadableSession,
                                           validateRecord: validateRecord)
            guard let id = entry.installationId else { throw KoderaMobileFfiError.invalidInput }
            guard let sealed = entry.sessions[binding.account] else { return (id, nil) }
            if !allowUnreadableSession { return (id, try Self.record(sealed, binding, key)) }
            // An unreadable slot can be replaced by SSO without disturbing the issuer entry.
            return (id, try? Self.record(sealed, binding, key))
        }
    }

    /// The fence check and the complete read-modify-write share the sign-out lock. `onSaved` runs under that
    /// lock right after a successful write, before any other seal, removal or wipe can run: what it records
    /// (an ended account's recovery) is in place before the next caller asks its own `isActive`.
    public func sealIfActive(_ data: Data, binding: SessionVaultBinding, isActive: () -> Bool,
                             onSaved: () -> Void = {}) throws -> Bool {
        willSeal?()
        return try Self.gate.withLock {
            guard isActive() else { return false }
            var record = try MatrixSessionRecord.fromPersistedSession(data, account: binding.account, issuedAtMs: Self.nowMs)
            var (entry, key) = try prepare(binding)
            if let prior = entry.sessions[binding.account].flatMap({ try? Self.record($0, binding, key) }),
               prior.deviceId == record.deviceId {
                record = try MatrixSessionRecord(role: record.role, homeserverOrigin: record.homeserverOrigin,
                    deviceId: record.deviceId, accessToken: record.accessToken, refreshToken: record.refreshToken,
                    issuedAtMs: prior.issuedAtMs, pusherIds: Set(prior.pusherIds))
            }
            let sealed = try Kdv2SessionVaultCodec.seal(record.encoded(), issuer: binding.issuer, account: binding.account, key: key)
            try entry.insert(sealed, for: binding.account)
            // Again right before the write: the Keychain reads above can block, and the caller may have given
            // up (or the session ended) meanwhile.
            guard isActive() else { return false }
            try item(Self.accountName(binding.issuer)).save(entry.encoded())
            onSaved()
            return true
        }
    }

    /// Removes the bound account's Matrix session and its pusher records, and nothing else: the issuer's other
    /// homeservers, its installation ID and the realm grant (kept in the token store, not here) stay. Used when
    /// that homeserver ended the member's access (SRV-ADR-0027 `403`). Returns whether a session was removed.
    /// `isActive` is asked under the vault lock on entry and again right before the write: the caller checks
    /// there that this removal is still the account's current one, so a removal that went stale while it waited
    /// never deletes a session stored after it.
    @discardableResult
    public func removeSession(_ binding: SessionVaultBinding, isActive: () -> Bool) throws -> Bool {
        try removeRow(issuer: binding.issuer, account: binding.account, isActive: isActive)
    }

    /// Removes every stored Matrix session of `account` under `issuer`, whichever organisation's binding
    /// stored it: the removal a whole account owes (a `403`, or a pending removal whose row is not known).
    /// KDV2 keys a vault row by `(issuer, account)`, never by organisation, so no organisation's binding is
    /// needed or asked for. Checks and writes exactly as `removeSession(_:isActive:)`.
    @discardableResult
    public func removeAccountSession(issuer: String, account: VaultAccount, isActive: () -> Bool) throws -> Bool {
        try removeRow(issuer: issuer, account: account, isActive: isActive)
    }

    /// `removeSession` and `removeAccountSession`: under the vault lock, `isActive` on entry and again right
    /// before the write.
    private func removeRow(issuer: String, account: VaultAccount, isActive: () -> Bool) throws -> Bool {
        try Self.gate.withLock {
            guard isActive() else { return false }
            let store = item(Self.accountName(issuer))
            guard let stored = try store.load() else { return false }
            var entry = try IssuerVaultEntry.decode(stored)
            guard entry.issuer == issuer else { throw KoderaMobileFfiError.invalidInput }
            guard entry.remove(account) else { return false }
            guard isActive() else { return false }
            try store.save(entry.encoded())
            return true
        }
    }

    /// Runs `body` under the vault lock: nothing is sealed, removed or wiped meanwhile, and whatever a seal
    /// records under that lock (`onSaved`) was recorded before `body` or comes after it.
    public func synchronized<T>(_ body: () throws -> T) rethrows -> T {
        try Self.gate.withLock { try body() }
    }

    public func wipe() throws { try retireAndWipe {} }

    public func retireAndWipe(issuer: String? = nil, _ retire: () -> Void) throws {
        try Self.gate.withLock {
            retire()
            if let issuer {
                let name = Self.accountName(issuer)
                try item(name).wipe()
                try item("key-" + name).wipe()
            } else {
                try wipeItems()
            }
            try sealedStore.wipe()
            try keyStore.wipe()
        }
    }
}

private final class MemoryVaultItems: @unchecked Sendable {
    // All accesses are serialized by the vault gate.
    private var stores: [String: InMemoryTokenStore] = [:]
    func item(_ name: String) -> any TokenStore {
        if let store = stores[name] { return store }
        let store = InMemoryTokenStore()
        stores[name] = store
        return store
    }
    func wipe() { stores.removeAll() }
}
