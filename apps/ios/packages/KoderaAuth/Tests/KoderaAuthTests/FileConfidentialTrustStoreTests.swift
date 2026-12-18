import Darwin
import Foundation
import KoderaClient
import XCTest
@testable import KoderaAuth

final class FileConfidentialTrustStoreTests: XCTestCase {
    private let orgA = "01950000-0000-7000-8000-000000000001"
    private let orgB = "01950000-0000-7000-8000-000000000002"
    private let memberA = "01950000-0000-7000-8000-000000000010"
    private let memberB = "01950000-0000-7000-8000-000000000011"
    private let ownDeviceA = "01950000-0000-7000-8000-000000000020"
    private let ownDeviceB = "01950000-0000-7000-8000-000000000021"
    private let peerDevice1 = "01950000-0000-7000-8000-000000000031"
    private let peerDevice2 = "01950000-0000-7000-8000-000000000032"

    private let masterKey1 = Data(repeating: 0x11, count: 32).base64EncodedString()
    private let masterKey2 = Data(repeating: 0x22, count: 32).base64EncodedString()

    private func makeTempDir() throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-trust-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        addTeardownBlock {
            try? FileManager.default.removeItem(at: dir)
        }
        return dir
    }

    func testScopedPinUnpinPersistsAcrossReopenWithStrictPermissions() async throws {
        let base = try makeTempDir()
        let trustDir = base.appendingPathComponent("trust", isDirectory: true)
        let scopeA = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceA)
        let scopeOtherOrg = try ConfidentialTrustScope(organisationId: orgB, membershipId: memberA, ownDeviceId: ownDeviceA)
        let scopeOtherMember = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberB, ownDeviceId: ownDeviceA)
        let scopeOtherDevice = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceB)

        let store = try FileConfidentialTrustStore(directory: trustDir)
        try await store.pin(deviceId: peerDevice1, masterKeyBase64: masterKey1, scope: scopeA)
        try await store.pin(deviceId: peerDevice2, masterKeyBase64: masterKey2, scope: scopeOtherOrg)

        // Verify 0700 directory and 0600 file POSIX permissions.
        var dirStat = stat()
        XCTAssertEqual(lstat(trustDir.path, &dirStat), 0)
        XCTAssertEqual(dirStat.st_mode & 0o777, 0o700)

        let pinsFile = trustDir.appendingPathComponent("pins.json")
        var fileStat = stat()
        XCTAssertEqual(lstat(pinsFile.path, &fileStat), 0)
        XCTAssertEqual(fileStat.st_mode & 0o777, 0o600)

        let values = try pinsFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(values.isExcludedFromBackup, true)

        // Reopen fresh instance and verify strict scope isolation.
        let reopened = try FileConfidentialTrustStore(directory: trustDir)
        let pinsA = try await reopened.pinnedMasterKeys(for: scopeA)
        let pinsOrgB = try await reopened.pinnedMasterKeys(for: scopeOtherOrg)
        let pinsMemberB = try await reopened.pinnedMasterKeys(for: scopeOtherMember)
        let pinsDeviceB = try await reopened.pinnedMasterKeys(for: scopeOtherDevice)

        XCTAssertEqual(pinsA, [peerDevice1: masterKey1])
        XCTAssertEqual(pinsOrgB, [peerDevice2: masterKey2])
        XCTAssertTrue(pinsMemberB.isEmpty)
        XCTAssertTrue(pinsDeviceB.isEmpty)

        // Unpin removes only the targeted device.
        try await reopened.unpin(deviceId: peerDevice1, scope: scopeA)
        let afterUnpin = try await reopened.pinnedMasterKeys(for: scopeA)
        XCTAssertTrue(afterUnpin.isEmpty)
        let stillOrgB = try await reopened.pinnedMasterKeys(for: scopeOtherOrg)
        XCTAssertEqual(stillOrgB, [peerDevice2: masterKey2])
    }

    func testCorruptFileThrowsStorageAndNeverSilentlyReturnsEmpty() async throws {
        let base = try makeTempDir()
        let trustDir = base.appendingPathComponent("trust", isDirectory: true)
        let scope = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceA)

        let store = try FileConfidentialTrustStore(directory: trustDir)
        try await store.pin(deviceId: peerDevice1, masterKeyBase64: masterKey1, scope: scope)

        // Corrupt pins.json on disk.
        let pinsFile = trustDir.appendingPathComponent("pins.json")
        try Data("{corrupt json".utf8).write(to: pinsFile, options: .atomic)

        do {
            _ = try await store.pinnedMasterKeys(for: scope)
            XCTFail("Corrupt trust store must throw .storage rather than downgrading key-changed to unverified")
        } catch let error as ConfidentialTrustStoreError {
            XCTAssertEqual(error, .storage)
        }
    }

    func testRefusesSymlinkDirectoryAndSymlinkPinsFile() async throws {
        let base = try makeTempDir()
        let realTarget = base.appendingPathComponent("real-dir", isDirectory: true)
        try FileManager.default.createDirectory(at: realTarget, withIntermediateDirectories: true)
        let symlinkDir = base.appendingPathComponent("sym-trust", isDirectory: true)
        try FileManager.default.createSymbolicLink(at: symlinkDir, withDestinationURL: realTarget)

        XCTAssertThrowsError(try FileConfidentialTrustStore(directory: symlinkDir)) { error in
            XCTAssertEqual(error as? ConfidentialTrustStoreError, .storage)
        }

        // Symlinked pins.json inside a real directory must also be refused on read.
        let realStoreDir = base.appendingPathComponent("real-trust", isDirectory: true)
        let scope = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceA)
        let store = try FileConfidentialTrustStore(directory: realStoreDir)
        let outsideFile = base.appendingPathComponent("outside.json")
        try Data("{\"version\":1,\"scopes\":{}}".utf8).write(to: outsideFile)
        try FileManager.default.createSymbolicLink(
            at: realStoreDir.appendingPathComponent("pins.json"),
            withDestinationURL: outsideFile
        )

        do {
            _ = try await store.pinnedMasterKeys(for: scope)
            XCTFail("Symlinked pins.json must be refused")
        } catch let error as ConfidentialTrustStoreError {
            XCTAssertEqual(error, .storage)
        }
    }

    func testWipeScopeWipeAllAndAuthorityInvalidation() async throws {
        let base = try makeTempDir()
        let trustDir = base.appendingPathComponent("trust", isDirectory: true)
        let authority = ConfidentialAuthorityToken()
        let scopeA = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceA)
        let scopeB = try ConfidentialTrustScope(organisationId: orgB, membershipId: memberA, ownDeviceId: ownDeviceA)

        let store = try FileConfidentialTrustStore(directory: trustDir, authority: authority)
        try await store.pin(deviceId: peerDevice1, masterKeyBase64: masterKey1, scope: scopeA)
        try await store.pin(deviceId: peerDevice2, masterKeyBase64: masterKey2, scope: scopeB)

        // Reject pinning self device and invalid keys.
        do {
            try await store.pin(deviceId: ownDeviceA, masterKeyBase64: masterKey1, scope: scopeA)
            XCTFail("Pinning own device must be rejected")
        } catch let error as ConfidentialTrustStoreError {
            XCTAssertEqual(error, .invalidInput)
        }

        // Invalidate authority: normal reads fail closed, wipeScope still succeeds.
        authority.invalidate(.revocation)
        do {
            _ = try await store.pinnedMasterKeys(for: scopeA)
            XCTFail("Invalidated authority must block reads")
        } catch let error as ConfidentialTrustStoreError {
            XCTAssertEqual(error, .authorityInvalidated)
        }

        try await store.wipeScope(scopeA)
        let freshStore = try FileConfidentialTrustStore(directory: trustDir)
        let remainingA = try await freshStore.pinnedMasterKeys(for: scopeA)
        let remainingB = try await freshStore.pinnedMasterKeys(for: scopeB)
        XCTAssertTrue(remainingA.isEmpty)
        XCTAssertEqual(remainingB, [peerDevice2: masterKey2])

        try FileConfidentialTrustStore.wipeDirectorySync(trustDir)
        let afterWipeAll = try await freshStore.pinnedMasterKeys(for: scopeB)
        XCTAssertTrue(afterWipeAll.isEmpty)
    }

    func testWipeAllVaultTrustStoresSyncWipesProductionVaultScopedTrustPinsAndLazyInitFailsOnReadOnly() async throws {
        let base = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let vaultStore = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: "vault-prod-align",
            baseDirectory: base,
            authority: authority
        )
        let scope = try ConfidentialTrustScope(organisationId: orgA, membershipId: memberA, ownDeviceId: ownDeviceA)
        let lazyTrust = FileConfidentialTrustStore(lazyVaultStore: vaultStore, authority: authority)
        try await lazyTrust.pin(deviceId: peerDevice1, masterKeyBase64: masterKey1, scope: scope)
        let beforeWipe = try await lazyTrust.pinnedMasterKeys(for: scope)
        XCTAssertEqual(beforeWipe, [peerDevice1: masterKey1])

        // Production vault-aligned wipe removes `<base>/kodera-e2ee-vault/<vaultId>/trust-pins`.
        try FileConfidentialTrustStore.wipeAllVaultTrustStoresSync(baseDirectory: base)
        let afterWipe = try await lazyTrust.pinnedMasterKeys(for: scope)
        XCTAssertTrue(afterWipe.isEmpty)

        // Lazy init on a symlinked path does NOT throw at construction, but fails loudly on read with .storage.
        let realTarget = base.appendingPathComponent("real-target", isDirectory: true)
        try FileManager.default.createDirectory(at: realTarget, withIntermediateDirectories: true)
        let symlinkDir = base.appendingPathComponent("symlink-lazy", isDirectory: true)
        try FileManager.default.createSymbolicLink(at: symlinkDir, withDestinationURL: realTarget)
        let brokenLazy = FileConfidentialTrustStore(lazyDirectory: symlinkDir)
        do {
            _ = try await brokenLazy.pinnedMasterKeys(for: scope)
            XCTFail("Lazy trust store over symlink must fail closed with .storage on read")
        } catch let error as ConfidentialTrustStoreError {
            XCTAssertEqual(error, .storage)
        }
    }
}
