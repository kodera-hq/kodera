import CryptoKit
import Foundation
import KoderaDomain
import KoderaClient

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
    private let retirement: SignOutIntentStore
    private let issuerItems: @Sendable () throws -> [String]
    private static let replays = SignOutClaims()
    private static let exchangeReceipts = IssuedExchangeReceipts()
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
        issuerItems = { try KeychainTokenStore.accounts(in: Self.service).filter { !$0.hasPrefix("key-") } }
        retirement = SignOutIntentStore()
        willSeal = nil
        // Both KDV1 items have this dedicated service. Delete the pair in one Keychain operation.
        retireLegacy = { try KeychainTokenStore.wipeService(Self.legacyService) }
    }

    /// Isolated item namespace for previews and hosted tests.
    public init(keyStore: any TokenStore, sealedStore: any TokenStore) {
        let items = MemoryVaultItems()
        self.init(keyStore: keyStore, sealedStore: sealedStore, item: items.item, wipeItems: items.wipe,
                  issuerItems: items.issuerNames)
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
         willSeal: (@Sendable () -> Void)? = nil, issuerItems: @escaping @Sendable () throws -> [String] = { [] },
         retirement: SignOutIntentStore = SignOutIntentStore(key: InMemoryTokenStore(), sealed: InMemoryTokenStore())) {
        self.keyStore = keyStore
        self.sealedStore = sealedStore
        self.item = item
        self.wipeItems = wipeItems
        self.willSeal = willSeal
        self.issuerItems = issuerItems
        self.retirement = retirement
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
                             onSaved: () -> Void = {}, issuedAt: Date = Date()) throws -> Bool {
        willSeal?()
        return try Self.gate.withLock {
            guard isActive() else { return false }
            var record = try MatrixSessionRecord.fromPersistedSession(data, account: binding.account, issuedAtMs: UInt64(max(0, issuedAt.timeIntervalSince1970 * 1000)))
            let journal = try retirement.read()
            guard !journal.refuses(binding) else { return false }
            var (entry, key) = try prepare(binding)
            let target = Self.signOutTarget(binding.issuer, binding.account, record.homeserverOrigin)
            let scope = receiptScope
            let exchanged = journal.admissions.contains {
                $0.target == target && $0.installationId == entry.installationId
                    && (KeychainSessionVault.exchangeReceipts.token(for: $0.id, in: scope) ?? $0.issuedToken) == record.accessToken
            }
            if let prior = entry.sessions[binding.account].flatMap({ try? Self.record($0, binding, key) }),
               prior.deviceId == record.deviceId {
                record = try MatrixSessionRecord(role: record.role, homeserverOrigin: record.homeserverOrigin,
                    deviceId: record.deviceId, accessToken: record.accessToken, refreshToken: record.refreshToken,
                    issuedAtMs: exchanged ? record.issuedAtMs : prior.issuedAtMs, pusherIds: Set(prior.pusherIds))
            }
            let sealed = try Kdv2SessionVaultCodec.seal(record.encoded(), issuer: binding.issuer, account: binding.account, key: key)
            try entry.insert(sealed, for: binding.account)
            // Again right before the write: the Keychain reads above can block, and the caller may have given
            // up (or the session ended) meanwhile.
            guard isActive() else { return false }
            try item(Self.accountName(binding.issuer)).save(entry.encoded())
            onSaved()
            if exchanged {
                // Commit the row first. If this cleanup is interrupted, retirement can still recover both.
                try? clearSealedAdmission(binding, record: record, installationId: entry.installationId)
            }
            return true
        }
    }

    /// Reads the bound row without minting an installation ID, migrating a legacy slot or adopting another tenant.
    public func existingSession(_ binding: SessionVaultBinding) throws -> MatrixSessionRecord? {
        try Self.gate.withLock {
            let name = Self.accountName(binding.issuer)
            guard let stored = try item(name).load() else { return nil }
            let entry = try IssuerVaultEntry.decode(stored)
            guard entry.issuer == binding.issuer, let sealed = entry.sessions[binding.account] else { return nil }
            return try Self.record(sealed, binding, key(for: name, create: false))
        }
    }

    private func remember(_ binding: SessionVaultBinding, in journal: inout SignOutIntentStore.Journal) {
        let workspace = SignOutIntentStore.Workspace(binding)
        if !journal.workspaces.contains(workspace) { journal.workspaces.append(workspace) }
    }

    public func rememberWorkspace(_ binding: SessionVaultBinding, fence: SessionFence) throws {
        try Self.gate.withLock {
            guard !fence.isInvalidated else { throw CancellationError() }
            var journal = try retirement.read()
            guard !journal.refuses(binding) else { throw MatrixClientFailure.signedOut }
            let count = journal.workspaces.count
            remember(binding, in: &journal)
            if journal.workspaces.count != count { try retirement.save(journal) }
        }
    }

    public func knownWorkspaces(issuer: String) throws -> [SessionVaultBinding] {
        try Self.gate.withLock {
            try retirement.read().workspaces.filter { $0.issuer == issuer }.compactMap(\.binding)
        }
    }

    public func hasPendingLocalRetirement() throws -> Bool {
        try Self.gate.withLock { try !retirement.read().workspaceWipes.isEmpty }
    }

    /// True if ANY per-issuer KDV2 vault entry or legacy KDV1 sealed item remains in storage.
    /// Used by fail-closed cold recovery of global sign-out / account deletion.
    public func hasAnyStoredSessions() throws -> Bool {
        try Self.gate.withLock {
            if try sealedStore.load() != nil { return true }
            let accounts = try issuerItems()
            for account in accounts {
                if try item(account).load() != nil { return true }
            }
            return false
        }
    }

    public func workspaceIsRetired(issuer: String, subject: String, organisationId: String) throws -> Bool {
        try Self.gate.withLock {
            let journal = try retirement.read()
            return (journal.closedWorkspaces + journal.workspaceWipes).contains {
                $0.issuer == issuer && $0.organisationId == organisationId && $0.userId == "@\(subject):\($0.serverName)"
            }
        }
    }

    public func reopenWorkspace(issuer: String, subject: String, organisationId: String) throws {
        try Self.gate.withLock {
            var journal = try retirement.read()
            guard !journal.intents.contains(where: { $0.target.issuer == issuer }),
                  !journal.workspaceWipes.contains(where: { $0.issuer == issuer }) else { return }
            let count = journal.closedWorkspaces.count
            journal.closedWorkspaces.removeAll {
                $0.issuer == issuer && $0.organisationId == organisationId && $0.userId == "@\(subject):\($0.serverName)"
            }
            if journal.closedWorkspaces.count != count { try retirement.save(journal) }
        }
    }

    public func finishPendingWorkspaceRetirements() throws {
        let workspaces = try Self.gate.withLock { try retirement.read().workspaceWipes.compactMap(\.binding) }
        for workspace in workspaces {
            try retireSessions(issuer: workspace.issuer, workspace: workspace, legacy: workspace, resuming: true) {}
        }
    }

    var receiptScope: ReceiptScope {
        if let keychain = retirement.sealed as? KeychainTokenStore {
            return .keychain(service: keychain.service, account: keychain.account)
        }
        return .injected(retirement.scopeID)
    }

    private func reconcileRetainedReceipts(in journal: inout SignOutIntentStore.Journal) {
        let scope = receiptScope
        let liveIDs = Set(journal.admissions.map(\.id)).union(journal.intents.map(\.id))
        KeychainSessionVault.exchangeReceipts.pruneOrphans(in: scope, keeping: liveIDs)
        var updated = journal
        var reconciledIDs: [UUID] = []
        for index in updated.intents.indices where updated.intents[index].accessToken == nil {
            let id = updated.intents[index].id
            if let token = KeychainSessionVault.exchangeReceipts.token(for: id, in: scope) {
                updated.intents[index].accessToken = token
                reconciledIDs.append(id)
            }
        }
        guard !reconciledIDs.isEmpty else { return }
        if (try? retirement.save(updated)) != nil {
            journal = updated
            for id in reconciledIDs { KeychainSessionVault.exchangeReceipts.remove(id, in: scope) }
        }
    }

    public func pendingSignOuts() throws -> [MatrixSignOutIntent] {
        try Self.gate.withLock {
            var journal = try retirement.read()
            reconcileRetainedReceipts(in: &journal)
            return journal.intents
        }
    }

    func claimSignOut(_ intent: MatrixSignOutIntent) -> Bool {
        Self.gate.withLock {
            guard let journal = try? retirement.read(), journal.intents.contains(intent),
                  !journal.workspaceWipes.contains(where: { $0.issuer == intent.target.issuer }) else { return false }
            guard !Self.replays.values.values.contains(intent.target.issuer) else { return false }
            Self.replays.values[intent.id] = intent.target.issuer
            return true
        }
    }

    func releaseSignOut(_ intent: MatrixSignOutIntent) {
        Self.gate.withLock { _ = Self.replays.values.removeValue(forKey: intent.id) }
    }

    @discardableResult
    func changeSignOut(_ old: MatrixSignOutIntent, to updated: MatrixSignOutIntent?, installationEnded: Bool = false) throws -> Bool {
        try Self.gate.withLock {
            var journal = try retirement.read()
            guard let index = journal.intents.firstIndex(of: old) else { return false }
            let removedIDs: [UUID]
            if let updated {
                journal.intents[index] = updated
                removedIDs = []
            } else if installationEnded {
                removedIDs = journal.intents
                    .filter { $0.target == old.target && $0.installationId == old.installationId }
                    .map(\.id)
                journal.intents.removeAll { $0.target == old.target && $0.installationId == old.installationId }
            } else {
                removedIDs = [old.id]
                journal.intents.remove(at: index)
            }
            try retirement.save(journal)
            let scope = receiptScope
            for id in removedIDs {
                KeychainSessionVault.exchangeReceipts.remove(id, in: scope)
            }
            return true
        }
    }

    private static func signOutTarget(_ issuer: String, _ account: VaultAccount, _ origin: String) -> MatrixSignOutTarget? {
        let suffix = ":" + account.serverName
        guard account.userId.hasPrefix("@"), account.userId.hasSuffix(suffix) else { return nil }
        return MatrixSignOutTarget(issuer: issuer, subject: String(account.userId.dropFirst().dropLast(suffix.count)),
                                   homeserverOrigin: origin, serverName: account.serverName)
    }

    /// The caller resumes its HTTP task inside this transaction. Retirement can either fence the send,
    /// or see its durable admission when it runs. The gate is released immediately after task resumption.
    func submitExchange(_ id: UUID, binding: SessionVaultBinding, endpoint: MatrixSessionExchangeEndpoint,
                        installationId: String, fence: SessionFence, resume: () throws(MatrixClientFailure) -> Void) throws {
        try Self.gate.withLock {
            try fence.checkActive()
            guard !Task.isCancelled,
                  endpoint.serverName == binding.account.serverName,
                  let target = Self.signOutTarget(binding.issuer, binding.account, endpoint.origin),
                  let data = try item(Self.accountName(binding.issuer)).load(),
                  try IssuerVaultEntry.decode(data).installationId == installationId else {
                throw MatrixClientFailure.signedOut
            }
            var journal = try retirement.read()
            guard !journal.refuses(binding),
                  !journal.intents.contains(where: { $0.target.issuer == binding.issuer }),
                  !journal.workspaceWipes.contains(where: { $0.issuer == binding.issuer }),
                  !Self.replays.values.values.contains(binding.issuer) else {
                throw MatrixClientFailure.serviceUnavailable
            }
            try fence.checkActive()
            guard !Task.isCancelled else { throw MatrixClientFailure.signedOut }
            let inserted = !journal.admissions.contains(where: { $0.id == id })
            if inserted {
                journal.admissions.append(ExchangeAdmission(id: id, target: target,
                    organisationId: binding.organisationId, installationId: installationId))
                remember(binding, in: &journal)
                try retirement.save(journal)
            }
            do {
                try fence.checkActive()
                guard !Task.isCancelled else { throw MatrixClientFailure.signedOut }
                try resume()
            } catch {
                if inserted {
                    journal.admissions.removeAll { $0.id == id }
                    try retirement.save(journal)
                }
                throw error
            }
        }
    }

    /// Success can reach the caller while a different vault operation owns the storage gate.
    /// The pending admission survives a crash before either the receipt or the session is sealed.
    func recordIssuedExchange(_ id: UUID, token: String) {
        KeychainSessionVault.exchangeReceipts.keep(token, for: id, in: receiptScope)
        Task.detached {
            _ = self.recordExchangeAnswer(id, nonIssuing: false, issuedToken: token)
        }
    }

    @discardableResult
    func recordExchangeAnswer(_ id: UUID, nonIssuing: Bool, issuedToken: String? = nil) -> Bool {
        let scope = receiptScope
        do {
            try Self.gate.withLock {
                var journal = try retirement.read()
                if let index = journal.admissions.firstIndex(where: { $0.id == id }) {
                    if nonIssuing { journal.admissions.remove(at: index) }
                    else if let issuedToken { journal.admissions[index].issuedToken = issuedToken }
                    else { return }
                } else if let index = journal.intents.firstIndex(where: { $0.id == id }) {
                    // Retirement won the race with the HTTP receipt. Keep the receipt on its own
                    // intent, where it can be used if the realm route is no longer available.
                    if nonIssuing { journal.intents.remove(at: index) }
                    else if let issuedToken { journal.intents[index].accessToken = issuedToken }
                    else { return }
                } else {
                    KeychainSessionVault.exchangeReceipts.remove(id, in: scope)
                    return
                }
                try retirement.save(journal)
                KeychainSessionVault.exchangeReceipts.remove(id, in: scope)
            }
            return true
        } catch {
            return false
        }
    }

    private func clearSealedAdmission(_ binding: SessionVaultBinding, record: MatrixSessionRecord, installationId: String?) throws {
        let scope = receiptScope
        var journal = try retirement.read()
        let target = Self.signOutTarget(binding.issuer, binding.account, record.homeserverOrigin)
        let clearedIDs = journal.admissions.filter {
            $0.target == target && $0.installationId == installationId
                && (KeychainSessionVault.exchangeReceipts.token(for: $0.id, in: scope) ?? $0.issuedToken) == record.accessToken
        }.map(\.id)
        guard !clearedIDs.isEmpty else { return }
        let clearedSet = Set(clearedIDs)
        journal.admissions.removeAll { clearedSet.contains($0.id) }
        try retirement.save(journal)
        for id in clearedSet { KeychainSessionVault.exchangeReceipts.remove(id, in: scope) }
    }

    /// Seals every recoverable session and in-flight admission before deleting any row. A failed
    /// Keychain read aborts retirement. Authentication failure for an individual row skips that row.
    public func retireSessions(issuer: String?, workspace: SessionVaultBinding? = nil,
                               legacy: SessionVaultBinding? = nil, invalidating retire: () -> Void) throws {
        if let workspace, let issuer, workspace.issuer != issuer { throw KoderaMobileFfiError.invalidInput }
        try retireSessions(issuer: workspace?.issuer ?? issuer, workspace: workspace, legacy: legacy,
                           resuming: false, invalidating: retire)
    }

    private func retireSessions(issuer: String?, workspace: SessionVaultBinding?, legacy: SessionVaultBinding?,
                                resuming: Bool, invalidating retire: () -> Void) throws {
        try Self.gate.withLock {
            retire()
            var journal = try retirement.read()
            let workspaceItem = workspace.map(SignOutIntentStore.Workspace.init)
            if let workspaceItem {
                if resuming, !journal.workspaceWipes.contains(workspaceItem) { return }
                if !journal.workspaceWipes.contains(workspaceItem) { journal.workspaceWipes.append(workspaceItem) }
            }
            let bindings = journal.workspaces.compactMap(\.binding) + [legacy, workspace].compactMap { $0 }
            let names: Set<String>
            if let issuer { names = [Self.accountName(issuer)] }
            else { names = try Set(issuerItems() + bindings.map { Self.accountName($0.issuer) }) }

            func matches(_ rowIssuer: String, _ account: VaultAccount) -> Bool {
                (issuer == nil || issuer == rowIssuer) && (workspace == nil || workspace?.account == account)
            }
            var removals: [(String, IssuerVaultEntry)] = []
            for name in names {
                guard let data = try item(name).load(), let entry = try? IssuerVaultEntry.decode(data),
                      Self.accountName(entry.issuer) == name else { continue }
                let keyData = try item("key-" + name).load()
                var remaining = entry
                for (account, sealed) in entry.sessions where matches(entry.issuer, account) {
                    remaining.remove(account)
                    guard let keyData,
                          let plaintext = try? Kdv2SessionVaultCodec.open(sealed, issuer: entry.issuer, account: account, key: keyData),
                          let record = try? MatrixSessionRecord.decode(plaintext),
                          let target = Self.signOutTarget(entry.issuer, account, record.homeserverOrigin) else { continue }
                    let organisationId = workspace?.organisationId
                        ?? bindings.last { $0.issuer == entry.issuer && $0.account == account }?.organisationId
                    let installationId = MatrixSessionExchangeEndpoint.isExchangedDevice(record.deviceId)
                        ? entry.installationId : nil
                    journal.keep(MatrixSignOutIntent(id: UUID(), target: target, organisationId: organisationId,
                                                     installationId: installationId, accessToken: record.accessToken))
                }
                removals.append((name, remaining))
            }

            var matchedLegacy = false
            let legacyCiphertext = try sealedStore.load()
            if let ciphertext = legacyCiphertext, let legacyKey = try keyStore.load() {
                for binding in bindings where matches(binding.issuer, binding.account) {
                    guard let data = try? Kdv1SessionVaultCodec.open(organisationId: binding.organisationId,
                        deviceId: binding.deviceId, keyData: legacyKey, sealed: ciphertext),
                          let session = try? PersistedMatrixSession.decodeVaultData(data),
                          session.serverName == binding.account.serverName, session.userId == binding.account.userId,
                          let target = Self.signOutTarget(binding.issuer, binding.account, session.homeserverOrigin) else { continue }
                    journal.keep(MatrixSignOutIntent(id: UUID(), target: target, organisationId: binding.organisationId,
                                                     installationId: nil, accessToken: session.accessToken))
                    remember(binding, in: &journal)
                    matchedLegacy = true
                    break
                }
            }

            let retiringAdmissions = journal.admissions.filter { admission in
                guard issuer == nil || admission.target.issuer == issuer else { return false }
                guard let workspace else { return true }
                return admission.target.serverName == workspace.account.serverName
                    && admission.target.subject == Self.signOutTarget(workspace.issuer, workspace.account,
                                                                       admission.target.homeserverOrigin)?.subject
            }
            let retiringIDs = Set(retiringAdmissions.map(\.id))
            journal.admissions.removeAll { retiringIDs.contains($0.id) }
            let scope = receiptScope
            var consumedReceiptIDs: [UUID] = []
            for index in journal.intents.indices where journal.intents[index].accessToken == nil {
                let id = journal.intents[index].id
                if let token = KeychainSessionVault.exchangeReceipts.token(for: id, in: scope) {
                    journal.intents[index].accessToken = token
                    consumedReceiptIDs.append(id)
                }
            }
            for admission in retiringAdmissions {
                let retainedToken = KeychainSessionVault.exchangeReceipts.token(for: admission.id, in: scope)
                if retainedToken != nil { consumedReceiptIDs.append(admission.id) }
                journal.keep(MatrixSignOutIntent(id: admission.id, target: admission.target, organisationId: admission.organisationId,
                    installationId: admission.installationId,
                    accessToken: retainedToken ?? admission.issuedToken))
            }
            try retirement.save(journal)
            for id in consumedReceiptIDs { KeychainSessionVault.exchangeReceipts.remove(id, in: scope) }
            let liveIDs = Set(journal.admissions.map(\.id)).union(journal.intents.map(\.id))
            KeychainSessionVault.exchangeReceipts.pruneOrphans(in: scope, keeping: liveIDs)
            if let workspace {
                for (name, entry) in removals where entry.issuer == workspace.issuer {
                    try item(name).save(entry.encoded())
                }
            } else if let issuer {
                let name = Self.accountName(issuer)
                try item(name).wipe()
                try item("key-" + name).wipe()
            } else {
                try wipeItems()
            }
            if matchedLegacy { try retireLegacy() }
            if workspace == nil, matchedLegacy || legacyCiphertext == nil { try keyStore.wipe() }
            let count = journal.workspaces.count + journal.workspaceWipes.count + journal.closedWorkspaces.count
            journal.workspaces.removeAll {
                guard issuer == nil || $0.issuer == issuer else { return false }
                return workspace == nil || $0.organisationId == workspace?.organisationId
            }
            if let workspaceItem {
                journal.workspaceWipes.removeAll { $0 == workspaceItem }
                if !journal.closedWorkspaces.contains(workspaceItem) { journal.closedWorkspaces.append(workspaceItem) }
                try retirement.save(journal)
            } else {
                journal.workspaceWipes.removeAll { issuer == nil || $0.issuer == issuer }
                journal.closedWorkspaces.removeAll { issuer == nil || $0.issuer == issuer }
                if count != journal.workspaces.count + journal.workspaceWipes.count + journal.closedWorkspaces.count {
                    try retirement.save(journal)
                }
            }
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
        if let issuer {
            try retireSessions(issuer: issuer, invalidating: retire)
        } else {
            // First launch discards the previous installation's vault. Pending remote retirements
            // have their own journal and survive the wipe.
            try Self.gate.withLock {
                retire()
                try wipeItems()
                try sealedStore.wipe()
                try keyStore.wipe()
            }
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
    func issuerNames() -> [String] { stores.keys.filter { !$0.hasPrefix("key-") } }
    func wipe() { stores.removeAll() }
}

/// Accessed only under KeychainSessionVault's gate.
private final class SignOutClaims: @unchecked Sendable {
    var values: [UUID: String] = [:]
}


enum ReceiptScope: Hashable, Sendable {
    case keychain(service: String, account: String)
    case injected(UUID)
}

private struct ReceiptKey: Hashable, Sendable {
    let scope: ReceiptScope
    let id: UUID
}

/// A response can reach its seal callback without first waiting for the vault's storage gate.
private final class IssuedExchangeReceipts: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [ReceiptKey: String] = [:]
    func keep(_ token: String, for id: UUID, in scope: ReceiptScope) {
        lock.withLock { entries[ReceiptKey(scope: scope, id: id)] = token }
    }
    func token(for id: UUID, in scope: ReceiptScope) -> String? {
        lock.withLock { entries[ReceiptKey(scope: scope, id: id)] }
    }
    func remove(_ id: UUID, in scope: ReceiptScope) {
        lock.withLock { _ = entries.removeValue(forKey: ReceiptKey(scope: scope, id: id)) }
    }
    func pruneOrphans(in scope: ReceiptScope, keeping liveIDs: Set<UUID>) {
        lock.withLock {
            entries = entries.filter { $0.key.scope != scope || liveIDs.contains($0.key.id) }
        }
    }
}
