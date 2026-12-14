import Foundation
import KoderaClient
import KoderaDomain
import Security
import XCTest
@testable import KoderaAuth

final class KeychainSessionVaultTests: XCTestCase {
    private func binding(_ issuer: String = "https://id.example.test", _ server: String = "a.example.test",
                         org: String = "00000000-0000-4000-8000-000000000001") throws -> SessionVaultBinding {
        try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: server, userId: "@alice:" + server),
            organisationId: org, deviceId: "fixture-device")
    }

    private func payload(_ binding: SessionVaultBinding, deviceId: String = "DEV", token: String = "fixture-access") throws -> Data {
        try PersistedMatrixSession(homeserverOrigin: "https://" + binding.account.serverName, serverName: binding.account.serverName,
            userId: binding.account.userId, deviceId: deviceId, accessToken: token, refreshToken: nil).encodeVaultData()
    }

    func testEveryKeychainWriteIsDeviceOnly() throws {
        let vault = KeychainSessionVault()
        let account = KeychainSessionVault.accountName(try binding().issuer)
        for item in [vault.keyStore, vault.sealedStore, vault.item(account), vault.item("key-" + account), KeychainTokenStore()] {
            let store = try XCTUnwrap(item as? KeychainTokenStore)
            let data = Data("fixture".utf8)
            for attrs in [store.addAttributes(data), store.updateAttributes(data)] {
                XCTAssertEqual(attrs[kSecAttrAccessible as String] as? String, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
            }
            for query in [store.addAttributes(data), store.query] {
                XCTAssertEqual(query[kSecAttrSynchronizable as String] as? Bool, false)
                XCTAssertEqual(query[kSecUseDataProtectionKeychain as String] as? Bool, true)
            }
        }
    }

    func testMigrationCanResumeAfterAnyStoreFailure() throws {
        let scope = try binding(), key = Data(repeating: 3, count: 32)
        let plain = try payload(scope)
        let old = try Kdv1SessionVaultCodec.seal(organisationId: scope.organisationId, deviceId: scope.deviceId, keyData: key, plaintext: plain)
        let legacy = FaultStore(old), oldKey = FaultStore(key)
        let entry = FaultStore(), newKey = FaultStore()
        func reopen() -> KeychainSessionVault {
            KeychainSessionVault(keyStore: oldKey, sealedStore: legacy, item: { $0.hasPrefix("key-") ? newKey : entry }, wipeItems: {})
        }
        let vault = reopen()
        for store in [entry, newKey, legacy, oldKey] {
            store.failRead = true
            XCTAssertThrowsError(try vault.open(scope)) { XCTAssertTrue($0 is TokenStoreFailure) }
            store.failRead = false
        }
        for store in [newKey, entry] {
            store.failWrite = true
            XCTAssertThrowsError(try vault.open(scope)) { XCTAssertTrue($0 is TokenStoreFailure) }
            store.failWrite = false
        }
        legacy.failDelete = true
        XCTAssertThrowsError(try vault.open(scope)) { XCTAssertTrue($0 is TokenStoreFailure) }
        XCTAssertEqual(try Kdv1SessionVaultCodec.open(organisationId: scope.organisationId, deviceId: scope.deviceId,
                                                     keyData: XCTUnwrap(oldKey.load()), sealed: XCTUnwrap(legacy.load())), plain)

        // Simulate process loss after the entry commit and before the delete.
        let committed = try XCTUnwrap(entry.load())
        legacy.failDelete = false
        entry.failWrite = true
        let first = try reopen().open(scope)
        XCTAssertEqual(first.session?.accessToken, "fixture-access")
        XCTAssertNil(try legacy.load())
        XCTAssertEqual(try reopen().open(scope).installationId, first.installationId)
        XCTAssertEqual(try entry.load(), committed)
    }

    func testLegacySessionWaitsForItsWorkspaceAcrossOpensAndSeals() throws {
        let a = try binding()
        let b = try binding(a.issuer, "b.example.test", org: "00000000-0000-4000-8000-000000000002")
        // The same legacy organisation/device AAD still requires a matching Matrix account.
        let c = try binding("https://other.example.test", "c.example.test")
        let key = Data(repeating: 3, count: 32), plain = try payload(a)
        let old = try Kdv1SessionVaultCodec.seal(organisationId: a.organisationId, deviceId: a.deviceId,
            keyData: key, plaintext: plain)
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let oldKey = FileFixtureStore(url: directory.appendingPathComponent("kdv1-key"))
        let legacy = FileFixtureStore(url: directory.appendingPathComponent("kdv1-sealed"))
        try oldKey.save(key)
        try legacy.save(old)
        let vault = KeychainSessionVault(keyStore: oldKey, sealedStore: legacy)
        let id = try vault.open(b).installationId
        for scope in [b, c] {
            XCTAssertNil(try vault.open(scope).session)
            XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
            XCTAssertEqual(try vault.open(scope).session?.accessToken, "fixture-access")
            XCTAssertEqual(try Kdv1SessionVaultCodec.open(organisationId: a.organisationId, deviceId: a.deviceId,
                keyData: XCTUnwrap(vault.keyStore.load()), sealed: XCTUnwrap(legacy.load())), plain)
        }
        let migrated = try vault.open(a)
        XCTAssertEqual(migrated.installationId, id)
        XCTAssertEqual(migrated.session?.accessToken, "fixture-access")
        XCTAssertNil(try legacy.load())
        XCTAssertNotNil(try vault.open(b).session)
        XCTAssertNotNil(try vault.open(c).session)
    }

    func testMissingKeyAndUnreadableLegacySessionPermitFreshSignIn() throws {
        let scope = try binding(), key = Data(repeating: 3, count: 32)
        func seal(_ data: Data) throws -> Data {
            try Kdv1SessionVaultCodec.seal(organisationId: scope.organisationId, deviceId: scope.deviceId,
                keyData: key, plaintext: data)
        }
        let old = try seal(payload(scope))
        let cases: [(Data?, Data)] = [(nil, old), (Data(repeating: 4, count: 32), old),
            (key, Data([1])), (key, try seal(Data("invalid".utf8)))]
        for (oldKey, ciphertext) in cases {
            let legacy = InMemoryTokenStore(ciphertext)
            let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(oldKey), sealedStore: legacy)
            let blank = try vault.open(scope)
            XCTAssertNil(blank.session)
            XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
            let fresh = try vault.open(scope)
            XCTAssertEqual(fresh.session?.accessToken, "fixture-access")
            XCTAssertEqual(fresh.installationId, blank.installationId)
            XCTAssertEqual(try legacy.load(), ciphertext)
        }
    }

    func testRefreshKeepsDeviceMetadataAndReplacesUnreadableSessions() throws {
        let scope = try binding()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let id = try vault.open(scope).installationId
        let name = KeychainSessionVault.accountName(scope.issuer), store = vault.item(name)
        let key = try XCTUnwrap(vault.item("key-" + name).load())
        var entry = try IssuerVaultEntry.decode(XCTUnwrap(store.load()))
        let previous = try MatrixSessionRecord(role: .app, homeserverOrigin: "https://a.example.test",
            deviceId: "DEV", accessToken: "old", refreshToken: nil, issuedAtMs: 42, pusherIds: ["pusher-1"])
        func sealed(_ data: Data) throws -> Data {
            try Kdv2SessionVaultCodec.seal(data, issuer: scope.issuer, account: scope.account, key: key)
        }
        let original = try sealed(previous.encoded())
        try entry.insert(original, for: scope.account)
        try store.save(entry.encoded())

        XCTAssertTrue(try vault.sealIfActive(payload(scope, token: "rotated"), binding: scope) { true })
        let rotated = try XCTUnwrap(vault.open(scope).session)
        XCTAssertEqual(rotated.accessToken, "rotated")
        XCTAssertEqual(rotated.issuedAtMs, 42)
        XCTAssertEqual(rotated.pusherIds, ["pusher-1"])
        XCTAssertTrue(try vault.sealIfActive(payload(scope, deviceId: "NEW"), binding: scope) { true })
        let newDevice = try XCTUnwrap(vault.open(scope).session)
        XCTAssertGreaterThan(newDevice.issuedAtMs, 42)
        XCTAssertEqual(newDevice.pusherIds, [])

        var damaged = original
        damaged[damaged.count - 1] ^= 1
        for unreadable in [damaged, try sealed(Data("invalid".utf8))] {
            try entry.insert(unreadable, for: scope.account)
            try store.save(entry.encoded())
            XCTAssertNil(try vault.open(scope).session)
            XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
            let repaired = try vault.open(scope)
            XCTAssertEqual(repaired.installationId, id)
            XCTAssertEqual(repaired.session?.accessToken, "fixture-access")
        }
    }

    func testAStrictOpenThrowsForAnUnreadableRowAndLeavesItsBytesAlone() throws {
        let scope = try binding()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
        XCTAssertEqual(try vault.open(scope, allowUnreadableSession: false).session?.accessToken, "fixture-access")
        let name = KeychainSessionVault.accountName(scope.issuer), store = vault.item(name)
        let key = try XCTUnwrap(vault.item("key-" + name).load())
        var entry = try IssuerVaultEntry.decode(XCTUnwrap(store.load()))
        var tampered = try XCTUnwrap(entry.sessions[scope.account])
        tampered[tampered.count - 1] ^= 1
        // Authenticated, but not a session record.
        let invalidJSON = try Kdv2SessionVaultCodec.seal(Data("invalid".utf8), issuer: scope.issuer, account: scope.account, key: key)
        for unreadable in [tampered, invalidJSON] {
            try entry.insert(unreadable, for: scope.account)
            try store.save(entry.encoded())
            let stored = try XCTUnwrap(store.load())
            XCTAssertThrowsError(try vault.open(scope, allowUnreadableSession: false))
            XCTAssertEqual(try store.load(), stored, "a strict read never touches the row")
            // The default keeps reading it as an empty slot.
            XCTAssertNil(try vault.open(scope).session)
            XCTAssertEqual(try store.load(), stored)
        }
    }

    func testAStrictOpenOfAnEntryWithoutInstallationIdMintsNothingBeforeItThrows() throws {
        let scope = try binding()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let name = KeychainSessionVault.accountName(scope.issuer), store = vault.item(name), keyItem = vault.item("key-" + name)
        let key = Data(repeating: 7, count: 32)
        try keyItem.save(key)
        let invalidJSON = try Kdv2SessionVaultCodec.seal(Data("invalid".utf8), issuer: scope.issuer, account: scope.account, key: key)
        var tampered = try Kdv2SessionVaultCodec.seal(MatrixSessionRecord(role: .app, homeserverOrigin: "https://a.example.test",
            deviceId: "DEV", accessToken: "old", refreshToken: nil, issuedAtMs: 1, pusherIds: []).encoded(),
            issuer: scope.issuer, account: scope.account, key: key)
        tampered[tampered.count - 1] ^= 1
        for unreadable in [invalidJSON, tampered] {
            var entry = try IssuerVaultEntry(issuer: scope.issuer, installationId: nil)
            try entry.insert(unreadable, for: scope.account)
            try store.save(entry.encoded())
            let stored = try XCTUnwrap(store.load())
            XCTAssertNil(try IssuerVaultEntry.decode(stored).installationId)
            XCTAssertThrowsError(try vault.open(scope, allowUnreadableSession: false))
            XCTAssertEqual(try store.load(), stored, "a strict open that throws mints no installation ID")
            XCTAssertEqual(try keyItem.load(), key)
        }
    }

    func testAStrictOpenRefusesARowTheAppRefusesBeforeMintingAnInstallationId() throws {
        let scope = try binding()
        let legacyKey = InMemoryTokenStore(), legacySealed = InMemoryTokenStore()
        try legacyKey.save(Data(repeating: 3, count: 32))
        try legacySealed.save(Data("legacy-ciphertext".utf8))
        let vault = KeychainSessionVault(keyStore: legacyKey, sealedStore: legacySealed)
        let name = KeychainSessionVault.accountName(scope.issuer), store = vault.item(name), keyItem = vault.item("key-" + name)
        let key = Data(repeating: 7, count: 32)
        try keyItem.save(key)
        // An upgraded entry with no installation ID, whose row is canonical KDV2 JSON with a device ID the app
        // refuses.
        let row = try Kdv2SessionVaultCodec.seal(MatrixSessionRecord(role: .app, homeserverOrigin: "https://a.example.test",
            deviceId: "D!", accessToken: "mat_a", refreshToken: nil, issuedAtMs: 1, pusherIds: []).encoded(),
            issuer: scope.issuer, account: scope.account, key: key)
        var entry = try IssuerVaultEntry(issuer: scope.issuer, installationId: nil)
        try entry.insert(row, for: scope.account)
        try store.save(entry.encoded())
        let stored = try XCTUnwrap(store.load())
        // The vault alone reads it.
        let appCheck: (MatrixSessionRecord) -> Bool = { record in
            (try? PersistedMatrixSession(homeserverOrigin: record.homeserverOrigin, serverName: scope.account.serverName,
                userId: scope.account.userId, deviceId: record.deviceId, accessToken: record.accessToken,
                refreshToken: record.refreshToken)) != nil
        }
        XCTAssertFalse(appCheck(try MatrixSessionRecord.decode(Kdv2SessionVaultCodec.open(row, issuer: scope.issuer,
                                                                                         account: scope.account, key: key))))
        XCTAssertThrowsError(try vault.open(scope, allowUnreadableSession: false, validateRecord: appCheck))
        XCTAssertEqual(try store.load(), stored, "no installation ID minted")
        XCTAssertNil(try IssuerVaultEntry.decode(XCTUnwrap(store.load())).installationId)
        XCTAssertEqual(try keyItem.load(), key)
        XCTAssertEqual(try legacySealed.load(), Data("legacy-ciphertext".utf8), "no legacy item retired")
        XCTAssertEqual(try legacyKey.load(), Data(repeating: 3, count: 32))
        // A row the app accepts passes the same open, which then mints the installation ID.
        let valid = try Kdv2SessionVaultCodec.seal(MatrixSessionRecord(role: .app, homeserverOrigin: "https://a.example.test",
            deviceId: "KDRVALIDDEVICE", accessToken: "mat_a", refreshToken: nil, issuedAtMs: 1, pusherIds: []).encoded(),
            issuer: scope.issuer, account: scope.account, key: key)
        try entry.insert(valid, for: scope.account)
        try store.save(entry.encoded())
        let opened = try vault.open(scope, allowUnreadableSession: false, validateRecord: appCheck)
        XCTAssertEqual(opened.session?.deviceId, "KDRVALIDDEVICE")
        XCTAssertNotNil(try IssuerVaultEntry.decode(XCTUnwrap(store.load())).installationId)
    }

    func testSwitchPreservesOtherWorkspacesAndIssuersAndRetiresOnlyTheTarget() throws {
        let a = try binding(), b = try binding(a.issuer, "b.example.test"), c = try binding("https://other.example.test")
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        for scope in [a, b, c] {
            XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
        }
        let id = try vault.open(a).installationId
        XCTAssertEqual(id, try vault.open(b).installationId)
        XCTAssertNotEqual(id, try vault.open(c).installationId)
        for scope in [a, b, c] {
            XCTAssertEqual(try vault.open(scope).session?.homeserverOrigin, "https://" + scope.account.serverName)
        }
        try vault.retireAndWipe(issuer: c.issuer) {}
        XCTAssertNil(try vault.open(c).session)
        XCTAssertEqual(id, try vault.open(a).installationId)
        XCTAssertNotNil(try vault.open(b).session)
    }

    func testLateSealCannotRecreateRetiredVault() async throws {
        let scope = try binding(), raw = try payload(scope), fence = SessionFence()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        try await withThrowingTaskGroup(of: Void.self) { group in
            for _ in 0..<32 {
                group.addTask { _ = try vault.sealIfActive(raw, binding: scope) { !fence.isInvalidated } }
            }
            group.addTask { try vault.retireAndWipe { fence.invalidate() } }
            try await group.waitForAll()
        }
        XCTAssertThrowsError(try vault.open(scope, isActive: { !fence.isInvalidated }))
        XCTAssertFalse(try vault.sealIfActive(raw, binding: scope) { !fence.isInvalidated })
        XCTAssertNil(try vault.item(KeychainSessionVault.accountName(scope.issuer)).load())
    }
}

extension KeychainSessionVaultTests {
    /// The seal's own Keychain read can block; a caller that gave up meanwhile writes nothing.
    func testASealWhoseCallerGaveUpDuringItsOwnKeychainReadWritesNothing() throws {
        let scope = try binding()
        let items = ReadHookItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: {})
        _ = try vault.open(scope)
        let writes = items.writes
        let active = LockedFlag(true)
        // The issuer entry's read, inside the seal: the caller is cancelled while it blocks.
        items.onNextLoad = { active.value = false }
        XCTAssertFalse(try vault.sealIfActive(payload(scope), binding: scope) { active.value })
        XCTAssertEqual(items.writes, writes)
        XCTAssertNil(try vault.open(scope).session)
        // A caller still active is written as before.
        XCTAssertTrue(try vault.sealIfActive(payload(scope), binding: scope) { true })
        XCTAssertEqual(try vault.open(scope).session?.accessToken, "fixture-access")
    }
}

private final class LockedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Bool
    init(_ value: Bool) { current = value }
    var value: Bool {
        get { lock.withLock { current } }
        set { lock.withLock { current = newValue } }
    }
}

/// In-memory vault items counting writes; one load can run a hook (standing in for a blocked Keychain read).
private final class ReadHookItems: @unchecked Sendable {
    private let lock = NSLock()
    private var stores: [String: InMemoryTokenStore] = [:]
    private var _writes = 0
    private var hook: (@Sendable () -> Void)?
    var writes: Int { lock.withLock { _writes } }
    var onNextLoad: (@Sendable () -> Void)? {
        get { lock.withLock { hook } }
        set { lock.withLock { hook = newValue } }
    }

    func item(_ name: String) -> any TokenStore {
        let inner: InMemoryTokenStore = lock.withLock {
            if let store = stores[name] { return store }
            let store = InMemoryTokenStore()
            stores[name] = store
            return store
        }
        return HookItem(inner: inner, owner: self)
    }

    fileprivate func willLoad() {
        let run = lock.withLock { () -> (@Sendable () -> Void)? in defer { hook = nil }; return hook }
        run?()
    }
    fileprivate func didSave() { lock.withLock { _writes += 1 } }

    private final class HookItem: TokenStore, @unchecked Sendable {
        let inner: InMemoryTokenStore
        let owner: ReadHookItems
        init(inner: InMemoryTokenStore, owner: ReadHookItems) { self.inner = inner; self.owner = owner }
        func load() throws(TokenStoreFailure) -> Data? { owner.willLoad(); return try inner.load() }
        func save(_ data: Data) throws(TokenStoreFailure) { try inner.save(data); owner.didSave() }
        func wipe() throws(TokenStoreFailure) { try inner.wipe() }
    }
}

/// Independent loads read the persisted legacy bytes, including after another workspace saves.
private struct FileFixtureStore: TokenStore {
    let url: URL

    func load() throws(TokenStoreFailure) -> Data? {
        do { return try Data(contentsOf: url) }
        catch CocoaError.fileReadNoSuchFile { return nil }
        catch { throw .keychain(errSecIO) }
    }

    func save(_ data: Data) throws(TokenStoreFailure) {
        do { try data.write(to: url, options: .atomic) }
        catch { throw .keychain(errSecIO) }
    }

    func wipe() throws(TokenStoreFailure) {
        do { try FileManager.default.removeItem(at: url) }
        catch CocoaError.fileNoSuchFile { return }
        catch { throw .keychain(errSecIO) }
    }
}

/// Accessed by failure-injection tests (including detached receipt writers).
private final class FaultStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var _data: Data?
    private var _failRead = false
    private var _failWrite = false
    private var _failDelete = false
    private var _onNextSave: (@Sendable () -> Void)?
    private var _onFailedRead: (@Sendable () -> Void)?
    private var _onFailedWrite: (@Sendable () -> Void)?
    var failRead: Bool {
        get { lock.withLock { _failRead } }
        set { lock.withLock { _failRead = newValue } }
    }
    var failWrite: Bool {
        get { lock.withLock { _failWrite } }
        set { lock.withLock { _failWrite = newValue } }
    }
    var failDelete: Bool {
        get { lock.withLock { _failDelete } }
        set { lock.withLock { _failDelete = newValue } }
    }
    var onNextSave: (@Sendable () -> Void)? {
        get { lock.withLock { _onNextSave } }
        set { lock.withLock { _onNextSave = newValue } }
    }
    var onFailedRead: (@Sendable () -> Void)? {
        get { lock.withLock { _onFailedRead } }
        set { lock.withLock { _onFailedRead = newValue } }
    }
    var onFailedWrite: (@Sendable () -> Void)? {
        get { lock.withLock { _onFailedWrite } }
        set { lock.withLock { _onFailedWrite = newValue } }
    }
    init(_ data: Data? = nil) { self._data = data }
    func load() throws(TokenStoreFailure) -> Data? {
        let (fail, value, failedHook): (Bool, Data?, (@Sendable () -> Void)?) = lock.withLock {
            (_failRead, _data, _failRead ? _onFailedRead : nil)
        }
        if fail {
            failedHook?()
            throw .keychain(errSecInteractionNotAllowed)
        }
        return value
    }
    func save(_ data: Data) throws(TokenStoreFailure) {
        let (fail, failedHook): (Bool, (@Sendable () -> Void)?) = lock.withLock {
            if _failWrite {
                let hook = _onFailedWrite
                _onFailedWrite = nil
                return (true, hook)
            }
            return (false, nil)
        }
        if fail {
            failedHook?()
            throw .keychain(errSecInteractionNotAllowed)
        }
        let hook: (@Sendable () -> Void)? = lock.withLock {
            _data = data
            let next = _onNextSave
            _onNextSave = nil
            return next
        }
        hook?()
    }
    func wipe() throws(TokenStoreFailure) {
        let fail = lock.withLock {
            if _failDelete { return true }
            _data = nil
            return false
        }
        guard !fail else { throw .keychain(errSecInteractionNotAllowed) }
    }
}

extension KeychainSessionVaultTests {
    func testFenceClosedDuringAdmissionSaveRollsBackBeforeResume() throws {
        let scope = try binding()
        let fence = SessionFence()
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry }, wipeItems: {}, retirement: journal)
        let installation = try vault.open(scope).installationId
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        journalBytes.onNextSave = fence.invalidate

        XCTAssertThrowsError(try vault.submitExchange(UUID(), binding: scope, endpoint: endpoint,
                                                       installationId: installation, fence: fence) {
            XCTFail("the cancelled exchange must never resume")
        }) {
            XCTAssertEqual($0 as? MatrixClientFailure, .signedOut)
        }
        XCTAssertTrue(try journal.read().admissions.isEmpty)
        try vault.retireSessions(issuer: scope.issuer) {}
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)
    }

    func testColdIssuerRetirementKeepsTheLegacyBindingUntilBothItemsAreWiped() throws {
        let scope = try binding()
        let oldKey = Data(repeating: 3, count: 32)
        let old = try Kdv1SessionVaultCodec.seal(organisationId: scope.organisationId, deviceId: scope.deviceId,
            keyData: oldKey, plaintext: payload(scope))
        let legacy = FaultStore(old), legacyKey = FaultStore(oldKey)
        let entry = FaultStore(), entryKey = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: InMemoryTokenStore())
        func launch() -> KeychainSessionVault {
            KeychainSessionVault(keyStore: legacyKey, sealedStore: legacy,
                item: { $0.hasPrefix("key-") ? entryKey : entry }, wipeItems: {}, retirement: journal)
        }
        let original = launch()
        try original.rememberWorkspace(scope, fence: SessionFence())
        entry.failDelete = true
        XCTAssertThrowsError(try original.retireSessions(issuer: scope.issuer) {})
        XCTAssertEqual(try original.pendingSignOuts().map(\.accessToken), ["fixture-access"])
        XCTAssertEqual(try original.knownWorkspaces(issuer: scope.issuer).map(\.organisationId), [scope.organisationId])
        XCTAssertEqual(try legacy.load(), old)
        XCTAssertEqual(try legacyKey.load(), oldKey)

        entry.failDelete = false
        legacyKey.failDelete = true
        let interruptedAgain = launch()
        XCTAssertThrowsError(try interruptedAgain.retireSessions(issuer: scope.issuer) {})
        XCTAssertNil(try legacy.load())
        XCTAssertEqual(try interruptedAgain.knownWorkspaces(issuer: scope.issuer).map(\.organisationId), [scope.organisationId])

        legacyKey.failDelete = false
        let relaunched = launch()
        try relaunched.retireSessions(issuer: scope.issuer) {}
        XCTAssertNil(try legacy.load())
        XCTAssertNil(try legacyKey.load())
        XCTAssertTrue(try relaunched.knownWorkspaces(issuer: scope.issuer).isEmpty)
        XCTAssertEqual(try relaunched.pendingSignOuts().map(\.accessToken), ["fixture-access"])
    }

    func testRetirementSkipsACorruptRowAndKeepsANonmatchingLegacySlot() throws {
        let a = try binding()
        let b = try binding(a.issuer, "b.example.test", org: "00000000-0000-4000-8000-000000000002")
        let c = try binding("https://other.example.test", "c.example.test", org: "00000000-0000-4000-8000-000000000003")
        let key = Data(repeating: 3, count: 32)
        let old = try Kdv1SessionVaultCodec.seal(organisationId: c.organisationId, deviceId: c.deviceId,
            keyData: key, plaintext: payload(c, token: "legacy-c"))
        let legacy = InMemoryTokenStore(old)
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(key), sealedStore: legacy)
        XCTAssertTrue(try vault.sealIfActive(payload(a, token: "token-a"), binding: a) { true })
        XCTAssertTrue(try vault.sealIfActive(payload(b, token: "token-b"), binding: b) { true })
        let entryStore = vault.item(KeychainSessionVault.accountName(a.issuer))
        var entry = try IssuerVaultEntry.decode(XCTUnwrap(entryStore.load()))
        var corrupt = try XCTUnwrap(entry.sessions[a.account])
        corrupt[corrupt.index(before: corrupt.endIndex)] ^= 1
        try entry.insert(corrupt, for: a.account)
        try entryStore.save(entry.encoded())

        try vault.retireSessions(issuer: a.issuer, legacy: a) {}
        XCTAssertNil(try vault.existingSession(b))
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), ["token-b"])
        XCTAssertEqual(try legacy.load(), old)

        try vault.retireSessions(issuer: nil, legacy: c) {}
        XCTAssertNil(try legacy.load())
        XCTAssertEqual(Set(try vault.pendingSignOuts().compactMap(\.accessToken)), ["token-b", "legacy-c"])
    }

    func testFailedReceiptJournalSaveKeepsInMemoryIssuedTokenForRetirement() throws {
        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry },
            wipeItems: {},
            retirement: journal
        )
        let installation = try vault.open(scope).installationId
        let attempt = UUID()
        let fence = SessionFence()
        try vault.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: fence) {}

        // Synchronously wait until the detached writer actually hits the injected save failure.
        let writeFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedWrite = { writeFailed.signal() }
        journalBytes.failWrite = true
        vault.recordIssuedExchange(attempt, token: "mat_fallback_kept")
        XCTAssertEqual(writeFailed.wait(timeout: .now() + 2), .success, "detached receipt write must hit injected failure")

        // Journal recovers before retirement: retirement itself persists the retained token.
        journalBytes.failWrite = false
        try vault.retireSessions(issuer: scope.issuer) {}
        // Verify durability directly from the persisted journal BEFORE calling pendingSignOuts().
        XCTAssertEqual(try journal.read().intents.map(\.accessToken), ["mat_fallback_kept"])
        let intents = try vault.pendingSignOuts()
        XCTAssertEqual(intents.count, 1)
        XCTAssertEqual(intents.first?.accessToken, "mat_fallback_kept")
    }

    func testLateFailedReceiptAfterTokenlessRetirementIsReconciledByPendingSignOuts() throws {
        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry },
            wipeItems: {},
            retirement: journal
        )
        let installation = try vault.open(scope).installationId
        let attempt = UUID()
        let fence = SessionFence()
        try vault.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: fence) {}

        // Retirement runs first and persists a tokenless intent.
        try vault.retireSessions(issuer: scope.issuer) {}
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])

        // Late HTTP success arrives while journal writes fail; wait deterministically for the failed write.
        let writeFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedWrite = { writeFailed.signal() }
        journalBytes.failWrite = true
        vault.recordIssuedExchange(attempt, token: "mat_late_fallback")
        XCTAssertEqual(writeFailed.wait(timeout: .now() + 2), .success, "detached late receipt write must hit injected failure")

        // While journal writes still fail, pendingSignOuts() must return the persisted tokenless
        // snapshot (never exposing an unsaved token) while keeping the in-memory receipt intact.
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])
        XCTAssertEqual(try journal.read().intents.map(\.accessToken), [nil])

        // Once storage recovers, pendingSignOuts() reconciles the retained receipt into the persisted intent.
        journalBytes.failWrite = false
        let reconciled = try vault.pendingSignOuts()
        XCTAssertEqual(reconciled.count, 1)
        XCTAssertEqual(reconciled.first?.accessToken, "mat_late_fallback")
        // Verify durability directly from the underlying store (independent of in-memory receipts).
        XCTAssertEqual(try journal.read().intents.first?.accessToken, "mat_late_fallback")
    }

    func testChangeSignOutRemovalReleasesRetainedReceiptFromMemory() throws {
        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry },
            wipeItems: {},
            retirement: journal
        )
        let installation = try vault.open(scope).installationId
        let attempt = UUID()
        let fence = SessionFence()
        try vault.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: fence) {}

        // Retirement persists a tokenless intent; late receipt arrives while journal writes fail.
        try vault.retireSessions(issuer: scope.issuer) {}
        let tokenlessIntent = try XCTUnwrap(try vault.pendingSignOuts().first)
        XCTAssertNil(tokenlessIntent.accessToken)

        let writeFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedWrite = { writeFailed.signal() }
        journalBytes.failWrite = true
        vault.recordIssuedExchange(attempt, token: "mat_cleared_on_removal")
        XCTAssertEqual(writeFailed.wait(timeout: .now() + 2), .success, "detached late receipt write must hit injected failure")

        // Reconciliation fails while writes are still failing, so the tokenless intent is claimed.
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])

        // Storage recovers while sign-out succeeds: durable removal must also evict the retained receipt.
        journalBytes.failWrite = false
        XCTAssertTrue(try vault.changeSignOut(tokenlessIntent, to: nil, installationEnded: true))
        XCTAssertTrue(try journal.read().intents.isEmpty)

        // Re-inserting the same tokenless intent ID must NOT resurrect the evicted bearer from memory.
        var checkJournal = try journal.read()
        checkJournal.intents = [tokenlessIntent]
        try journal.save(checkJournal)
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])
    }

    func testLateReceiptAfterSignOutRemovalAndTransientReadFailureIsPrunedOnRecovery() throws {
        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry },
            wipeItems: {},
            retirement: journal
        )
        let installation = try vault.open(scope).installationId
        let attempt = UUID()
        let fence = SessionFence()
        try vault.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: fence) {}

        // Retirement persists a tokenless intent and sign-out durably removes it BEFORE the late receipt arrives.
        try vault.retireSessions(issuer: scope.issuer) {}
        let tokenlessIntent = try XCTUnwrap(try vault.pendingSignOuts().first)
        XCTAssertTrue(try vault.changeSignOut(tokenlessIntent, to: nil, installationEnded: true))
        XCTAssertTrue(try journal.read().intents.isEmpty)

        // Late exchange receipt arrives while journal reads fail transiently.
        let readFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedRead = { readFailed.signal() }
        journalBytes.failRead = true
        vault.recordIssuedExchange(attempt, token: "fixture-orphan")
        XCTAssertEqual(readFailed.wait(timeout: .now() + 2), .success, "detached receipt read must hit injected failure")

        // Once storage recovers, pendingSignOuts() must prune the orphaned receipt even with zero intents.
        journalBytes.failRead = false
        journalBytes.onFailedRead = nil
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)

        // Re-inserting the same intent ID must NOT resurrect the pruned orphan bearer.
        var checkJournal = try journal.read()
        checkJournal.intents = [tokenlessIntent]
        try journal.save(checkJournal)
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])
    }

    func testLateReceiptAfterSignOutRemovalAndTransientReadFailureIsPrunedByRetireSessionsAndScopedPerJournal() throws {
        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let journalBytes = FaultStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let entry = InMemoryTokenStore(), key = InMemoryTokenStore()
        let vault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? key : entry },
            wipeItems: {},
            retirement: journal
        )
        let installation = try vault.open(scope).installationId
        let attempt = UUID()
        let fence = SessionFence()
        try vault.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: fence) {}

        // Independent vault B backed by a separate journal must NOT prune vault A's live receipt.
        let otherVault = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { _ in InMemoryTokenStore() },
            wipeItems: {},
            retirement: SignOutIntentStore(key: InMemoryTokenStore(), sealed: InMemoryTokenStore())
        )
        let writeFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedWrite = { writeFailed.signal() }
        journalBytes.failWrite = true
        vault.recordIssuedExchange(attempt, token: "fixture-scoped")
        XCTAssertEqual(writeFailed.wait(timeout: .now() + 2), .success)
        XCTAssertTrue(try otherVault.pendingSignOuts().isEmpty)
        journalBytes.failWrite = false
        journalBytes.onFailedWrite = nil
        try vault.retireSessions(issuer: scope.issuer) {}
        let scopedIntent = try XCTUnwrap(try journal.read().intents.first)
        XCTAssertEqual(scopedIntent.accessToken, "fixture-scoped")
        XCTAssertTrue(try vault.changeSignOut(scopedIntent, to: nil, installationEnded: true))

        // Now test orphan pruning via retireSessions() alone (without calling pendingSignOuts() first).
        let attempt2 = UUID()
        let installation2 = try vault.open(scope).installationId
        try vault.submitExchange(attempt2, binding: scope, endpoint: endpoint, installationId: installation2, fence: SessionFence()) {}
        try vault.retireSessions(issuer: scope.issuer) {}
        let tokenlessIntent2 = try XCTUnwrap(try journal.read().intents.first(where: { $0.id == attempt2 }))
        XCTAssertNil(tokenlessIntent2.accessToken)
        XCTAssertTrue(try vault.changeSignOut(tokenlessIntent2, to: nil, installationEnded: true))

        let readFailed = DispatchSemaphore(value: 0)
        journalBytes.onFailedRead = { readFailed.signal() }
        journalBytes.failRead = true
        vault.recordIssuedExchange(attempt2, token: "fixture-retired")
        XCTAssertEqual(readFailed.wait(timeout: .now() + 2), .success)

        // Storage recovers and retireSessions() runs directly (before any pendingSignOuts() call).
        journalBytes.failRead = false
        journalBytes.onFailedRead = nil
        try vault.retireSessions(issuer: scope.issuer) {}

        // Re-inserting attempt2's tokenless intent must NOT resurrect the bearer pruned by retireSessions().
        var checkJournal = try journal.read()
        checkJournal.intents = [tokenlessIntent2]
        try journal.save(checkJournal)
        XCTAssertEqual(try vault.pendingSignOuts().map(\.accessToken), [nil])
    }

    func testReceiptScopeDistinguishesKeychainPairsValueStoresAndSameIntentUUIDAcrossJournals() throws {
        // 1. Structured Keychain pairs with colons in service vs account must not collide.
        let kcA = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { _ in InMemoryTokenStore() },
            wipeItems: {},
            retirement: SignOutIntentStore(
                key: KeychainTokenStore(service: "a:b", account: "k"),
                sealed: KeychainTokenStore(service: "a:b", account: "c")
            )
        )
        let kcB = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { _ in InMemoryTokenStore() },
            wipeItems: {},
            retirement: SignOutIntentStore(
                key: KeychainTokenStore(service: "a", account: "k"),
                sealed: KeychainTokenStore(service: "a", account: "b:c")
            )
        )
        XCTAssertNotEqual(kcA.receiptScope, kcB.receiptScope)

        // 2. Two value-type TokenStore structs must get distinct stable scopes and isolate lookups.
        struct ValueTokenStore: TokenStore {
            let box: FaultStore
            func load() throws(TokenStoreFailure) -> Data? { try box.load() }
            func save(_ data: Data) throws(TokenStoreFailure) { try box.save(data) }
            func wipe() throws(TokenStoreFailure) { try box.wipe() }
        }

        let scope = try binding()
        let endpoint = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://\(scope.account.serverName)/_kodera/matrix/session", serverName: scope.account.serverName))
        let boxA = FaultStore()
        let journalA = SignOutIntentStore(key: InMemoryTokenStore(), sealed: ValueTokenStore(box: boxA))
        let entryA = InMemoryTokenStore(), keyA = InMemoryTokenStore()
        let vaultA = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? keyA : entryA },
            wipeItems: {},
            retirement: journalA
        )

        let boxB = FaultStore()
        let journalB = SignOutIntentStore(key: InMemoryTokenStore(), sealed: ValueTokenStore(box: boxB))
        let vaultB = KeychainSessionVault(
            keyStore: InMemoryTokenStore(),
            sealedStore: InMemoryTokenStore(),
            item: { _ in InMemoryTokenStore() },
            wipeItems: {},
            retirement: journalB
        )
        XCTAssertNotEqual(vaultA.receiptScope, vaultB.receiptScope)

        let installation = try vaultA.open(scope).installationId
        let attempt = UUID()
        try vaultA.submitExchange(attempt, binding: scope, endpoint: endpoint, installationId: installation, fence: SessionFence()) {}
        try vaultA.retireSessions(issuer: scope.issuer) {}
        let tokenlessIntent = try XCTUnwrap(try journalA.read().intents.first)

        // Copy the exact same tokenless intent UUID into journalB before vaultA receives its failed receipt.
        var copyB = try journalB.read()
        copyB.intents = [tokenlessIntent]
        try journalB.save(copyB)

        let writeFailed = DispatchSemaphore(value: 0)
        boxA.onFailedWrite = { writeFailed.signal() }
        boxA.failWrite = true
        vaultA.recordIssuedExchange(attempt, token: "fixture-isolated")
        XCTAssertEqual(writeFailed.wait(timeout: .now() + 2), .success)

        // Reconciling vaultB with the copied intent UUID must NOT steal or prune vaultA's bearer.
        XCTAssertEqual(try vaultB.pendingSignOuts().map(\.accessToken), [nil])
        boxA.failWrite = false
        boxA.onFailedWrite = nil
        XCTAssertEqual(try vaultA.pendingSignOuts().map(\.accessToken), ["fixture-isolated"])
    }
}
