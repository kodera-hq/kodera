import Foundation
import XCTest
@testable import KoderaClient

/// The shared record of homeserver accounts whose access ended: generations, the persisted pending removals
/// (failing closed whenever they cannot be read or written) and issuer-scoped sign-out.
final class MatrixAccessEndedAccountsTests: XCTestCase {
    private let issuerA = "https://auth.kodera.test/realms/a"
    private let issuerB = "https://auth.kodera.test/realms/ab"

    private func key(_ issuer: String, _ server: String = "atelier.kodera.test") -> String {
        MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: server, userId: "@member:\(server)")
    }

    private func directory() -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }

    // MARK: Generations

    func testAnAdmissionNoLongerHoldsOnceA403IsRecordedAndCannotRecoverTheAccount() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let untapped = try XCTUnwrap(accounts.admission(account, memberTapped: false) { true })
        XCTAssertTrue(accounts.isCurrent(account, untapped))
        accounts.end(account) { true }
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertFalse(accounts.isCurrent(account, untapped))
        XCTAssertFalse(accounts.recovered(account, admission: untapped))
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertNil(accounts.admission(account, memberTapped: false) { true })

        // A tap is admitted; a second `403` while it is in flight keeps the account ended.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { true })
        accounts.record(account, removed: true)
        XCTAssertFalse(accounts.recovered(account, admission: tapped))
        XCTAssertEqual(accounts.state(account), .ended)

        // Only a tap that still holds recovers it, and an untapped admission never does.
        let again = try XCTUnwrap(accounts.admission(account, memberTapped: true) { true })
        XCTAssertTrue(accounts.isCurrent(account, again))
        XCTAssertFalse(accounts.recovered(account, admission: MatrixAccountAdmission(generation: again.generation,
                                                                                     memberTapped: false)))
        XCTAssertTrue(accounts.recovered(account, admission: again))
        XCTAssertNil(accounts.state(account))
        XCTAssertFalse(accounts.isCurrent(account, again))
    }

    func testARecoveryNeverClearsAPendingRemoval() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { true })
        accounts.end(account) { false }
        XCTAssertFalse(accounts.recovered(account, admission: tapped))
        XCTAssertEqual(accounts.state(account), .removalPending)
    }

    // MARK: The persisted record fails closed

    func testAMissingFileIsEmptyButACorruptOrUnreadableOneThrows() throws {
        let dir = directory()
        let store = FileMatrixAccessEndedStore(directory: dir)
        XCTAssertEqual(try store.load(), [])
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("not json".utf8).write(to: store.url)
        XCTAssertThrowsError(try store.load())
        try Data(#"{"a":1}"#.utf8).write(to: store.url)
        XCTAssertThrowsError(try store.load())
        // A directory where the file should be: unreadable, not missing.
        try FileManager.default.removeItem(at: store.url)
        try FileManager.default.createDirectory(at: store.url, withIntermediateDirectories: true)
        XCTAssertThrowsError(try store.load())
    }

    func testAnUnreadableRecordAtInitAdmitsNothingUntilItCanBeRead() throws {
        let dir = directory()
        let store = FileMatrixAccessEndedStore(directory: dir)
        let pending = key(issuerA)
        let other = key(issuerA, "annexe.kodera.test")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("corrupt".utf8).write(to: store.url)

        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertFalse(accounts.isClear(other))
        var removals = 0
        for tapped in [false, true] {
            XCTAssertFalse(accounts.admits(other, memberTapped: tapped) { removals += 1; return true })
            XCTAssertFalse(accounts.admits(pending, memberTapped: tapped) { removals += 1; return true })
        }
        XCTAssertEqual(removals, 0, "nothing is removed or read while the record is unknown")
        // A `403` meanwhile is held in memory, and the unreadable record is never written over.
        accounts.record(other, removed: false)
        XCTAssertEqual(accounts.state(other), .removalPending)
        XCTAssertEqual(try Data(contentsOf: store.url), Data("corrupt".utf8))

        // The record is readable again: its pending removal is retried before anything else is admitted.
        try JSONEncoder().encode([pending]).write(to: store.url)
        XCTAssertNil(accounts.admission(pending, memberTapped: false) { removals += 1; return true })
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(accounts.state(pending), .ended)
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertEqual(try store.load(), [other])
        XCTAssertNotNil(accounts.admission(pending, memberTapped: true) { true })
        XCTAssertNotNil(accounts.admission(key(issuerB), memberTapped: false) { true })
    }

    func testAWriteThatFailsPropagatesHoldsTheAccountAndIsRetriedBeforeAnyAdmission() throws {
        let dir = directory()
        // A read-only directory: the record is missing (an empty one), and it cannot be written.
        let manager = FileManager.default
        try manager.createDirectory(at: dir, withIntermediateDirectories: true)
        try manager.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
        addTeardownBlock { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
        let store = FileMatrixAccessEndedStore(directory: dir)
        XCTAssertEqual(try store.load(), [])
        XCTAssertThrowsError(try store.save(["k"]))

        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertTrue(accounts.isPersisted)
        let account = key(issuerA)
        let unrelated = key(issuerB)
        // The `403`'s removal fails and so does its write: the account is still held in memory.
        XCTAssertFalse(accounts.end(account) { false })
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertFalse(accounts.isPersisted)
        var removals = 0
        XCTAssertFalse(accounts.admits(account, memberTapped: true) { removals += 1; return true })
        XCTAssertFalse(accounts.admits(unrelated, memberTapped: false) { true }, "unconfirmed: nothing is admitted")
        XCTAssertEqual(removals, 0)

        // The directory is writable again: the next admission writes the record first, then goes on.
        try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
        XCTAssertTrue(accounts.admits(unrelated, memberTapped: false) { true })
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertEqual(try store.load(), [account])
        let excluded = try store.url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup
        XCTAssertEqual(excluded, true)
        // A relaunch on that record holds the account back before anything is read.
        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertEqual(relaunched.state(account), .removalPending)
    }

    // MARK: Sign-out wipes one issuer only

    func testWipingOneIssuersVaultKeepsEveryOtherIssuersMarkersAcrossARelaunch() throws {
        let store = FileMatrixAccessEndedStore(directory: directory())
        let accounts = MatrixAccessEndedAccounts(store: store)
        let a = key(issuerA), aAnnexe = key(issuerA, "annexe.kodera.test"), b = key(issuerB)
        accounts.end(a) { false }
        accounts.end(aAnnexe) { true }
        accounts.end(b) { false }
        let admittedB = accounts.generation(b)

        accounts.vaultWiped(issuer: issuerB)
        XCTAssertNil(accounts.state(b))
        XCTAssertNotEqual(accounts.generation(b), admittedB, "an admission from before the wipe no longer holds")
        XCTAssertEqual(accounts.state(a), .removalPending)
        XCTAssertEqual(accounts.state(aAnnexe), .ended)
        XCTAssertEqual(try store.load(), [a])

        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertEqual(relaunched.state(a), .removalPending)
        XCTAssertNil(relaunched.state(b))

        relaunched.vaultWiped(issuer: issuerA)
        XCTAssertNil(relaunched.state(a))
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.url.path))
    }

    func testAccountKeysCannotRunIntoEachOther() {
        XCTAssertNotEqual(MatrixAccessEndedAccounts.accountKey(issuer: "https://a\nb", serverName: "c", userId: "@u:c"),
                          MatrixAccessEndedAccounts.accountKey(issuer: "https://a", serverName: "b\nc", userId: "@u:c"))
    }
}
