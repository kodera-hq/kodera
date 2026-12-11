import Foundation
import KoderaClient
import KoderaDomain
import Security
import XCTest
@testable import KoderaAuth

final class KeychainSessionVaultTests: XCTestCase {
    private func binding(_ issuer: String = "https://id.example.test", _ server: String = "a.example.test") throws -> SessionVaultBinding {
        try SessionVaultBinding(issuer: issuer, account: VaultAccount(serverName: server, userId: "@alice:" + server),
            organisationId: "00000000-0000-4000-8000-000000000001", deviceId: "fixture-device")
    }

    private func payload(_ binding: SessionVaultBinding) throws -> Data {
        try PersistedMatrixSession(homeserverOrigin: "https://" + binding.account.serverName, serverName: binding.account.serverName,
            userId: binding.account.userId, deviceId: "DEV", accessToken: "fixture-access", refreshToken: nil).encodeVaultData()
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
        let legacy = FaultStore(old), oldKey = InMemoryTokenStore(key)
        let entry = FaultStore(), newKey = FaultStore()
        func reopen() -> KeychainSessionVault {
            KeychainSessionVault(keyStore: oldKey, sealedStore: legacy, item: { $0.hasPrefix("key-") ? newKey : entry }, wipeItems: {})
        }
        let vault = reopen()
        for store in [entry, newKey, legacy] {
            store.failRead = true
            XCTAssertThrowsError(try vault.open(scope))
            store.failRead = false
        }
        for store in [newKey, entry] {
            store.failWrite = true
            XCTAssertThrowsError(try vault.open(scope))
            store.failWrite = false
        }
        try oldKey.save(Data(repeating: 8, count: 32))
        XCTAssertThrowsError(try vault.open(scope))
        try oldKey.save(key)
        let corrupt = try Kdv1SessionVaultCodec.seal(organisationId: scope.organisationId, deviceId: scope.deviceId,
                                                    keyData: key, plaintext: Data("invalid".utf8))
        try legacy.save(corrupt)
        XCTAssertThrowsError(try vault.open(scope))
        XCTAssertEqual(try legacy.load(), corrupt)
        XCTAssertNil(try entry.load())
        try legacy.save(old)
        legacy.failDelete = true
        XCTAssertThrowsError(try vault.open(scope))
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
        XCTAssertFalse(try vault.sealIfActive(raw, binding: scope) { !fence.isInvalidated })
        XCTAssertNil(try vault.item(KeychainSessionVault.accountName(scope.issuer)).load())
    }
}

/// Accessed synchronously by the failure-injection test.
private final class FaultStore: TokenStore, @unchecked Sendable {
    private var data: Data?
    var failRead = false, failWrite = false, failDelete = false
    init(_ data: Data? = nil) { self.data = data }
    func load() throws(TokenStoreFailure) -> Data? {
        guard !failRead else { throw .keychain(errSecInteractionNotAllowed) }
        return data
    }
    func save(_ data: Data) throws(TokenStoreFailure) {
        guard !failWrite else { throw .keychain(errSecInteractionNotAllowed) }
        self.data = data
    }
    func wipe() throws(TokenStoreFailure) {
        guard !failDelete else { throw .keychain(errSecInteractionNotAllowed) }
        data = nil
    }
}
