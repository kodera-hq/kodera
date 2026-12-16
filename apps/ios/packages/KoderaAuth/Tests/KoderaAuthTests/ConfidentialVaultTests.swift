import XCTest
import Foundation
import Security
import CryptoKit
import Darwin
@testable import KoderaAuth

/// Software P-256 exercises the real Security ECIES implementation deterministically on hosts
/// without an enclave. Physical-device enclave availability remains a separate qualification.
private final class VaultKeychainFixture: ConfidentialKeychainBackend, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]
    private var keys: [String: SecKey] = [:]
    private var unavailable = false
    private var refused: OSStatus?
    private var deletionFails = false
    private var refusedDeleteSuffix: String?
    private var refusedWrite: (suffix: String, remaining: Int)?
    func setUnavailable(_ value: Bool) { lock.withLock { unavailable = value } }
    func refuse(_ status: OSStatus?) { lock.withLock { refused = status } }
    func failDeletion() { lock.withLock { deletionFails = true } }
    func failNextDelete(suffix: String) { lock.withLock { refusedDeleteSuffix = suffix } }
    func failWrite(suffix: String, matchingWrite: Int = 1) {
        lock.withLock { refusedWrite = (suffix, matchingWrite) }
    }
    func loseKeys() { lock.withLock { keys.removeAll() } }
    var itemCount: Int { lock.withLock { items.count } }
    var keyCount: Int { lock.withLock { keys.count } }
    func read(_ alias: String) throws -> Data? {
        try lock.withLock {
            if let refused { throw ConfidentialKeychainFailure(refused) }
            return items[alias]
        }
    }
    func write(_ data: Data, alias: String) throws {
        try lock.withLock {
            if let refused { throw ConfidentialKeychainFailure(refused) }
            if let failure = refusedWrite, alias.hasSuffix(failure.suffix) {
                if failure.remaining == 1 {
                    refusedWrite = nil
                    throw ConfidentialKeychainFailure(errSecInteractionNotAllowed)
                }
                refusedWrite = (failure.suffix, failure.remaining - 1)
            }
            items[alias] = data
        }
    }
    func delete(_ alias: String) throws {
        try lock.withLock {
            if deletionFails { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            if let suffix = refusedDeleteSuffix, alias.hasSuffix(suffix) {
                refusedDeleteSuffix = nil
                throw ConfidentialKeychainFailure(errSecInteractionNotAllowed)
            }
            items.removeValue(forKey: alias)
        }
    }
    func aliases(prefix: String) throws -> [String] { lock.withLock { items.keys.filter { $0.hasPrefix(prefix) } } }
    func createSecureEnclaveKey(_ alias: String) throws {
        try lock.withLock {
            if unavailable { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            var error: Unmanaged<CFError>?
            let attributes: [String: Any] = [kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
                kSecAttrKeyClass as String: kSecAttrKeyClassPrivate, kSecAttrKeySizeInBits as String: 256]
            let privateBytes = P256.KeyAgreement.PrivateKey().x963Representation
            guard let key = SecKeyCreateWithData(privateBytes as CFData, attributes as CFDictionary, &error) else {
                throw ConfidentialKeychainFailure(errSecNotAvailable)
            }
            keys[alias] = key
        }
    }
    func wrap(_ data: Data, keyAlias: String) throws -> Data {
        try lock.withLock {
            guard let key = keys[keyAlias], let publicKey = SecKeyCopyPublicKey(key) else {
                throw ConfidentialKeychainFailure(errSecItemNotFound)
            }
            var error: Unmanaged<CFError>?
            guard let result = SecKeyCreateEncryptedData(publicKey,
                .eciesEncryptionCofactorVariableIVX963SHA256AESGCM, data as CFData, &error) else {
                throw ConfidentialKeychainFailure(errSecInvalidKeyRef)
            }
            return result as Data
        }
    }
    func unwrap(_ data: Data, keyAlias: String) throws -> Data {
        try lock.withLock {
            guard let key = keys[keyAlias] else { throw ConfidentialKeychainFailure(errSecItemNotFound) }
            var error: Unmanaged<CFError>?
            guard let result = SecKeyCreateDecryptedData(key,
                .eciesEncryptionCofactorVariableIVX963SHA256AESGCM, data as CFData, &error) else {
                throw ConfidentialKeychainFailure(errSecInvalidKeyRef)
            }
            return result as Data
        }
    }
    func deleteKey(_ alias: String) throws {
        try lock.withLock {
            if deletionFails { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            keys.removeValue(forKey: alias)
        }
    }
    func keyExists(_ alias: String) throws -> Bool { lock.withLock { keys[alias] != nil } }
    func keyAliases(prefix: String) throws -> [String] { lock.withLock { keys.keys.filter { $0.hasPrefix(prefix) } } }
}

final class ConfidentialVaultTests: XCTestCase, @unchecked Sendable {
    private let scope = ConfidentialRoomScope(ownerID: "owner", orgID: "org", membershipID: "membership",
        devicePublicKey: String(repeating: "24", count: 32), deviceID: "device", roomID: "room")
    private func data(_ text: String) -> Data { Data(text.utf8) }
    private func bytes(_ value: ConfidentialSecretBytes) -> Data { value.withUnsafeBytes { Data($0) } }
    private func fixture() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("vault-test-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: false)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }
    private func device(host: UInt64 = 0, native: UInt64 = 0, advance: Bool = false,
                        kmve1: Data? = nil) -> ConfidentialDeviceCasRequest {
        .init(expectedHostGen: host, newHostGen: host + 1, expectedDeviceNativeGen: native,
              newNativeGen: native + (advance ? 1 : 0), kmve1: kmve1 ?? data("KMVE1-envelope-\(host)"),
              checkpoint: data("device-\(native)"), httpRecord: data("http-\(host)"))
    }
    private func room(generation: UInt64 = 1, pin: ConfidentialHistoryPin? = nil,
                      checkpoint: Data? = nil, sends: [ConfidentialPendingSend] = []) -> ConfidentialRoomCasRequest {
        .init(scope: scope, expectedRoomGen: generation - 1, roomGen: generation,
              expectedMarksGen: generation - 1, marksGen: generation, epoch: 1, cursor: generation,
              checkpoint: checkpoint ?? (data("KRH1") + Data(repeating: 0, count: 8)
                  + data(generation == 1 ? "KRI1" : "KDR1") + Data(repeating: UInt8(generation), count: 40)),
              marks: data("marks-\(generation)"), pendingSends: sends, historyPin: pin)
    }
    @discardableResult private func initial(_ store: AtomicConfidentialVaultStore) throws -> ConfidentialCasAck {
        let welcome = ConfidentialWelcomeBinding(epoch: 1, sequence: 1, envelopeID: "welcome", digest: Data(repeating: 3, count: 32))
        let result = try store.compareAndSwapInitialRoom(.init(scope: scope, device: device(), room: room(), welcome: welcome))
        guard case .committed(let ack) = result else { throw ConfidentialVaultError.hostStorageConflict }
        return ack
    }
    private func failure(_ expected: ConfidentialVaultError, file: StaticString = #filePath, line: UInt = #line,
                         _ work: () throws -> Void) {
        XCTAssertThrowsError(try work(), file: file, line: line) { XCTAssertEqual($0 as? ConfidentialVaultError, expected, file: file, line: line) }
    }
    private func fileMap(_ directory: URL) throws -> [String: Data] {
        try Dictionary(uniqueKeysWithValues: FileManager.default.contentsOfDirectory(atPath: directory.path).sorted().map {
            ($0, try Data(contentsOf: directory.appendingPathComponent($0)))
        })
    }
    private func hex(_ value: Data) -> String { value.map { String(format: "%02x", $0) }.joined() }

    func testPbkdf2AllWebVectorsAndRedaction() throws {
        let vectors = [
            ("plain ASCII", "60bb1437f1bbbdcf874d04728ee2fa10b5ab7877be9f58885a8515bd390b3e93"),
            ("café 東京", "1199d51929a6a74105bde50c6e0a383c27a4fcd6c7a9744ba1ea049af544e9d0"),
            ("correct 🔐 horse", "5f1581152c91168680cebf32ef36aae725c116e59c9b24a9683fb522d2ac0503")
        ]
        for (phrase, expectedDerivedHex) in vectors {
            let derived = try ConfidentialPbkdf2.derive(passphrase: phrase, salt: Data(repeating: 0x33, count: 16), iterations: 600_000)
            XCTAssertEqual(hex(bytes(derived)), expectedDerivedHex)
            XCTAssertEqual(derived.description, "[redacted]")
            XCTAssertEqual(derived.debugDescription, "[redacted]")
            XCTAssertFalse(String(reflecting: derived).contains(expectedDerivedHex))
        }
    }
    func testPbkdf2Bounds() {
        for iterations in [0, 599_999, 2_000_001, Int.max] {
            failure(.invalidInput) { _ = try ConfidentialPbkdf2.derive(passphrase: "value", salt: Data(repeating: 3, count: 16), iterations: iterations) }
        }
        for count in [0, 15, 65] {
            failure(.invalidInput) { _ = try ConfidentialPbkdf2.derive(passphrase: "value", salt: Data(repeating: 3, count: count), iterations: 600_000) }
        }
        for phrase in ["", String(repeating: "🔐", count: 1025)] {
            failure(.invalidInput) { _ = try ConfidentialPbkdf2.derive(passphrase: phrase, salt: Data(repeating: 3, count: 16), iterations: 600_000) }
        }
        failure(.invalidInput) { _ = try ConfidentialPbkdf2.derive(passphrase: "value", salt: Data(repeating: 3, count: 16), iterations: 600_000, derivedKeyLength: 64) }
    }
    func testNamespaceIsolationAndInvalidIDs() throws {
        XCTAssertNotEqual(ConfidentialVaultNamespace.keychainService, KeychainSessionVault.service)
        XCTAssertNotEqual(ConfidentialVaultNamespace.keychainService, KeychainSessionVault.legacyService)
        for prefix in ["io.kodera.session.", "io.kodera.app.session.", KeychainSessionVault.service, KeychainSessionVault.legacyService] {
            XCTAssertFalse(ConfidentialVaultNamespace.keyAliasPrefix.hasPrefix(prefix))
            XCTAssertFalse(prefix.hasPrefix(ConfidentialVaultNamespace.keyAliasPrefix))
        }
        XCTAssertNotEqual(ConfidentialVaultNamespace.directoryName, "kodera-session-vault")
        for id in ["", ".", "..", "../a", "a/b", "a\\b", "a\u{0}", "a\n", "a b", String(repeating: "x", count: 129), "café", "東京", "Ａ", "🔐"] {
            failure(.invalidInput) { try ConfidentialVaultNamespace.validateID(id) }
        }
        try ConfidentialVaultNamespace.validateID(UUID().uuidString)
    }
    func testSecureEnclaveContractWithRealECIESRoundTrip() throws {
        let backend = VaultKeychainFixture()
        let custody = ConfidentialHostSecretCustody(backend: backend)
        let original = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        XCTAssertEqual(bytes(original).count, 32)
        XCTAssertEqual(bytes(original), try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertEqual(backend.keyCount, 1)
        let aliases = try backend.aliases(prefix: ConfidentialVaultNamespace.keyAliasPrefix)
        XCTAssertTrue(aliases.contains("io.kodera.e2ee.vault.vault.se-wrapped"))
        XCTAssertFalse(aliases.contains("io.kodera.e2ee.vault.vault.kc-secret"))
        XCTAssertFalse(String(reflecting: original).contains(hex(bytes(original))))
        try custody.wipeCustody(vaultId: "vault")
        XCTAssertEqual(backend.keyCount, 0)
        XCTAssertEqual(backend.itemCount, 0)
    }
    func testKeychainFallbackRoundTripAndWipe() throws {
        let backend = VaultKeychainFixture(); backend.setUnavailable(true)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        let original = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        XCTAssertEqual(bytes(original), try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertNotNil(try backend.read("io.kodera.e2ee.vault.vault.kc-secret"))
        XCTAssertEqual(backend.keyCount, 0)
        try custody.wipeCustody(vaultId: "vault")
        XCTAssertEqual(backend.itemCount, 0)
    }
    func testFirstUnlockRefusalNeverCreatesCustody() {
        let backend = VaultKeychainFixture(); backend.refuse(errSecInteractionNotAllowed)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        for persisted in [false, true] {
            failure(.hostCipherUnavailable) { _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: persisted) }
        }
        XCTAssertEqual(backend.itemCount, 0)
    }
    func testPermanentKeyLossPreservesManifestAndRequiresRestore() throws {
        let base = try fixture(), authority = ConfidentialAuthorityToken(), backend = VaultKeychainFixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: authority)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        _ = try store.compareAndSwapDevice(device())
        let before = try fileMap(store.directory)
        backend.loseKeys()
        failure(.restoreRequired) { _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true) }
        XCTAssertEqual(before, try fileMap(store.directory))
        let absent = ConfidentialHostSecretCustody(backend: VaultKeychainFixture())
        failure(.restoreRequired) { _ = try absent.loadOrCreate(vaultId: "vault", persistedBlobsExist: true) }
        XCTAssertEqual(before, try fileMap(store.directory))
    }
    func testCustodyRotationCommitAndRollbackForBothModes() throws {
        for fallback in [false, true] {
            let backend = VaultKeychainFixture(); backend.setUnavailable(fallback)
            let custody = ConfidentialHostSecretCustody(backend: backend)
            let original = try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false))
            XCTAssertNil(try custody.pendingRotationStageID(vaultId: "vault"))
            let discarded = try custody.stageRotatedHostSecret(vaultId: "vault")
            XCTAssertEqual(try custody.pendingRotationStageID(vaultId: "vault"), discarded.id)
            XCTAssertNotEqual(original, bytes(discarded.bytes))
            XCTAssertEqual(original, try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            try custody.rollbackStagedHostSecret(vaultId: "vault", stageID: discarded.id)
            XCTAssertNil(try custody.pendingRotationStageID(vaultId: "vault"))
            let staged = try custody.stageRotatedHostSecret(vaultId: "vault")
            let restarted = ConfidentialHostSecretCustody(backend: backend)
            XCTAssertEqual(try restarted.pendingRotationStageID(vaultId: "vault"), staged.id)
            XCTAssertEqual(bytes(staged.bytes), try bytes(restarted.loadStagedHostSecret(vaultId: "vault", stageID: staged.id)))
            failure(.hostStorageConflict) {
                try custody.commitRotatedHostSecret(vaultId: "vault", stageID: staged.id, verifyDurableReseal: { false })
            }
            XCTAssertEqual(original, try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            try custody.commitRotatedHostSecret(vaultId: "vault", stageID: staged.id, verifyDurableReseal: { true })
            XCTAssertNil(try restarted.pendingRotationStageID(vaultId: "vault"))
            XCTAssertEqual(bytes(staged.bytes), try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            try custody.wipeCustody(vaultId: "vault")
            XCTAssertEqual(backend.keyCount, 0); XCTAssertEqual(backend.itemCount, 0)
        }
    }
    func testInterruptedRotationPromotionReplaysWithoutDeletingTheNewKey() throws {
        let backend = VaultKeychainFixture()
        // Each custody instance shares its injected OS store across a simulated process restart.
        let live = ConfidentialHostSecretCustody(backend: backend)
        _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        let stage = try live.stageRotatedHostSecret(vaultId: "vault")
        backend.failNextDelete(suffix: "retired.se-wrapped")
        failure(.hostCipherUnavailable) {
            try live.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
        }
        let restart = ConfidentialHostSecretCustody(backend: backend)
        XCTAssertEqual(bytes(stage.bytes), try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        try restart.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
        XCTAssertEqual(bytes(stage.bytes), try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertEqual(backend.keyCount, 1)
        try restart.wipeCustody(vaultId: "vault")
        XCTAssertEqual(backend.keyCount, 0)
    }
    func testRotationRetiresOldWrapOnlyAfterDurableKmve1Commit() throws {
        let backend = VaultKeychainFixture(), authority = ConfidentialAuthorityToken()
        let custody = ConfidentialHostSecretCustody(backend: backend)
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: authority)
        let original = try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false))
        _ = try store.compareAndSwapDevice(device())
        let staged = try custody.stageRotatedHostSecret(vaultId: "vault")
        let resealed = data("KMVE1-resealed-version-2")
        let verify = { try store.loadSnapshot().device?.kmve1 == resealed }
        failure(.hostStorageConflict) {
            try custody.commitRotatedHostSecret(vaultId: "vault", stageID: staged.id, verifyDurableReseal: verify)
        }
        XCTAssertEqual(original, try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        _ = try store.compareAndSwapDevice(device(host: 1, kmve1: resealed))
        try custody.commitRotatedHostSecret(vaultId: "vault", stageID: staged.id, verifyDurableReseal: verify)
        XCTAssertEqual(bytes(staged.bytes), try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertEqual(backend.keyCount, 1)
        XCTAssertEqual(try store.loadSnapshot().device?.newNativeGen, 0)
    }
    func testDeviceDualGenerationSpacesAndStaleCAS() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        XCTAssertEqual(try store.compareAndSwapDevice(device()).nativeGen, 0)
        XCTAssertEqual(try store.compareAndSwapDevice(device(host: 1, advance: true)).hostGen, 2)
        let ack = try store.compareAndSwapDevice(device(host: 2, native: 1))
        XCTAssertEqual(ack.hostGen, 3); XCTAssertEqual(ack.nativeGen, 1)
        failure(.hostStorageConflict) { _ = try store.compareAndSwapDevice(device()) }
        let invalid = ConfidentialDeviceCasRequest(expectedHostGen: 3, newHostGen: 4, expectedDeviceNativeGen: 4,
            newNativeGen: 5, kmve1: data("KMVE1"), checkpoint: data("d"), httpRecord: data("h"))
        let before = try fileMap(store.directory)
        failure(.invalidInput) { _ = try store.compareAndSwapDevice(invalid) }
        XCTAssertEqual(before, try fileMap(store.directory))
        XCTAssertEqual(try store.loadSnapshot().device?.newNativeGen, 1)
    }
    func testInitialAndRoomMultiRecordCASWithExactAcknowledgements() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        let first = try initial(store)
        XCTAssertEqual(first.roomGeneration, 1); XCTAssertEqual(first.marksGeneration, 1)
        XCTAssertEqual(first.device?.hostGen, 1)
        let before = try fileMap(store.directory)
        failure(.hostStorageConflict) { _ = try initial(store) }
        XCTAssertEqual(before, try fileMap(store.directory))
        let sends = [ConfidentialPendingSend(id: "outbox", ciphertext: data("sealed-send"))]
        let req = room(generation: 2, sends: sends)
        guard case .committed(let ack) = try store.compareAndSwapRoom(req) else { return XCTFail("CAS did not commit") }
        XCTAssertEqual(ack.checkpointSHA256, AtomicConfidentialVaultStore.digest(req.checkpoint))
        XCTAssertEqual(ack.marksSHA256, AtomicConfidentialVaultStore.digest(req.marks))
        XCTAssertEqual(ack.pendingSends, [.init(id: "outbox", digest: AtomicConfidentialVaultStore.digest(sends[0].ciphertext))])
        failure(.hostStorageConflict) { _ = try store.compareAndSwapRoom(req) }
        let snapshot = try store.loadSnapshot()
        XCTAssertEqual(snapshot.rooms["room"]?.request, req)
        XCTAssertEqual(snapshot.rooms["room"]?.welcome?.envelopeID, "welcome")
    }
    func testStaleMarksScopeAndOutboxFencesPreserveTheCompleteTransaction() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        _ = try initial(store)
        let before = try fileMap(store.directory)
        let expected = room(generation: 2)
        let staleMarks = ConfidentialRoomCasRequest(scope: scope, expectedRoomGen: 1, roomGen: 2,
            expectedMarksGen: 0, marksGen: 1, epoch: 1, cursor: 2, checkpoint: expected.checkpoint,
            marks: expected.marks, pendingSends: [])
        failure(.hostStorageConflict) { _ = try store.compareAndSwapRoom(staleMarks) }
        let foreign = ConfidentialRoomScope(ownerID: "other-owner", orgID: scope.orgID,
            membershipID: scope.membershipID, devicePublicKey: scope.devicePublicKey,
            deviceID: scope.deviceID, roomID: scope.roomID)
        let wrongScope = ConfidentialRoomCasRequest(scope: foreign, expectedRoomGen: 1, roomGen: 2,
            expectedMarksGen: 1, marksGen: 2, epoch: 1, cursor: 2, checkpoint: expected.checkpoint,
            marks: expected.marks, pendingSends: [])
        failure(.hostStorageConflict) { _ = try store.compareAndSwapRoom(wrongScope) }
        let duplicates = [ConfidentialPendingSend(id: "same", ciphertext: data("a")), .init(id: "same", ciphertext: data("b"))]
        failure(.invalidInput) { _ = try store.compareAndSwapRoom(room(generation: 2, sends: duplicates)) }
        XCTAssertEqual(before, try fileMap(store.directory))
    }
    func testPrecommitCancellationRemovesAllNewFilesAndPreservesOldTransaction() throws {
        let base = try fixture(), authority = ConfidentialAuthorityToken()
        let original = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        _ = try original.compareAndSwapDevice(device())
        let before = try fileMap(original.directory)
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: authority,
            hooks: .init(beforeCommit: { authority.cancel() }))
        failure(.cancelled) { _ = try store.compareAndSwapDevice(device(host: 1, advance: true)) }
        XCTAssertEqual(before, try fileMap(original.directory))
        XCTAssertEqual(try original.loadSnapshot().device?.newHostGen, 1)
    }
    func testCancellationAtEntryDoesNotTouchDisk() throws {
        let authority = ConfidentialAuthorityToken()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: authority)
        let before = try fileMap(store.directory)
        authority.cancel()
        failure(.cancelled) { _ = try store.compareAndSwapDevice(device()) }
        XCTAssertEqual(before, try fileMap(store.directory))
    }
    func testPostCommitCancellationQuarantinesWithoutReleasingAck() throws {
        let base = try fixture(), authority = ConfidentialAuthorityToken()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: authority,
            hooks: .init(afterCommit: { authority.invalidate(.revocation) }))
        failure(.committedDuringAbort) { _ = try store.compareAndSwapDevice(device()) }
        failure(.quarantined) { _ = try store.loadSnapshot() }
        let restarted = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        XCTAssertEqual(try restarted.loadSnapshot().device?.newHostGen, 1)
    }
    func testStartupRecoveryCollectsOnlyOrphansAndRejectsDamagedLiveBlob() throws {
        let base = try fixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        _ = try initial(store)
        let before = try fileMap(store.directory)
        try data("partial").write(to: store.directory.appendingPathComponent("manifest.json.tmp.crash"))
        try data("orphan").write(to: store.directory.appendingPathComponent(String(repeating: "a", count: 64) + ".blob"))
        let restart = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        XCTAssertEqual(try restart.loadSnapshot().rooms["room"]?.request.roomGen, 1)
        XCTAssertEqual(before, try fileMap(store.directory))
        let name = hex(AtomicConfidentialVaultStore.digest(room().checkpoint)) + ".blob"
        try Data(repeating: 0, count: room().checkpoint.count).write(to: store.directory.appendingPathComponent(name))
        failure(.hostStorageUnavailable) { _ = try restart.loadSnapshot() }
    }
    func testTwoPhaseHistoryPinReplaysAcrossRestartAndVerifiesExactCAS() throws {
        let base = try fixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        _ = try initial(store)
        let pin = ConfidentialHistoryPin(scope: scope, expectedGeneration: 1, generation: 2,
            checkpointSHA256: AtomicConfidentialVaultStore.digest(room(generation: 2).checkpoint), cursor: 2,
            receipts: [.init(sequence: 2, receiptID: "receipt", digest: Data(repeating: 4, count: 32))],
            sealedHistory: data("KRY1") + Data(repeating: 1, count: 40))
        try store.pinHistory(pin)
        let restart = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        XCTAssertEqual(try restart.pendingHistoryPins(), [pin])
        _ = try restart.loadSnapshot() // Startup GC must retain pinned records.
        guard case .committed(let ack) = try restart.compareAndSwapRoom(room(generation: 2, pin: pin)) else { return XCTFail("CAS did not commit") }
        XCTAssertTrue(try restart.verifyHistoryPin(pin, ack: ack))
        for (generation, digest) in [(UInt64(3), ack.checkpointSHA256), (UInt64(2), Data(repeating: 0, count: 32))] {
            let wrong = ConfidentialCasAck(roomGeneration: generation, marksGeneration: 2,
                checkpointSHA256: digest, marksSHA256: ack.marksSHA256, pendingSends: [], device: nil)
            XCTAssertFalse(try restart.verifyHistoryPin(pin, ack: wrong))
        }
        failure(.hostStorageConflict) { try restart.retireHistoryPin(pin, ack: ack, visiblePageDurable: false) }
        try restart.retireHistoryPin(pin, ack: ack, visiblePageDurable: true)
        XCTAssertEqual(try restart.pendingHistoryPins(), [])
    }
    func testSameGenerationHistoryDeliveryPinAndStoppedCheckpoint() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        let ack = try initial(store)
        let pin = ConfidentialHistoryPin(scope: scope, expectedGeneration: 1, generation: 1,
            checkpointSHA256: ack.checkpointSHA256, cursor: 1, receipts: [],
            sealedHistory: data("KRY1") + Data(repeating: 2, count: 32))
        try store.pinHistory(pin)
        XCTAssertTrue(try store.verifyHistoryPin(pin, ack: ack))
        let stopped = room(generation: 2, checkpoint: Data([75, 82, 83, 49, 1]))
        guard case .committed = try store.compareAndSwapRoom(stopped) else { return XCTFail("CAS did not commit") }
        XCTAssertEqual(try store.loadSnapshot().rooms["room"]?.request.checkpoint, stopped.checkpoint)
        XCTAssertEqual(try store.pendingHistoryPins(), [pin])
        XCTAssertTrue(try store.verifyHistoryPin(pin, ack: ack))
        try store.retireHistoryPin(pin, ack: ack, visiblePageDurable: true)
        XCTAssertTrue(try store.pendingHistoryPins().isEmpty)
    }
    func testPreparseStorageCapsLeaveDiskUntouched() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        _ = try initial(store)
        let before = try fileMap(store.directory)
        failure(.capacity) {
            _ = try store.compareAndSwapDevice(device(host: 1, kmve1: Data(repeating: 0, count: ConfidentialVaultBounds.maxKmve1Bytes + 1)))
        }
        failure(.capacity) {
            _ = try store.compareAndSwapRoom(room(generation: 2, checkpoint: Data(repeating: 0, count: ConfidentialVaultBounds.maxKdr1Bytes + 1)))
        }
        for count in [4, 6] {
            failure(.capacity) {
                _ = try store.compareAndSwapRoom(room(generation: 2,
                    checkpoint: data("KRS1") + Data(repeating: 0, count: count - 4)))
            }
        }
        let sends = (0...256).map { ConfidentialPendingSend(id: "send-\($0)", ciphertext: Data()) }
        failure(.capacity) { _ = try store.compareAndSwapRoom(room(generation: 2, sends: sends)) }
        let item = ConfidentialPendingSend(id: "large", ciphertext: Data(repeating: 0, count: 262_145))
        failure(.capacity) { _ = try store.compareAndSwapRoom(room(generation: 2, sends: [item])) }
        let aggregate = (0..<17).map { ConfidentialPendingSend(id: "send-\($0)", ciphertext: Data(repeating: 0, count: 262_144)) }
        failure(.capacity) { _ = try store.compareAndSwapRoom(room(generation: 2, sends: aggregate)) }
        XCTAssertEqual(before, try fileMap(store.directory))
    }
    func testRemainingRecordCapsAndSessionMagicFailBeforeMutation() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        let before = try fileMap(store.directory)
        for (checkpoint, http) in [
            (Data(repeating: 0, count: ConfidentialVaultBounds.maxDeviceCheckpointBytes + 1), data("http")),
            (data("device"), Data(repeating: 0, count: ConfidentialVaultBounds.maxDeviceHttpRecordBytes + 1))
        ] {
            let request = ConfidentialDeviceCasRequest(expectedHostGen: 0, newHostGen: 1,
                expectedDeviceNativeGen: 0, newNativeGen: 0, kmve1: data("KMVE1"), checkpoint: checkpoint, httpRecord: http)
            failure(.capacity) { _ = try store.compareAndSwapDevice(request) }
        }
        failure(.invalidInput) { _ = try store.compareAndSwapDevice(device(kmve1: data("KDV1-session"))) }
        let tooLargeAnchor = room(checkpoint: data("KRI1") + Data(repeating: 0, count: ConfidentialVaultBounds.maxKri1Bytes - 3))
        failure(.capacity) {
            _ = try store.compareAndSwapInitialRoom(.init(scope: scope, device: device(), room: tooLargeAnchor))
        }
        let oversizedMarks = ConfidentialRoomCasRequest(scope: scope, expectedRoomGen: 0, roomGen: 1,
            expectedMarksGen: 0, marksGen: 1, epoch: 1, cursor: 1, checkpoint: room().checkpoint,
            marks: Data(repeating: 0, count: ConfidentialVaultBounds.maxRoomMarksBytes + 1), pendingSends: [])
        failure(.capacity) {
            _ = try store.compareAndSwapInitialRoom(.init(scope: scope, device: device(), room: oversizedMarks))
        }
        let history = ConfidentialHistoryPin(scope: scope, expectedGeneration: 1, generation: 2,
            checkpointSHA256: Data(repeating: 0, count: 32), cursor: 2, receipts: [],
            sealedHistory: Data(repeating: 0, count: ConfidentialVaultBounds.maxSealedHistoryBytes + 1))
        failure(.capacity) { try store.pinHistory(history) }
        XCTAssertEqual(before, try fileMap(store.directory))
    }
    func testBackupExclusionAndPermissions() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        _ = try initial(store)
        let files = try FileManager.default.contentsOfDirectory(at: store.directory, includingPropertiesForKeys: [.isExcludedFromBackupKey])
        for url in files + [store.directory, store.directory.deletingLastPathComponent()] {
            let excluded = try url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup
            #if os(macOS)
            // Some macOS volumes report false through NSURL even when Time Machine reports
            // [Excluded]. Verify the actual OS exclusion attribute rather than skipping coverage.
            if excluded != true {
                let attribute = "com.apple.metadata:com_apple_backup_excludeItem"
                let size = getxattr(url.path, attribute, nil, 0, 0, XATTR_NOFOLLOW)
                XCTAssertGreaterThan(size, 0)
                var value = Data(count: max(0, size))
                let count = value.withUnsafeMutableBytes { getxattr(url.path, attribute, $0.baseAddress, $0.count, 0, XATTR_NOFOLLOW) }
                XCTAssertEqual(count, size)
                XCTAssertEqual(try PropertyListSerialization.propertyList(from: value, format: nil) as? String, "com.apple.backupd")
            } else { XCTAssertEqual(excluded, true) }
            #else
            XCTAssertEqual(excluded, true)
            #endif
            let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
            let mode = (attributes[.posixPermissions] as? NSNumber)?.intValue
            XCTAssertEqual(mode, url.hasDirectoryPath ? 0o700 : 0o600)
        }
    }
    func testTeardownVerifiesAllFilesAndOSKeysRemoved() throws {
        let authority = ConfidentialAuthorityToken(), backend = VaultKeychainFixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: authority)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        _ = try initial(store)
        try store.teardownAndWipe(authority: authority, custody: custody)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: store.directory.path), [])
        XCTAssertEqual(backend.keyCount, 0); XCTAssertEqual(backend.itemCount, 0)
        failure(.cancelled) { _ = try store.loadSnapshot() }
    }
    func testFailedTeardownBlocksReopenAcrossRestart() throws {
        let base = try fixture(), authority = ConfidentialAuthorityToken(), backend = VaultKeychainFixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: authority)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        _ = try initial(store)
        backend.failDeletion()
        failure(.teardownIncomplete) { try store.teardownAndWipe(authority: authority, custody: custody) }
        failure(.teardownIncomplete) {
            _ = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        }
        XCTAssertGreaterThan(backend.itemCount, 0)
    }
    func testExecutorRunsPhysicallyOffMainThreadAndLifecycleFenceIsIndependent() throws {
        let executor = ConfidentialVaultExecutor()
        let authority = ConfidentialAuthorityToken()
        try executor.execute {
            XCTAssertFalse(Thread.isMainThread)
            authority.invalidate(.accountSwitch)
            self.failure(.cancelled) { try authority.checkCurrent() }
        }
        for reason in [ConfidentialAuthorityToken.Invalidation.signOut, .organisationSwitch, .revocation, .teardown] {
            let fence = ConfidentialAuthorityToken(); fence.invalidate(reason)
            failure(.cancelled) { try fence.checkCurrent() }
        }
    }
    func testExecutorReleasesBorrowedWorkBeforeReturning() throws {
        let executor = ConfidentialVaultExecutor()
        for value in 0..<1000 {
            XCTAssertEqual(try executor.execute { value }, value)
        }
    }
    func testConcurrentStoreInstancesHaveOneCASWinner() throws {
        let base = try fixture()
        let a = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        let b = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        let request = device()
        final class Results: @unchecked Sendable {
            let lock = NSLock(); var wins = 0; var conflicts = 0; var unexpected = 0
        }
        let results = Results()
        DispatchQueue.concurrentPerform(iterations: 2) { index in
            do {
                _ = try (index == 0 ? a : b).compareAndSwapDevice(request)
                results.lock.withLock { results.wins += 1 }
            } catch ConfidentialVaultError.hostStorageConflict { results.lock.withLock { results.conflicts += 1 } }
            catch { results.lock.withLock { results.unexpected += 1 } }
        }
        XCTAssertEqual(results.wins, 1); XCTAssertEqual(results.conflicts, 1); XCTAssertEqual(results.unexpected, 0)
    }

    func testSecretStorageIsOpaqueAndReleasedIncludingFailedInitialization() throws {
        let secret = try ConfidentialSecretBytes(Data(repeating: 0xa5, count: 32))
        XCTAssertEqual(Mirror(reflecting: secret).children.count, 0)
        var reflected = ""
        dump(secret, to: &reflected)
        XCTAssertFalse(reflected.contains("storage"))
        // Inspect only after zeroization and before deallocation; never access freed memory.
        for _ in 0..<1000 {
            weak var released: ConfidentialSecretBytes.Storage?
            do {
                let storage = ConfidentialSecretBytes.Storage(beforeDeallocate: { raw in
                    XCTAssertEqual(raw.count, 32)
                    XCTAssertTrue(raw.allSatisfy { $0 == 0 })
                })
                storage.buffer.initializeMemory(as: UInt8.self, repeating: 0xa5)
                released = storage
                XCTAssertNotNil(released)
            }
            XCTAssertNil(released)
        }
        failure(.invalidInput) {
            _ = try ConfidentialSecretBytes(initializing: { _ in throw ConfidentialVaultError.invalidInput })
        }
    }

    func testRotationReservationHasOneConcurrentWinner() throws {
        let backend = VaultKeychainFixture()
        let shared = ConfidentialHostSecretCustody(backend: backend)
        _ = try shared.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        final class Results: @unchecked Sendable {
            let lock = NSLock()
            var stages: [String] = []
            var conflicts = 0
            var unexpected = 0
        }
        let result = Results()
        let other = ConfidentialHostSecretCustody(backend: backend)
        DispatchQueue.concurrentPerform(iterations: 2) { index in
            do {
                let stage = try (index == 0 ? shared : other).stageRotatedHostSecret(vaultId: "vault")
                result.lock.withLock { result.stages.append(stage.id) }
            } catch ConfidentialVaultError.hostStorageConflict { result.lock.withLock { result.conflicts += 1 } }
            catch { result.lock.withLock { result.unexpected += 1 } }
        }
        XCTAssertEqual(result.stages.count, 1)
        XCTAssertEqual(result.conflicts, 1)
        XCTAssertEqual(result.unexpected, 0)
        failure(.hostStorageConflict) { _ = try shared.stageRotatedHostSecret(vaultId: "vault") }
        if let id = result.stages.first { try shared.rollbackStagedHostSecret(vaultId: "vault", stageID: id) }
        XCTAssertEqual(backend.keyCount, 1)
    }

    func testFailedRotationStageWritesCleanUpAndAllowRetry() throws {
        for (suffix, matchingWrite) in [("se-wrapped", 1), ("rotation-state", 2)] {
            let backend = VaultKeychainFixture()
            let custody = ConfidentialHostSecretCustody(backend: backend)
            let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
            let original = try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false))
            backend.failWrite(suffix: suffix, matchingWrite: matchingWrite)
            failure(.hostCipherUnavailable) { _ = try custody.stageRotatedHostSecret(vaultId: "vault") }
            XCTAssertNil(try backend.read(p + "rotation-state"))
            XCTAssertEqual(try backend.aliases(prefix: p + "staged."), [])
            XCTAssertEqual(try backend.keyAliases(prefix: p + "staged."), [])
            XCTAssertEqual(backend.keyCount, 1)
            XCTAssertEqual(original, try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            let restart = ConfidentialHostSecretCustody(backend: backend)
            let stage = try restart.stageRotatedHostSecret(vaultId: "vault")
            try restart.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
            XCTAssertEqual(bytes(stage.bytes), try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            XCTAssertEqual(backend.keyCount, 1)
            try restart.wipeCustody(vaultId: "vault")
            XCTAssertEqual(backend.keyCount, 0)
            XCTAssertEqual(backend.itemCount, 0)
        }
    }

    func testPreStagedCrashReservationReclaimsOrphanKeyAndCompletesRotation() throws {
        let backend = VaultKeychainFixture()
        let custody = ConfidentialHostSecretCustody(backend: backend)
        let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
        let original = try bytes(custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false))
        let abandoned = try custody.stageRotatedHostSecret(vaultId: "vault")
        // Simulate a crash after key creation but before the wrap and completed journal write.
        let journal = try XCTUnwrap(backend.read(p + "rotation-state"))
        var reservation = try XCTUnwrap(JSONSerialization.jsonObject(with: journal) as? [String: Any])
        reservation.removeValue(forKey: "staged")
        try backend.write(JSONSerialization.data(withJSONObject: reservation), alias: p + "rotation-state")
        let abandonedPrefix = p + "staged." + abandoned.id + "."
        try backend.delete(abandonedPrefix + "se-wrapped")
        XCTAssertEqual(backend.keyCount, 2)
        let restart = ConfidentialHostSecretCustody(backend: backend)
        XCTAssertNil(try restart.pendingRotationStageID(vaultId: "vault"))
        let stage = try restart.stageRotatedHostSecret(vaultId: "vault")
        XCTAssertNotEqual(stage.id, abandoned.id)
        XCTAssertEqual(try backend.aliases(prefix: abandonedPrefix), [])
        XCTAssertEqual(try backend.keyAliases(prefix: abandonedPrefix), [])
        XCTAssertEqual(backend.keyCount, 2)
        XCTAssertEqual(original, try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertEqual(try restart.pendingRotationStageID(vaultId: "vault"), stage.id)
        try restart.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
        XCTAssertEqual(bytes(stage.bytes), try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
        XCTAssertNil(try restart.pendingRotationStageID(vaultId: "vault"))
        XCTAssertEqual(backend.keyCount, 1)
        try restart.wipeCustody(vaultId: "vault")
        XCTAssertEqual(backend.keyCount, 0)
        XCTAssertEqual(backend.itemCount, 0)
    }

    func testInterruptedPromotionLoadsPromotedSecretAndReplaysAcrossBothModes() throws {
        for fallback in [false, true] {
            let backend = VaultKeychainFixture(); backend.setUnavailable(fallback)
            let custody = ConfidentialHostSecretCustody(backend: backend)
            _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
            backend.setUnavailable(!fallback)
            let stage = try custody.stageRotatedHostSecret(vaultId: "vault")
            let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
            let opposite = fallback ? "kc-secret" : "se-wrapped"
            backend.failNextDelete(suffix: p + opposite)
            failure(.hostCipherUnavailable) {
                try custody.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
            }
            XCTAssertNotNil(try backend.read(p + "kc-secret"))
            XCTAssertNotNil(try backend.read(p + "se-wrapped"))
            failure(.hostStorageConflict) { try custody.rollbackStagedHostSecret(vaultId: "vault", stageID: stage.id) }
            let restart = ConfidentialHostSecretCustody(backend: backend)
            XCTAssertEqual(bytes(stage.bytes), try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)))
            try restart.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
            XCTAssertNil(try backend.read(p + opposite))
            XCTAssertEqual(try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)), bytes(stage.bytes))
            XCTAssertEqual(backend.keyCount, fallback ? 1 : 0)
            XCTAssertEqual(try backend.aliases(prefix: p).filter { $0.contains(".key-ref.") }.count, fallback ? 1 : 0)
            XCTAssertEqual(try backend.aliases(prefix: p + "staged."), [])
        }
    }

    func testRotationReplayAfterStagedDeletionAndReferenceSweepAcrossModes() throws {
        let backend = VaultKeychainFixture()
        let live = ConfidentialHostSecretCustody(backend: backend)
        let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
        _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        for fallback in [false, true, false, false] {
            backend.setUnavailable(fallback)
            let stage = try live.stageRotatedHostSecret(vaultId: "vault")
            backend.failNextDelete(suffix: "rotation-state")
            failure(.hostCipherUnavailable) {
                try live.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
            }
            XCTAssertEqual(try backend.aliases(prefix: p + "staged."), [])
            XCTAssertNotNil(try backend.read(p + "rotation-state"))
            let restart = ConfidentialHostSecretCustody(backend: backend)
            try restart.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
            XCTAssertEqual(try bytes(restart.loadOrCreate(vaultId: "vault", persistedBlobsExist: true)), bytes(stage.bytes))
            XCTAssertNil(try backend.read(p + "rotation-state"))
            XCTAssertEqual(backend.keyCount, fallback ? 0 : 1)
            XCTAssertEqual(try backend.aliases(prefix: p).filter { $0.contains(".key-ref.") }.count, fallback ? 0 : 1)
        }
    }

    func testRollbackRefusesPromotedFallbackAndCommitRefusesUnrelatedActiveSecret() throws {
        let backend = VaultKeychainFixture(); backend.setUnavailable(true)
        let custody = ConfidentialHostSecretCustody(backend: backend)
        let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
        _ = try custody.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        let stage = try custody.stageRotatedHostSecret(vaultId: "vault")
        backend.failNextDelete(suffix: "retired.kc-secret")
        failure(.hostCipherUnavailable) {
            try custody.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
        }
        failure(.hostStorageConflict) { try custody.rollbackStagedHostSecret(vaultId: "vault", stageID: stage.id) }
        XCTAssertEqual(try backend.read(p + "kc-secret"), bytes(stage.bytes))
        let unrelated = Data(repeating: 0x7f, count: 32)
        try backend.write(unrelated, alias: p + "kc-secret")
        failure(.hostStorageConflict) {
            try custody.commitRotatedHostSecret(vaultId: "vault", stageID: stage.id, verifyDurableReseal: { true })
        }
        XCTAssertEqual(try backend.read(p + "kc-secret"), unrelated)
        XCTAssertNotNil(try backend.read(p + "rotation-state"))
    }

    func testWipeAttemptsEveryItemDespiteMalformedRegistryAndDeletionFailure() throws {
        let backend = VaultKeychainFixture()
        let live = ConfidentialHostSecretCustody(backend: backend)
        let p = ConfidentialVaultNamespace.keyAliasPrefix + "vault."
        _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        _ = try live.stageRotatedHostSecret(vaultId: "vault")
        try backend.write(Data([0xff]), alias: p + "key-ref.broken")
        failure(.teardownIncomplete) { try live.wipeCustody(vaultId: "vault") }
        XCTAssertEqual(backend.keyCount, 0)
        XCTAssertEqual(backend.itemCount, 0)
        _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        backend.failNextDelete(suffix: "se-wrapped")
        failure(.teardownIncomplete) { try live.wipeCustody(vaultId: "vault") }
        XCTAssertEqual(backend.keyCount, 0)
        XCTAssertEqual(backend.itemCount, 1)
        try live.wipeCustody(vaultId: "vault")
        XCTAssertEqual(backend.itemCount, 0)
    }

    func testUnavailableCustodyRequiresRestoreAndOrphanWrapCanBeRecreatedWithoutBlobs() throws {
        let backend = VaultKeychainFixture()
        let live = ConfidentialHostSecretCustody(backend: backend)
        let original = try bytes(live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false))
        backend.refuse(errSecNotAvailable)
        failure(.restoreRequired) { _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: true) }
        failure(.hostCipherUnavailable) { _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false) }
        backend.refuse(nil)
        backend.loseKeys()
        failure(.restoreRequired) { _ = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: true) }
        let fresh = try live.loadOrCreate(vaultId: "vault", persistedBlobsExist: false)
        XCTAssertNotEqual(bytes(fresh), original)
        XCTAssertEqual(backend.keyCount, 1)
    }

    func testSlicedCheckpointsPreserveNonzeroIndices() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        for generation: UInt64 in [1, 2] {
            for wrapped in [true, false] {
                let record = room(generation: generation).checkpoint
                let payload = wrapped ? record : record.dropFirst(12)
                let prefixed = Data(repeating: 9, count: 20) + payload
                let slice = prefixed.dropFirst(20)
                XCTAssertGreaterThan(slice.startIndex, 0)
                if generation == 1 {
                    // Validate both forms via distinct rooms/stores so each remains an initial CAS.
                    let target = try AtomicConfidentialVaultStore(vaultId: UUID().uuidString, baseDirectory: fixture(), authority: .init())
                    _ = try target.compareAndSwapInitialRoom(.init(scope: scope, device: device(), room: room(checkpoint: slice)))
                } else {
                    let target = wrapped ? store : try AtomicConfidentialVaultStore(vaultId: "other", baseDirectory: fixture(), authority: .init())
                    _ = try initial(target)
                    _ = try target.compareAndSwapRoom(room(generation: 2, checkpoint: slice))
                }
            }
        }
    }

    func testFirstTransactionCrashKeepsEmptyManifestAndCollectsUncommittedBlob() throws {
        let base = try fixture()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        let empty = try fileMap(store.directory)
        XCTAssertEqual(Set(empty.keys), ["manifest.json"])
        let orphan = store.directory.appendingPathComponent(String(repeating: "a", count: 64) + ".blob")
        try data("uncommitted-first-transaction").write(to: orphan)
        let restart = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        XCTAssertEqual(try restart.loadSnapshot(), .init(rooms: [:]))
        XCTAssertEqual(try fileMap(restart.directory), empty)
        for corrupt in [false, true] {
            try data("uncommitted").write(to: orphan)
            let manifest = store.directory.appendingPathComponent("manifest.json")
            if corrupt { try data("{broken-json").write(to: manifest) }
            else { try FileManager.default.removeItem(at: manifest) }
            failure(.restoreRequired) { _ = try store.loadSnapshot() }
            if corrupt {
                let reopened = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
                failure(.restoreRequired) { _ = try reopened.loadSnapshot() }
            } else {
                failure(.restoreRequired) {
                    _ = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
                }
            }
            if let bytes = empty["manifest.json"] { try bytes.write(to: manifest) }
        }
    }

    func testUncommittedHistoryPinsArePrunedOrDiscardedWithoutTouchingCommittedPins() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        let ack = try initial(store)
        let committed = ConfidentialHistoryPin(scope: scope, expectedGeneration: 1, generation: 1,
            checkpointSHA256: ack.checkpointSHA256, cursor: 1, receipts: [],
            sealedHistory: data("KRY1") + Data(repeating: 2, count: 32))
        func proposed(_ byte: UInt8) -> ConfidentialHistoryPin {
            .init(scope: scope, expectedGeneration: 1, generation: 2,
                checkpointSHA256: AtomicConfidentialVaultStore.digest(room(generation: 2).checkpoint), cursor: 2,
                receipts: [], sealedHistory: data("KRY1") + Data(repeating: byte, count: 32))
        }
        try store.pinHistory(committed)
        let discard = proposed(3), superseded = proposed(4), committing = proposed(5)
        for pin in [discard, superseded, committing] { try store.pinHistory(pin) }
        try store.discardUncommittedHistoryPin(discard)
        XCTAssertFalse(try store.pendingHistoryPins().contains(discard))
        failure(.hostStorageConflict) { try store.discardUncommittedHistoryPin(committed) }
        _ = try store.compareAndSwapRoom(room(generation: 2, pin: committing))
        XCTAssertEqual(Set(try store.pendingHistoryPins().map(\.sealedHistory)), [committed.sealedHistory, committing.sealedHistory])
        failure(.hostStorageConflict) { try store.discardUncommittedHistoryPin(committing) }
        XCTAssertTrue(try store.verifyHistoryPin(committed, ack: ack))
    }

    func testMaximumLengthVaultIDCanBeTornDownAndTombstoneSymlinksBlockReopen() throws {
        let base = try fixture(), id = String(repeating: "x", count: 128), authority = ConfidentialAuthorityToken()
        let store = try AtomicConfidentialVaultStore(vaultId: id, baseDirectory: base, authority: authority)
        let custody = ConfidentialHostSecretCustody(backend: VaultKeychainFixture())
        _ = try custody.loadOrCreate(vaultId: id, persistedBlobsExist: false)
        _ = try initial(store)
        try store.teardownAndWipe(authority: authority, custody: custody)
        let marker = store.directory.deletingLastPathComponent().appendingPathComponent("." + id + ".teardown")
        XCTAssertEqual(symlink("missing", marker.path), 0)
        failure(.teardownIncomplete) {
            _ = try AtomicConfidentialVaultStore(vaultId: id, baseDirectory: base, authority: .init())
        }
    }

    func testTransactionalManifestValidationDoesNotReadUnrelatedPayloadsButRecoveryDoes() throws {
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        _ = try initial(store)
        let roomBlob = store.directory.appendingPathComponent(hex(AtomicConfidentialVaultStore.digest(room().checkpoint)) + ".blob")
        try data("damaged").write(to: roomBlob)
        // Device-only CAS validates bounded metadata without materialising unrelated room blobs.
        XCTAssertEqual(try store.compareAndSwapDevice(device(host: 1)).hostGen, 2)
        failure(.hostStorageUnavailable) { _ = try store.loadSnapshot() }
        let manifest = store.directory.appendingPathComponent("manifest.json")
        var json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: manifest)) as? [String: Any])
        var device = try XCTUnwrap(json["device"] as? [String: Any])
        var checkpoint = try XCTUnwrap(device["checkpoint"] as? [String: Any])
        checkpoint["digest"] = String(repeating: "z", count: 64)
        device["checkpoint"] = checkpoint; json["device"] = device
        try JSONSerialization.data(withJSONObject: json).write(to: manifest)
        failure(.invalidInput) { _ = try store.compareAndSwapDevice(self.device(host: 2)) }
    }

    func testAsyncStoreAndCustodyEntryPoints() async throws {
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault", baseDirectory: fixture(), authority: .init())
        let custody = ConfidentialHostSecretCustody(backend: VaultKeychainFixture())
        _ = try await custody.loadOrCreateAsync(vaultId: "vault", persistedBlobsExist: false)
        let ack = try await store.compareAndSwapDeviceAsync(device())
        XCTAssertEqual(ack.hostGen, 1)
        let snapshot = try await store.loadSnapshotAsync()
        XCTAssertEqual(snapshot.device?.newHostGen, 1)
        let stage = try await custody.stageRotatedHostSecretAsync(vaultId: "vault")
        try await custody.rollbackStagedHostSecretAsync(vaultId: "vault", stageID: stage.id)
    }

    func testPostRenameDirectorySyncFailureRetainsCommittedBlobsAndWithholdsAcknowledgement() throws {
        let base = try fixture()
        let original = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        final class Syncs: @unchecked Sendable {
            let lock = NSLock(); var directories = 0
        }
        let syncs = Syncs()
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init(),
            hooks: .init(beforeSync: { fd in
                var info = stat()
                guard fstat(fd, &info) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                if (info.st_mode & S_IFMT) == S_IFDIR {
                    try syncs.lock.withLock {
                        syncs.directories += 1
                        if syncs.directories == 2 { throw ConfidentialVaultError.hostStorageUnavailable }
                    }
                }
            }))
        failure(.hostStorageUnavailable) { _ = try store.compareAndSwapDevice(device()) }
        XCTAssertEqual(syncs.directories, 2)
        // Rename has committed the manifest. The failure path must retain its live blobs.
        XCTAssertEqual(try original.loadSnapshot().device?.newHostGen, 1)
    }

    func testBothTombstoneDirectoryBarriersAreRequired() throws {
        for failingBarrier in [1, 2] {
            let base = try fixture(), authority = ConfidentialAuthorityToken()
            let original = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
            let root = original.directory.deletingLastPathComponent()
            var info = stat()
            XCTAssertEqual(lstat(root.path, &info), 0)
            let rootInode = info.st_ino, rootDevice = info.st_dev
            final class Syncs: @unchecked Sendable {
                let lock = NSLock(); var rootBarriers = 0
            }
            let syncs = Syncs()
            let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: authority,
                hooks: .init(beforeSync: { fd in
                    var info = stat()
                    guard fstat(fd, &info) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                    if info.st_ino == rootInode && info.st_dev == rootDevice {
                        try syncs.lock.withLock {
                            syncs.rootBarriers += 1
                            if syncs.rootBarriers == failingBarrier { throw ConfidentialVaultError.hostStorageUnavailable }
                        }
                    }
                }))
            let custody = ConfidentialHostSecretCustody(backend: VaultKeychainFixture())
            failure(.teardownIncomplete) { try store.teardownAndWipe(authority: authority, custody: custody) }
            XCTAssertEqual(syncs.rootBarriers, failingBarrier)
            if failingBarrier == 1 {
                failure(.teardownIncomplete) {
                    _ = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
                }
            }
        }
    }

    func testStorageErrorsDistinguishMalformedNonregularAndOversizedManifest() throws {
        let base = try fixture()
        let blocker = base.appendingPathComponent("file")
        try data("file").write(to: blocker)
        failure(.hostStorageUnavailable) {
            _ = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: blocker.appendingPathComponent("child"), authority: .init())
        }
        for id in [String(repeating: "x", count: 129), "café", "東京"] {
            failure(.invalidInput) {
                _ = try AtomicConfidentialVaultStore(vaultId: id, baseDirectory: base, authority: .init())
            }
        }
        let store = try AtomicConfidentialVaultStore(vaultId: "vault", baseDirectory: base, authority: .init())
        let manifest = store.directory.appendingPathComponent("manifest.json")
        try data("{broken").write(to: manifest)
        failure(.hostStorageUnavailable) { _ = try store.loadSnapshot() }
        try Data(repeating: 32, count: 4 * 1024 * 1024 + 1).write(to: manifest)
        failure(.capacity) { _ = try store.loadSnapshot() }
        try FileManager.default.removeItem(at: manifest)
        try FileManager.default.createDirectory(at: manifest, withIntermediateDirectories: false)
        failure(.hostStorageUnavailable) { _ = try store.loadSnapshot() }
        try FileManager.default.removeItem(at: manifest)
        XCTAssertEqual(mkfifo(manifest.path, 0o600), 0)
        failure(.hostStorageUnavailable) { _ = try store.loadSnapshot() }
    }
}
