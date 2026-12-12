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
        let untapped = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        XCTAssertTrue(accounts.isCurrent(account, untapped))
        accounts.end(account) { _ in true }
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertFalse(accounts.isCurrent(account, untapped))
        XCTAssertNil(accounts.recovered(account, admission: untapped))
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertNil(accounts.admission(account, memberTapped: false) { _ in true })

        // A tap is admitted; a second `403` while it is in flight keeps the account ended.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        accounts.record(account, removed: true)
        XCTAssertNil(accounts.recovered(account, admission: tapped))
        XCTAssertEqual(accounts.state(account), .ended)

        // Only a tap that still holds recovers it, and an untapped admission never does.
        let again = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        XCTAssertTrue(accounts.isCurrent(account, again))
        XCTAssertNil(accounts.recovered(account, admission: MatrixAccountAdmission(generation: again.generation,
                                                                                     memberTapped: false)))
        XCTAssertNotNil(accounts.recovered(account, admission: again))
        XCTAssertNil(accounts.state(account))
        XCTAssertFalse(accounts.isCurrent(account, again))
    }

    func testARecoveryNeverClearsAPendingRemoval() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        accounts.end(account) { _ in false }
        XCTAssertNil(accounts.recovered(account, admission: tapped))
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
            XCTAssertFalse(accounts.admits(other, memberTapped: tapped) { _ in removals += 1; return true })
            XCTAssertFalse(accounts.admits(pending, memberTapped: tapped) { _ in removals += 1; return true })
        }
        XCTAssertEqual(removals, 0, "nothing is removed or read while the record is unknown")
        // A `403` meanwhile is held in memory, and the unreadable record is never written over.
        accounts.record(other, removed: false)
        XCTAssertEqual(accounts.state(other), .removalPending)
        XCTAssertEqual(try Data(contentsOf: store.url), Data("corrupt".utf8))

        // The record is readable again: its pending removal is retried before anything else is admitted.
        try JSONEncoder().encode([pending]).write(to: store.url)
        XCTAssertNil(accounts.admission(pending, memberTapped: false) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(accounts.state(pending), .ended)
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertEqual(try store.load(), [other])
        XCTAssertNotNil(accounts.admission(pending, memberTapped: true) { _ in true })
        XCTAssertNotNil(accounts.admission(key(issuerB), memberTapped: false) { _ in true })
    }

    func testAWriteThatFailsPropagatesHoldsTheAccountAndIsRetriedBeforeAnyAdmission() throws {
        let dir = directory()
        let manager = FileManager.default
        try manager.createDirectory(at: dir, withIntermediateDirectories: true)
        let store = FileMatrixAccessEndedStore(directory: dir)
        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertTrue(accounts.isPersisted)
        // The directory turns read-only: the record is missing, and it cannot be written.
        try manager.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
        addTeardownBlock { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
        XCTAssertThrowsError(try store.save(["k"]))
        XCTAssertThrowsError(try store.load(), "a missing record in a directory that takes no write is not an empty one")

        let account = key(issuerA)
        let unrelated = key(issuerB)
        // The `403`'s removal fails and so does its write: the account is still held in memory.
        XCTAssertFalse(accounts.end(account) { _ in false })
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertFalse(accounts.isClear(unrelated), "an unconfirmed write leaves no account clear")
        var removals = 0
        XCTAssertFalse(accounts.admits(account, memberTapped: true) { _ in removals += 1; return true })
        XCTAssertFalse(accounts.admits(unrelated, memberTapped: false) { _ in true }, "unconfirmed: nothing is admitted")
        XCTAssertEqual(removals, 0)

        // A relaunch over the same read-only directory finds no record, and fails closed rather than take that
        // for "nothing pending": nothing is admitted, so no stored session is restored.
        let relaunchedReadOnly = MatrixAccessEndedAccounts(store: store)
        XCTAssertFalse(relaunchedReadOnly.isPersisted)
        XCTAssertFalse(relaunchedReadOnly.isClear(account))
        for tapped in [false, true] {
            XCTAssertNil(relaunchedReadOnly.admission(account, memberTapped: tapped) { _ in removals += 1; return true })
            XCTAssertNil(relaunchedReadOnly.admission(unrelated, memberTapped: tapped) { _ in removals += 1; return true })
        }
        XCTAssertEqual(removals, 0)

        // The directory is writable again: the next admission writes the record first, then goes on.
        try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
        XCTAssertTrue(accounts.admits(unrelated, memberTapped: false) { _ in true })
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertEqual(try store.load(), [account])
        let excluded = try store.url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup
        XCTAssertEqual(excluded, true)
        // A relaunch on that record holds the account back before anything is read.
        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertEqual(relaunched.state(account), .removalPending)
        // The relaunch that failed closed reads the record now, and retries the removal before admitting.
        XCTAssertNil(relaunchedReadOnly.admission(account, memberTapped: false) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(relaunchedReadOnly.state(account), .ended)
        XCTAssertTrue(relaunchedReadOnly.isPersisted)
        XCTAssertNotNil(relaunchedReadOnly.admission(unrelated, memberTapped: false) { _ in true })
        XCTAssertFalse(manager.fileExists(atPath: store.url.path), "the retried removal cleared the record")
        let leftovers = try manager.contentsOfDirectory(atPath: dir.path).filter { $0.hasSuffix(".probe") }
        XCTAssertEqual(leftovers, [], "the write probe leaves nothing behind")
    }

    func testARecordWithNoDirectoryToHoldItAdmitsNothing() {
        let accounts = MatrixAccessEndedAccounts(store: FailingMatrixAccessEndedStore())
        XCTAssertFalse(accounts.isPersisted)
        let account = key(issuerA)
        XCTAssertFalse(accounts.isClear(account))
        var removals = 0
        for tapped in [false, true] {
            XCTAssertNil(accounts.admission(account, memberTapped: tapped) { _ in removals += 1; return true })
        }
        // A `403` whose removal fails is held in memory; one whose removal succeeded is ended. Neither is admitted.
        XCTAssertFalse(accounts.end(account) { _ in false })
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertTrue(accounts.end(account) { _ in removals += 1; return true })
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertFalse(accounts.vaultWiped(issuer: issuerA), "the wipe is reported unwritten")
        XCTAssertNil(accounts.admission(account, memberTapped: true) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1, "only the `403`'s own removal ran")
    }

    // MARK: A pending removal's retries never overtake a newer state

    func testAStalePendingRemovalRetryNeverClearsANewerPendingRemoval() throws {
        let store = FileMatrixAccessEndedStore(directory: directory())
        let accounts = MatrixAccessEndedAccounts(store: store)
        let account = key(issuerA)
        accounts.end(account) { _ in false }
        let staleGeneration = accounts.generation(account)

        var retryGeneration: UInt64?
        // Retry A waits inside its removal while sibling B retries, recovers and hears a newer `403`.
        let admittedA = accounts.admission(account, memberTapped: true) { generation in
            retryGeneration = generation
            let tappedB = accounts.admission(account, memberTapped: true) { _ in true }
            XCTAssertNotNil(tappedB)
            if let tappedB { XCTAssertNotNil(accounts.recovered(account, admission: tappedB)) }
            XCTAssertFalse(accounts.end(account) { _ in false })
            return true
        }
        XCTAssertEqual(retryGeneration, staleGeneration)
        XCTAssertNil(admittedA, "a retry that went stale admits nothing")
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertGreaterThan(accounts.generation(account), staleGeneration)
        XCTAssertEqual(try store.load(), [account], "the newer pending removal stays on disk")
    }

    func testAStaleEndCompletionNeverClearsANewerPendingRemoval() throws {
        let store = FileMatrixAccessEndedStore(directory: directory())
        let accounts = MatrixAccessEndedAccounts(store: store)
        let account = key(issuerA)
        var newerGeneration: UInt64 = 0
        // `end` A is suspended in its removal; meanwhile B retries, recovers and records a newer `403`.
        let recordedA = accounts.end(account) { generationA in
            XCTAssertTrue(accounts.isPendingRemoval(account, generation: generationA))
            let tappedB = accounts.admission(account, memberTapped: true) { _ in true }
            XCTAssertNotNil(tappedB)
            if let tappedB { XCTAssertNotNil(accounts.recovered(account, admission: tappedB)) }
            XCTAssertFalse(accounts.end(account) { generationB in
                newerGeneration = generationB
                return false
            })
            XCTAssertFalse(accounts.isPendingRemoval(account, generation: generationA))
            return true
        }
        XCTAssertFalse(recordedA)
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertEqual(accounts.generation(account), newerGeneration)
        XCTAssertEqual(try store.load(), [account])
        XCTAssertNil(accounts.admission(account, memberTapped: false) { _ in false })
    }

    func testAConcurrentPendingRemovalRetryNeverDeletesANewlyRecoveredSession() throws {
        let accounts = MatrixAccessEndedAccounts(store: FileMatrixAccessEndedStore(directory: directory()))
        let account = key(issuerA)
        // The vault: one row, removed only while the removal asking for it is still the account's current one
        // (as `KeychainSessionVault.removeSession` asks under its lock).
        var row: String? = "old"
        func vaultRemove(_ generation: UInt64) -> Bool {
            guard accounts.isPendingRemoval(account, generation: generation) else { return false }
            row = nil
            return true
        }
        accounts.end(account) { _ in false }

        let retry1 = accounts.admission(account, memberTapped: false) { generation in
            // Retry 1 is suspended before its vault write; tapped sibling 2 removes the old row, recovers and
            // stores a new session.
            let sibling = accounts.admission(account, memberTapped: true, remove: vaultRemove)
            XCTAssertEqual(sibling?.wasEnded, true)
            XCTAssertNil(row)
            row = "new"
            if let sibling { XCTAssertNotNil(accounts.recovered(account, admission: sibling)) }
            return vaultRemove(generation)
        }
        XCTAssertNil(retry1)
        XCTAssertEqual(row, "new", "the newly stored session is never deleted")
        XCTAssertNil(accounts.state(account), "the recovery is never undone")
        let after = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in XCTFail(); return false })
        XCTAssertFalse(after.wasEnded)
    }

    // MARK: Keys written by earlier builds

    func testALegacyNewlineJoinedKeyIsHeldBackAndClearedByItsIssuersWipe() throws {
        let dir = directory()
        let store = FileMatrixAccessEndedStore(directory: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let server = "atelier.kodera.test"
        let legacyA = [issuerA, server, "@member:\(server)"].joined(separator: "\n")
        let legacyB = [issuerB, server, "@member:\(server)"].joined(separator: "\n")
        try JSONEncoder().encode([legacyA, legacyB]).write(to: store.url)

        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertEqual(accounts.state(key(issuerA)), .removalPending)
        var removals = 0
        XCTAssertNil(accounts.admission(key(issuerA), memberTapped: false) { _ in removals += 1; return false })
        XCTAssertEqual(removals, 1, "the removal is retried for the account the legacy key names")

        XCTAssertTrue(accounts.vaultWiped(issuer: issuerA))
        XCTAssertNil(accounts.state(key(issuerA)))
        XCTAssertEqual(accounts.state(key(issuerB)), .removalPending)
        XCTAssertEqual(try store.load(), [key(issuerB)], "written back in today's form")

        // The same, read after a failed first read.
        try JSONEncoder().encode([legacyA]).write(to: store.url)
        try FileManager.default.removeItem(at: store.url)
        try FileManager.default.createDirectory(at: store.url, withIntermediateDirectories: true)
        let reloaded = MatrixAccessEndedAccounts(store: store)
        XCTAssertFalse(reloaded.isPersisted)
        try FileManager.default.removeItem(at: store.url)
        try JSONEncoder().encode([legacyA]).write(to: store.url)
        XCTAssertNil(reloaded.admission(key(issuerA), memberTapped: true) { _ in false })
        XCTAssertEqual(reloaded.state(key(issuerA)), .removalPending)
        XCTAssertNil(reloaded.state(legacyA))
    }

    // MARK: Sign-out wipes one issuer only

    func testWipingOneIssuersVaultKeepsEveryOtherIssuersMarkersAcrossARelaunch() throws {
        let store = FileMatrixAccessEndedStore(directory: directory())
        let accounts = MatrixAccessEndedAccounts(store: store)
        let a = key(issuerA), aAnnexe = key(issuerA, "annexe.kodera.test"), b = key(issuerB)
        accounts.end(a) { _ in false }
        accounts.end(aAnnexe) { _ in true }
        accounts.end(b) { _ in false }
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
