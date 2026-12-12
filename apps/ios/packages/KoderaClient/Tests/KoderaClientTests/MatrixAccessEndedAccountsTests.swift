import Foundation
import XCTest
@testable import KoderaClient

/// The shared record of homeserver accounts whose access ended: generations, the persisted pending removals
/// (failing closed whenever they cannot be read or written) and issuer-scoped sign-out.
final class MatrixAccessEndedAccountsTests: XCTestCase {
    private static let device = "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"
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

    private func suite() -> UserDefaults {
        let name = "ended-\(UUID().uuidString)"
        addTeardownBlock { UserDefaults().removePersistentDomain(forName: name) }
        return UserDefaults(suiteName: name)!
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
        XCTAssertNil(accounts.recovered(account, admission: untapped, deviceId: Self.device))
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertNil(accounts.admission(account, memberTapped: false) { _ in true })

        // A tap is admitted; a second `403` while it is in flight keeps the account ended.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        accounts.record(account, removed: true)
        XCTAssertNil(accounts.recovered(account, admission: tapped, deviceId: Self.device))
        XCTAssertEqual(accounts.state(account), .ended)

        // Only a tap that still holds recovers it, and an untapped admission never does.
        let again = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        XCTAssertTrue(accounts.isCurrent(account, again))
        XCTAssertNil(accounts.recovered(account, admission: MatrixAccountAdmission(generation: again.generation,
                                                                                     memberTapped: false), deviceId: Self.device))
        XCTAssertNotNil(accounts.recovered(account, admission: again, deviceId: Self.device))
        XCTAssertNil(accounts.state(account))
        XCTAssertFalse(accounts.isCurrent(account, again))
    }

    func testARecoveryNeverClearsAPendingRemoval() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        accounts.end(account) { _ in false }
        XCTAssertNil(accounts.recovered(account, admission: tapped, deviceId: Self.device))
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
        let file = FileMatrixAccessEndedStore(directory: dir)
        let store = CompositeMatrixAccessEndedStore(primary: file, backup: UserDefaultsMatrixAccessEndedStore(defaults: suite()))
        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertTrue(accounts.isPersisted)
        // The directory turns read-only: the record is missing, and it cannot be written.
        try manager.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
        addTeardownBlock { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
        XCTAssertThrowsError(try file.save(["k"]))
        XCTAssertThrowsError(try file.load(), "a missing record in a directory that takes no write is not an empty one")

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

        // The process ends here: `accounts` is never used again. A relaunch over the same read-only directory
        // fails closed rather than take a missing file for "nothing pending".
        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertFalse(relaunched.isPersisted)
        XCTAssertFalse(relaunched.isClear(account))
        for tapped in [false, true] {
            XCTAssertNil(relaunched.admission(account, memberTapped: tapped) { _ in removals += 1; return true })
            XCTAssertNil(relaunched.admission(unrelated, memberTapped: tapped) { _ in removals += 1; return true })
        }
        XCTAssertEqual(removals, 0)

        // The directory is writable again: the backup still names the account, so its removal is retried before
        // anything is admitted.
        try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
        XCTAssertEqual(try store.load(), [account])
        XCTAssertNil(relaunched.admission(account, memberTapped: false) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(relaunched.state(account), .ended)
        XCTAssertTrue(relaunched.isPersisted)
        XCTAssertNotNil(relaunched.admission(unrelated, memberTapped: false) { _ in true })
        XCTAssertFalse(manager.fileExists(atPath: file.url.path), "the retried removal cleared the record")
        XCTAssertEqual(try store.load(), [])
        let leftovers = try manager.contentsOfDirectory(atPath: dir.path).filter { $0.hasSuffix(".probe") }
        XCTAssertEqual(leftovers, [], "the write probe leaves nothing behind")
    }

    func testTheFileRecordFailsClosedInAReadOnlyDirectoryWhetherOrNotItExists() throws {
        let manager = FileManager.default
        for existing in [false, true] {
            let dir = directory()
            try manager.createDirectory(at: dir, withIntermediateDirectories: true)
            let file = FileMatrixAccessEndedStore(directory: dir)
            if existing { try file.save([key(issuerB)]) }
            try manager.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
            addTeardownBlock { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
            XCTAssertThrowsError(try file.load(), "existing: \(existing)")
            let accounts = MatrixAccessEndedAccounts(store: file)
            XCTAssertFalse(accounts.isPersisted)
            XCTAssertNil(accounts.admission(key(issuerA), memberTapped: true) { _ in true }, "existing: \(existing)")
            try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
            XCTAssertEqual(try file.load(), existing ? [key(issuerB)] : [])
        }
    }

    func testAPendingRemovalWhoseFileWriteFailedSurvivesTheProcessInTheBackup() throws {
        let dir = directory()
        let manager = FileManager.default
        try manager.createDirectory(at: dir, withIntermediateDirectories: true)
        let defaults = suite()
        let account = key(issuerA)
        // The vault: A's stale row.
        var row: String? = "stale"
        do {
            let store = CompositeMatrixAccessEndedStore(primary: FileMatrixAccessEndedStore(directory: dir),
                                                        backup: UserDefaultsMatrixAccessEndedStore(defaults: defaults))
            let accounts = MatrixAccessEndedAccounts(store: store)
            // Application Support turns read-only; the `403`'s Keychain removal fails, and so does the file write.
            try manager.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
            addTeardownBlock { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
            XCTAssertFalse(accounts.end(account) { _ in false })
            XCTAssertFalse(accounts.isPersisted)
        }
        // The process ends; Application Support recovers; the app relaunches on fresh instances.
        try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
        XCTAssertFalse(manager.fileExists(atPath: FileMatrixAccessEndedStore(directory: dir).url.path))
        let relaunched = MatrixAccessEndedAccounts(store: CompositeMatrixAccessEndedStore(
            primary: FileMatrixAccessEndedStore(directory: dir), backup: UserDefaultsMatrixAccessEndedStore(defaults: defaults)))
        XCTAssertEqual(relaunched.state(account), .removalPending)
        XCTAssertFalse(relaunched.isClear(account))
        // The first admission removes the stale row before anything is admitted; untapped, nothing is.
        XCTAssertNil(relaunched.admission(account, memberTapped: false) { generation in
            guard relaunched.isPendingRemoval(account, generation: generation) else { return false }
            row = nil
            return true
        })
        XCTAssertNil(row)
        XCTAssertEqual(relaunched.state(account), .ended)
        XCTAssertNil(defaults.object(forKey: UserDefaultsMatrixAccessEndedStore.defaultsKey), "the backup is cleared too")
    }

    func testALeftoverWriteProbeIsRemovedOnRelaunch() throws {
        let dir = directory()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = FileMatrixAccessEndedStore(directory: dir)
        XCTAssertEqual(file.probeURL.lastPathComponent, ".\(FileMatrixAccessEndedStore.fileName).probe")
        // A process stopped between the probe's write and its removal.
        try Data().write(to: file.probeURL)
        let relaunched = MatrixAccessEndedAccounts(store: file)
        XCTAssertTrue(relaunched.isPersisted)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.probeURL.path))
        // And a write removes one too.
        try Data().write(to: file.probeURL)
        try file.save([key(issuerA)])
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.probeURL.path))
    }

    func testTheCompositeRecordNeedsItsPrimaryAndAlwaysWritesItsBackup() throws {
        let defaults = suite()
        let backup = UserDefaultsMatrixAccessEndedStore(defaults: defaults)
        let failing = CompositeMatrixAccessEndedStore(primary: FailingMatrixAccessEndedStore(), backup: backup)
        XCTAssertThrowsError(try failing.load(), "an unreadable primary still fails closed")
        XCTAssertThrowsError(try failing.save([key(issuerA)]))
        XCTAssertEqual(try backup.load(), [key(issuerA)], "the backup was written anyway")
        defaults.set(42, forKey: UserDefaultsMatrixAccessEndedStore.defaultsKey)
        XCTAssertThrowsError(try backup.load(), "a value that is not a list of keys is unreadable, not empty")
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
            if let tappedB { XCTAssertNotNil(accounts.recovered(account, admission: tappedB, deviceId: Self.device)) }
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
            if let tappedB { XCTAssertNotNil(accounts.recovered(account, admission: tappedB, deviceId: Self.device)) }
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
            if let sibling { XCTAssertNotNil(accounts.recovered(account, admission: sibling, deviceId: Self.device)) }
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

    // MARK: Round 3e

    func testAnAdmissionNeverHoldsWhileTheRecordsLastWriteIsUnconfirmed() throws {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let a = key(issuerA), b = key(issuerB)
        let admitted = try XCTUnwrap(accounts.admission(a, memberTapped: false) { _ in true })
        XCTAssertTrue(accounts.isCurrent(a, admitted))
        // The `403`'s write fails, and so does its retry once the removal failed.
        store.saveFailures = 2
        XCTAssertFalse(accounts.end(b) { _ in false })
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertFalse(accounts.isCurrent(a, admitted), "a `403` a relaunch could lose: nothing holds")
        // The write is confirmed again: the admission (A never moved on) holds once more.
        XCTAssertNotNil(accounts.admission(a, memberTapped: false) { _ in true })
        XCTAssertTrue(accounts.isCurrent(a, admitted))
    }

    func testAnEndWhoseSessionWasRetiredRecordsAndRemovesNothing() {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let a = key(issuerA)
        let generation = accounts.generation(a)
        var removals = 0
        XCTAssertFalse(accounts.end(a, shouldEnd: { false }) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 0)
        XCTAssertNil(accounts.state(a))
        XCTAssertEqual(accounts.generation(a), generation)
        XCTAssertTrue(accounts.isClear(a))
        XCTAssertEqual(store.saves, 0)
    }

    func testAWipeWhoseRecordStillCannotBeReadKeepsItsRetry() {
        let store = FlakyEndedStore()
        store.keys = [key(issuerA), key(issuerB)]
        // The read at init and the wipe's first reread fail; the next read succeeds.
        store.loadFailures = 2
        let accounts = MatrixAccessEndedAccounts(store: store)
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertFalse(accounts.vaultWiped(issuer: issuerA), "nothing was read, so nothing was dropped")
        XCTAssertEqual(store.keys, [key(issuerA), key(issuerB)], "never re-persisted as if wiped")
        // The retried wipe reads the record and drops only that issuer's keys.
        XCTAssertTrue(accounts.vaultWiped(issuer: issuerA))
        XCTAssertEqual(store.keys, [key(issuerB)])
        XCTAssertEqual(accounts.state(key(issuerB)), .removalPending)
        XCTAssertNil(accounts.state(key(issuerA)))
    }

    // MARK: Round 3f

    func testNothingRecoversAndOnlyTheWritesOwnRowIsRemovableWhileTheRecordIsUnconfirmed() {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let ended = key(issuerA), clear = key(issuerA, "annexe.kodera.test"), other = key(issuerB)
        accounts.record(ended, removed: true)
        let tapped = MatrixAccountAdmission(generation: accounts.generation(ended), memberTapped: true, wasEnded: true)
        let untapped = MatrixAccountAdmission(generation: accounts.generation(clear), memberTapped: false)
        // Another account's marker write fails: the record is unconfirmed.
        store.saveFailures = 1
        accounts.record(other, removed: false)
        XCTAssertFalse(accounts.isPersisted)

        XCTAssertNil(accounts.recovered(ended, admission: tapped, deviceId: Self.device), "a relaunch could lose a `403` recorded meanwhile")
        XCTAssertEqual(accounts.state(ended), .ended)
        // The ended row is removable at its ended generation; the clear account's at its admission's generation.
        XCTAssertEqual(accounts.unkeptWriteGeneration(ended, admission: tapped), tapped.generation)
        XCTAssertTrue(accounts.canRemoveUnkeptWrite(ended, generation: tapped.generation))
        XCTAssertEqual(accounts.unkeptWriteGeneration(clear, admission: untapped), untapped.generation)
        XCTAssertTrue(accounts.canRemoveUnkeptWrite(clear, generation: untapped.generation))
        // Never a pending removal's row, and never at another generation.
        XCTAssertNil(accounts.unkeptWriteGeneration(other, admission: nil))
        XCTAssertFalse(accounts.canRemoveUnkeptWrite(other, generation: accounts.generation(other)))
        XCTAssertFalse(accounts.canRemoveUnkeptWrite(clear, generation: untapped.generation &+ 1))
        XCTAssertNil(accounts.unkeptWriteGeneration(clear, admission: MatrixAccountAdmission(
            generation: untapped.generation &+ 1, memberTapped: false)))

        // Once confirmed again, a clear account's row is its own: nothing to remove; the recovery goes ahead.
        XCTAssertNotNil(accounts.admission(other, memberTapped: true) { _ in true })
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertNil(accounts.unkeptWriteGeneration(clear, admission: untapped))
        XCTAssertFalse(accounts.canRemoveUnkeptWrite(clear, generation: untapped.generation))
        let recovered = accounts.recovered(ended, admission: tapped, deviceId: Self.device)
        XCTAssertNotNil(recovered)
        XCTAssertNil(accounts.state(ended))
        // A sibling admitted at the ended generation lost to that recovery; the recovered session did not.
        XCTAssertTrue(accounts.wasSupersededByRecovery(ended, admission: tapped, deviceId: Self.device))
        // Only for the device that recovered: a losing session on another device is logged out.
        XCTAssertFalse(accounts.wasSupersededByRecovery(ended, admission: tapped, deviceId: "DEVLOCAL"))
        XCTAssertFalse(accounts.wasSupersededByRecovery(ended, admission: recovered!, deviceId: Self.device))
        // A `403` after the recovery is not a recovery: the loser is logged out.
        accounts.record(ended, removed: true)
        XCTAssertFalse(accounts.wasSupersededByRecovery(ended, admission: tapped, deviceId: Self.device))
    }
}

extension MatrixAccessEndedAccountsTests {
    func testAnUnkeptRowWhoseRemovalFailedIsHeldBackAsAPendingRemoval() {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let ended = "ended", clear = "clear", other = "other"
        accounts.record(ended, removed: true)
        let endedAt = accounts.generation(ended)
        // A stale generation, or a fence that retired, records nothing.
        XCTAssertFalse(accounts.recordUnkeptRemovalFailed(ended, generation: endedAt &+ 1) { true })
        XCTAssertFalse(accounts.recordUnkeptRemovalFailed(ended, generation: endedAt) { false })
        XCTAssertEqual(accounts.state(ended), .ended)

        XCTAssertTrue(accounts.recordUnkeptRemovalFailed(ended, generation: endedAt) { true })
        XCTAssertEqual(accounts.state(ended), .removalPending)
        XCTAssertEqual(store.keys, [ended], "persisted: a relaunch retries the removal")
        XCTAssertGreaterThan(accounts.generation(ended), endedAt)
        XCTAssertNil(accounts.admission(ended, memberTapped: false) { _ in false })

        // Clear while the record is unconfirmed (another account's marker write failed): held back too.
        store.saveFailures = 1
        accounts.record(other, removed: false)
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertTrue(accounts.recordUnkeptRemovalFailed(clear, generation: 0) { true })
        XCTAssertEqual(accounts.state(clear), .removalPending)
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertEqual(store.keys, [ended, clear, other])
    }
}

// MARK: Round 3h

extension MatrixAccessEndedAccountsTests {
    func testAnotherAccountsFailedMarkerWriteNeverTurnsASupersededLoserIntoALogout() throws {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let ended = key(issuerA), other = key(issuerB)
        accounts.record(ended, removed: true)
        let tapped = MatrixAccountAdmission(generation: accounts.generation(ended), memberTapped: true, wasEnded: true)
        XCTAssertNotNil(accounts.recovered(ended, admission: tapped, deviceId: Self.device))
        // A third account's marker write fails after the recovery committed.
        store.saveFailures = 1
        accounts.record(other, removed: false)
        XCTAssertFalse(accounts.isPersisted)
        XCTAssertTrue(accounts.wasSupersededByRecovery(ended, admission: tapped, deviceId: Self.device),
                      "the winner's device is never logged out for another account's record")
        XCTAssertFalse(accounts.wasSupersededByRecovery(ended, admission: tapped, deviceId: "DEVLOCAL"))
    }

    func testAnUnkeptRowIsHeldBackEvenWhenASiblingRepairedTheRecordFirst() throws {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let account = key(issuerA), other = key(issuerB), sibling = key(issuerA, "annexe.kodera.test")
        let admitted = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        // Another account's marker write fails after A's write: A's row is found unkept at its generation.
        store.saveFailures = 1
        accounts.record(other, removed: false)
        let generation = try XCTUnwrap(accounts.unkeptWriteGeneration(account, admission: admitted))
        // A's removal of that row fails; before A records it, sibling C's admission repairs the record.
        XCTAssertNotNil(accounts.admission(sibling, memberTapped: false) { _ in true })
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: generation) { true })
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertTrue(store.keys.contains(account), "persisted: a relaunch retries the removal")
        // The next admission removes the discarded row first; it never admits it.
        var removals = 0
        XCTAssertNil(accounts.admission(account, memberTapped: false) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1)
    }

    // MARK: Round 3j

    func testEndHandsBackTheGenerationAssignedUnderItsLock() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let ended = accounts.endRecordingGeneration(account) { _ in true }
        XCTAssertTrue(ended.removed)
        XCTAssertEqual(ended.generation, 1)
        // A recovery right after the lock is released moves the account on; the handed-back value does not move.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        XCTAssertNotNil(accounts.recovered(account, admission: tapped, deviceId: Self.device))
        XCTAssertEqual(accounts.generation(account), 2)
        XCTAssertEqual(ended.generation, 1)
        // A failed removal still records the `403` at its generation; a refused one records nothing.
        let failed = accounts.endRecordingGeneration(account) { _ in false }
        XCTAssertEqual(failed.removed, false)
        XCTAssertEqual(failed.generation, 3)
        let refused = accounts.endRecordingGeneration(account, shouldEnd: { false }) { _ in true }
        XCTAssertEqual(refused.removed, false)
        XCTAssertNil(refused.generation)
        XCTAssertEqual(accounts.generation(account), 3)
    }

    func testAnUnkeptWriteWhoseRecordWasRepairedBeforeItsRemovalBecomesAPendingRemoval() throws {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let account = key(issuerA), other = key(issuerB)
        let admission = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        // Another account's marker write fails: the write under `admission` is unkept.
        store.saveFailures = 1
        accounts.record(other, removed: false)
        XCTAssertFalse(accounts.isCurrent(account, admission))
        // Still unconfirmed: the row is this write's to remove, at its own generation.
        XCTAssertEqual(accounts.claimUnkeptWriteRemoval(account, admission: admission, accessToken: "mat_a", shouldRecord: { true }),
                       admission.generation)
        // A sibling repairs the record before the removal starts.
        accounts.record(other, removed: true)
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertNil(accounts.unkeptWriteGeneration(account, admission: admission), "the old question loses the row")
        // Not while the caller's sign-in ended.
        XCTAssertNil(accounts.claimUnkeptWriteRemoval(account, admission: admission, accessToken: "mat_a", shouldRecord: { false }))
        XCTAssertNil(accounts.state(account))
        XCTAssertNil(accounts.claimUnkeptWriteRemoval(account, admission: admission, accessToken: "mat_a", shouldRecord: { true }))
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertTrue(store.keys.contains(account), "persisted for a relaunch")
        XCTAssertGreaterThan(accounts.generation(account), admission.generation)
        // A pending removal already owns the row; an untapped admission retries that removal first.
        XCTAssertNil(accounts.claimUnkeptWriteRemoval(account, admission: admission, accessToken: "mat_a", shouldRecord: { true }))
        var removals = 0
        XCTAssertNil(accounts.admission(account, memberTapped: false) { _ in removals += 1; return true })
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(accounts.state(account), .ended)
        // Ended: its generation, whatever the admission.
        XCTAssertEqual(accounts.claimUnkeptWriteRemoval(account, admission: nil, accessToken: "mat_a", shouldRecord: { true }),
                       accounts.generation(account))
        // A stale admission on a clear, confirmed account claims nothing and records nothing.
        let fresh = key(issuerA, "annexe.kodera.test")
        let stale = MatrixAccountAdmission(generation: 7, memberTapped: false)
        XCTAssertNil(accounts.claimUnkeptWriteRemoval(fresh, admission: stale, accessToken: "mat_a", shouldRecord: { true }))
        XCTAssertNil(accounts.state(fresh))
    }

    func testASessionLosesToTheStoredSessionOnItsDeviceOnlyWithAnotherToken() throws {
        let accounts = MatrixAccessEndedAccounts()
        let account = key(issuerA)
        let admission = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        XCTAssertEqual(admission.generation, 0, "no `403` at all")
        // Nothing stored yet: nothing supersedes.
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: admission, deviceId: Self.device,
                                                        accessToken: "mat_a"))
        accounts.sessionStored(account, deviceId: Self.device, accessToken: "mat_b")
        XCTAssertTrue(accounts.wasSupersededByRecovery(account, admission: admission, deviceId: Self.device,
                                                       accessToken: "mat_a"), "B's session on the same device")
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: admission, deviceId: Self.device,
                                                        accessToken: "mat_b"), "the stored session itself")
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: admission, deviceId: "KDROTHERDEVICE"),
                       "another device")
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: admission, deviceId: Self.device),
                       "no token given: not asked")
        // A `403` clears what was stored: the next stored session is the only one that counts.
        accounts.end(account) { _ in true }
        let ended = MatrixAccountAdmission(generation: accounts.generation(account), memberTapped: true, wasEnded: true)
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: ended, deviceId: Self.device,
                                                        accessToken: "mat_a"))
        // A sign-out's wipe clears it too.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        let recovered = try XCTUnwrap(accounts.recovered(account, admission: tapped, deviceId: Self.device))
        accounts.sessionStored(account, deviceId: Self.device, accessToken: "mat_new")
        XCTAssertTrue(accounts.wasSupersededByRecovery(account, admission: recovered, deviceId: Self.device,
                                                       accessToken: "mat_a"))
        XCTAssertTrue(accounts.vaultWiped(issuer: issuerA))
        let afterWipe = MatrixAccountAdmission(generation: accounts.generation(account), memberTapped: false)
        XCTAssertFalse(accounts.wasSupersededByRecovery(account, admission: afterWipe, deviceId: Self.device,
                                                        accessToken: "mat_a"))
    }

    // MARK: Slot-scoped pending removals

    private static let slotA = "00000000-0000-4000-8000-00000000000a\nINSTALL"
    private static let slotB = "00000000-0000-4000-8000-00000000000b\nINSTALL"
    private static let slotC = "00000000-0000-4000-8000-00000000000c\nINSTALL"

    /// A stores an unkept row in its slot and its removal fails: only that slot is owed.
    private func owe(_ accounts: MatrixAccessEndedAccounts, _ account: String, slot: String, token: String) {
        accounts.sessionStored(account, slot: slot, deviceId: Self.device, accessToken: token)
        accounts.markUnkeptStoredSession(account, accessToken: token)
        XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: accounts.generation(account),
                                                         accessToken: token, slot: slot) { true })
    }

    func testOwedSlotsArePersistedApartAndARelaunchRemovesOnlyThoseRows() throws {
        let store = FlakyEndedStore()
        let account = key(issuerA)
        let accounts = MatrixAccessEndedAccounts(store: store)
        accounts.sessionStored(account, slot: Self.slotB, deviceId: Self.device, accessToken: "mat_b")
        owe(accounts, account, slot: Self.slotA, token: "mat_a")
        // A second slot's failure is recorded too, although the account is already pending.
        owe(accounts, account, slot: Self.slotC, token: "mat_c")
        XCTAssertEqual(accounts.state(account), .removalPending)
        XCTAssertEqual(store.keys, [MatrixAccessEndedAccounts.slotEntry(account, slot: Self.slotA),
                                    MatrixAccessEndedAccounts.slotEntry(account, slot: Self.slotC)])
        let parts = try JSONDecoder().decode([String].self, from: Data(XCTUnwrap(store.keys.first).utf8))
        XCTAssertEqual(parts.count, 4, "issuer, server name, user ID and slot")
        XCTAssertEqual(MatrixAccessEndedAccounts.issuerOfEntry(try XCTUnwrap(store.keys.first)), issuerA)

        // Relaunch: C's row is still refused once; A's goes, and only C stays owed.
        let relaunched = MatrixAccessEndedAccounts(store: store)
        var asked: [String?] = []
        XCTAssertNil(relaunched.admission(account, memberTapped: true) { _, slot in
            asked.append(slot)
            return slot != Self.slotC
        })
        XCTAssertEqual(asked, [Self.slotA, Self.slotC], "never the sibling's slot, never the whole account")
        XCTAssertEqual(relaunched.state(account), .removalPending)
        XCTAssertEqual(store.keys, [MatrixAccessEndedAccounts.slotEntry(account, slot: Self.slotC)])
        asked = []
        let admission = try XCTUnwrap(relaunched.admission(account, memberTapped: true) { _, slot in
            asked.append(slot)
            return true
        })
        XCTAssertEqual(asked, [Self.slotC])
        XCTAssertTrue(admission.wasEnded)
        XCTAssertEqual(relaunched.state(account), .ended)
        XCTAssertEqual(store.keys, [])
    }

    func testAWholeAccountRemovalTakesPrecedenceOverOwedSlotsAndLegacyKeysStayWhole() throws {
        let store = FlakyEndedStore()
        let account = key(issuerA)
        let accounts = MatrixAccessEndedAccounts(store: store)
        owe(accounts, account, slot: Self.slotA, token: "mat_a")
        // A `403` then ends every session of the account: every row goes, whichever slot.
        XCTAssertFalse(accounts.end(account) { _ in false })
        XCTAssertEqual(store.keys, [account])
        var asked: [String?] = []
        _ = MatrixAccessEndedAccounts(store: store).admission(account, memberTapped: false) { _, slot in
            asked.append(slot)
            return false
        }
        XCTAssertEqual(asked, [nil])
        // A second slot failing under it never narrows it.
        accounts.sessionStored(account, slot: Self.slotC, deviceId: Self.device, accessToken: "mat_c")
        XCTAssertFalse(accounts.recordUnkeptRemovalFailed(account, generation: accounts.generation(account),
                                                          accessToken: "mat_c", slot: Self.slotC) { true })
        XCTAssertEqual(store.keys, [account])
        // A legacy newline-joined key is the whole account's too.
        let legacy = FlakyEndedStore()
        legacy.keys = ["\(issuerA)\natelier.kodera.test\n@member:atelier.kodera.test"]
        asked = []
        _ = MatrixAccessEndedAccounts(store: legacy).admission(account, memberTapped: false) { _, slot in
            asked.append(slot)
            return true
        }
        XCTAssertEqual(asked, [nil])
        // A sign-out of the issuer drops the owed slots with the rest.
        let wiped = FlakyEndedStore()
        let both = MatrixAccessEndedAccounts(store: wiped)
        owe(both, account, slot: Self.slotA, token: "mat_a")
        owe(both, key(issuerB), slot: Self.slotB, token: "mat_b")
        XCTAssertTrue(both.vaultWiped(issuer: issuerA))
        XCTAssertEqual(wiped.keys, [MatrixAccessEndedAccounts.slotEntry(key(issuerB), slot: Self.slotB)])
    }

    func testCompletingAnOwedSlotsRemovalKeepsEverySiblingSlotProtectedFromALogout() throws {
        let accounts = MatrixAccessEndedAccounts(store: FlakyEndedStore())
        let account = key(issuerA)
        let before = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        // B's row (D, mat_b) is in its own slot; A's unkept row's removal fails and is owed.
        accounts.sessionStored(account, slot: Self.slotB, deviceId: Self.device, accessToken: "mat_b")
        owe(accounts, account, slot: Self.slotA, token: "mat_a")
        // The retry removes A's slot only; B's slot stays recorded.
        let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _, slot in slot == Self.slotA })
        XCTAssertEqual(accounts.state(account), .ended)
        // Already while the account is ended, before any recovery: B's row is still in the vault.
        XCTAssertNil(accounts.beginDeviceLogout(account, deviceId: Self.device, admission: before, accessToken: "mat_x"),
                     "B's row on D is still in the vault while the account is ended")
        XCTAssertNil(accounts.beginDeviceLogout(account, deviceId: nil, admission: before, accessToken: "mat_x"),
                     "nor an answer whose device is unknown")
        XCTAssertFalse(accounts.hasActiveDeviceLogout(account, deviceId: Self.device))
        // A's tapped try recovers on another device E, in A's slot.
        XCTAssertNotNil(accounts.recoverAndStoreSession(account, slot: Self.slotA, deviceId: "KDREEEEEEEEEEEE",
                                                        accessToken: "mat_e", recovering: tapped))
        XCTAssertNil(accounts.state(account))
        // A delayed malformed answer from before names D: B's device is never logged out.
        XCTAssertNil(accounts.beginDeviceLogout(account, deviceId: Self.device, admission: before, accessToken: "mat_x"),
                     "B's row on D is still in the vault")
        XCTAssertFalse(accounts.hasActiveDeviceLogout(account, deviceId: Self.device))
    }

    func testAWhole403StillLetsALosingSessionBeLoggedOutOnceTheAccountsRowsAreGone() throws {
        for removed in [true, false] {
            let accounts = MatrixAccessEndedAccounts(store: FlakyEndedStore())
            let account = key(issuerA)
            let before = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
            accounts.sessionStored(account, slot: Self.slotB, deviceId: Self.device, accessToken: "mat_b")
            XCTAssertNil(accounts.beginDeviceLogout(account, deviceId: Self.device, admission: before, accessToken: "mat_x"))
            // A `403` ends every session of the account: no slot's row is relied on any more.
            accounts.record(account, removed: removed)
            let lease = try XCTUnwrap(accounts.beginDeviceLogout(account, deviceId: Self.device, admission: before,
                                                                 accessToken: "mat_x"),
                                      "the losing session is logged out (removed: \(removed))")
            XCTAssertTrue(accounts.hasActiveDeviceLogout(account, deviceId: Self.device))
            lease.finish()
            XCTAssertFalse(accounts.hasActiveDeviceLogout(account, deviceId: Self.device))
        }
    }

    func testTheLastOwedSlotsRemovalEndsTheAccountInTheSameStepSoAConcurrentRetryNeverTakesTheWholeAccount() throws {
        let store = FlakyEndedStore()
        let account = key(issuerA)
        let accounts = MatrixAccessEndedAccounts(store: store)
        // B's healthy row; A's and C's unkept rows are owed.
        accounts.sessionStored(account, slot: Self.slotB, deviceId: Self.device, accessToken: "mat_b")
        owe(accounts, account, slot: Self.slotA, token: "mat_a")
        owe(accounts, account, slot: Self.slotC, token: "mat_c")
        var rows: Set<String> = [Self.slotA, Self.slotB, Self.slotC]
        var siblingAsked: [String?] = []
        var siblingAdmissions: [MatrixAccountAdmission?] = []
        var nested = false
        var aCalls = 0
        // A sibling's retry, run concurrently: it removes whatever it is told is owed.
        func siblingRetry() {
            let admission = accounts.admission(account, memberTapped: false) { _, slot in
                siblingAsked.append(slot)
                guard let slot else { rows.removeAll(); return true }
                rows.remove(slot)
                return true
            }
            siblingAdmissions.append(admission)
        }
        // A's retry. While A's row is being deleted, another retry removes C's row (A's delete is still in
        // flight there, and fails for it): once A's own delete lands, A's slot is the last one owed.
        let outer = accounts.admission(account, memberTapped: false) { _, slot in
            switch slot {
            case Self.slotA?:
                aCalls += 1
                if !nested {
                    nested = true
                    _ = accounts.admission(account, memberTapped: false) { _, inner in
                        guard inner == Self.slotC else { return false }
                        rows.remove(Self.slotC)
                        return true
                    }
                }
                rows.remove(Self.slotA)
                return true
            case Self.slotC?:
                // Right after A's delete was recorded: a sibling's retry interleaves here.
                siblingRetry()
                rows.remove(Self.slotC)
                return true
            default:
                XCTFail("never the whole account, never B's slot: \(String(describing: slot))")
                return false
            }
        }
        XCTAssertNil(outer, "untapped")
        XCTAssertFalse(siblingAsked.contains(nil), "a concurrent retry is never told the whole account is owed")
        XCTAssertTrue(siblingAdmissions.allSatisfy { $0 == nil })
        XCTAssertEqual(rows, [Self.slotB], "B's healthy row survives")
        XCTAssertEqual(accounts.state(account), .ended)
        XCTAssertEqual(store.keys, [])
        // A retry made right after also leaves B's row alone.
        siblingRetry()
        XCTAssertEqual(rows, [Self.slotB])
        XCTAssertFalse(siblingAsked.contains(nil))
        XCTAssertEqual(aCalls, 1)
    }

    func testASecondWritersFailedRemovalIsStillOwedAfterASiblingsRetryEndedTheAccount() throws {
        // Twice: once with a replacement row stored in B's slot before B's failure is reported, once without.
        for replacedInB in [true, false] {
            let store = FlakyEndedStore()
            let account = key(issuerA)
            let accounts = MatrixAccessEndedAccounts(store: store)
            accounts.record(account, removed: true)
            let tapped = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
            // A and B each stored an unkept row in their own slot (their recoveries lost) and both claim its removal.
            XCTAssertNil(accounts.recoverAndStoreSession(account, slot: Self.slotA, deviceId: Self.device,
                                                         accessToken: "mat_a", recovering: nil))
            accounts.markUnkeptStoredSession(account, accessToken: "mat_a")
            XCTAssertNil(accounts.recoverAndStoreSession(account, slot: Self.slotB, deviceId: "KDRBBBBBBBBBBBB",
                                                         accessToken: "mat_b", recovering: nil))
            accounts.markUnkeptStoredSession(account, accessToken: "mat_b")
            let claimedA = try XCTUnwrap(accounts.claimUnkeptWriteRemoval(account, admission: tapped, accessToken: "mat_a",
                                                                          slot: Self.slotA) { true })
            let claimedB = try XCTUnwrap(accounts.claimUnkeptWriteRemoval(account, admission: tapped, accessToken: "mat_b",
                                                                          slot: Self.slotB) { true })
            XCTAssertEqual(claimedA, claimedB)
            // A's Keychain failure is recorded first; an opener retries A's slot alone, and the account ends.
            XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: claimedA, accessToken: "mat_a",
                                                             slot: Self.slotA) { true })
            var asked: [String?] = []
            XCTAssertNil(accounts.admission(account, memberTapped: false) { _, slot in asked.append(slot); return true })
            XCTAssertEqual(asked, [Self.slotA])
            XCTAssertEqual(accounts.state(account), .ended)
            if replacedInB {
                // A replacement row is stored in B's own claimed slot while `mat_b` stays marked unkept: B's failure
                // names a row that is no longer the one last stored there, so it records nothing and owes nothing.
                XCTAssertNil(accounts.recoverAndStoreSession(account, slot: Self.slotB, deviceId: "KDRBBBBBBBBBBBB",
                                                             accessToken: "mat_b2", recovering: nil))
                XCTAssertTrue(accounts.isUnkeptStoredSession(account, accessToken: "mat_b"))
                XCTAssertFalse(accounts.recordUnkeptRemovalFailed(account, generation: claimedB, accessToken: "mat_b",
                                                                  slot: Self.slotB) { true })
                XCTAssertEqual(accounts.state(account), .ended)
                XCTAssertEqual(store.keys, [], "no debt is persisted")
                continue
            }
            // B's failure, claimed at the older generation, is still owed: its row is still in the vault.
            XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: claimedB, accessToken: "mat_b",
                                                             slot: Self.slotB) { true })
            XCTAssertEqual(accounts.state(account), .removalPending)
            XCTAssertEqual(store.keys, [MatrixAccessEndedAccounts.slotEntry(account, slot: Self.slotB)])
            // A relaunch removes B's row, and only it, before anything is admitted.
            let relaunched = MatrixAccessEndedAccounts(store: store)
            asked = []
            XCTAssertNotNil(relaunched.admission(account, memberTapped: true) { _, slot in asked.append(slot); return true })
            XCTAssertEqual(asked, [Self.slotB])
            XCTAssertEqual(relaunched.state(account), .ended)
            XCTAssertEqual(store.keys, [])
        }
    }

    func testAnUnkeptRowWithNoTokenOrSlotTurnsAnOwedSlotsRemovalIntoTheWholeAccounts() throws {
        enum Report { case noToken, noSlot, claim }
        for report in [Report.noToken, .noSlot, .claim] {
            let store = FlakyEndedStore()
            let account = key(issuerA)
            let accounts = MatrixAccessEndedAccounts(store: store)
            accounts.sessionStored(account, slot: Self.slotB, deviceId: Self.device, accessToken: "mat_b")
            owe(accounts, account, slot: Self.slotA, token: "mat_a")
            let generation = accounts.generation(account)
            XCTAssertEqual(store.keys, [MatrixAccessEndedAccounts.slotEntry(account, slot: Self.slotA)])
            switch report {
            case .noToken:
                XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: generation, accessToken: nil,
                                                                 slot: Self.slotC) { true })
            case .noSlot:
                XCTAssertTrue(accounts.recordUnkeptRemovalFailed(account, generation: generation, accessToken: "mat_u",
                                                                 slot: "") { true })
            case .claim:
                accounts.markUnkeptStoredSession(account, accessToken: "mat_u")
                XCTAssertNil(accounts.claimUnkeptWriteRemoval(account, admission: nil, accessToken: "mat_u",
                                                              slot: "") { true })
            }
            XCTAssertEqual(accounts.state(account), .removalPending, "\(report)")
            XCTAssertEqual(store.keys, [account], "the whole account's removal is owed (\(report))")
            XCTAssertGreaterThan(accounts.generation(account), generation)
            // The retry removes every row of the account, the unidentified one with them, before it ends.
            for retrier in [accounts, MatrixAccessEndedAccounts(store: store)] {
                var asked: [String?] = []
                XCTAssertNotNil(retrier.admission(account, memberTapped: true) { _, slot in asked.append(slot); return true })
                XCTAssertEqual(asked, [nil], "\(report)")
                XCTAssertEqual(retrier.state(account), .ended)
            }
        }
    }

    func testAnEndedAccountsWriteWhoseRecoveryDidNotCommitIsMarkedUnkeptInTheSameStep() throws {
        let store = FlakyEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let account = key(issuerA)
        accounts.record(account, removed: true)
        let a = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        let b = try XCTUnwrap(accounts.admission(account, memberTapped: true) { _ in true })
        // B recovers first; A's write then finds a healthy record but loses its recovery.
        XCTAssertNotNil(accounts.recoverAndStoreSession(account, slot: Self.slotB, deviceId: Self.device,
                                                        accessToken: "mat_b", recovering: b))
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertNil(accounts.recoverAndStoreSession(account, slot: Self.slotA, deviceId: Self.device,
                                                     accessToken: "mat_a", recovering: a))
        XCTAssertTrue(accounts.isUnkeptStoredSession(account, accessToken: "mat_a"), "never restorable")
        XCTAssertFalse(accounts.isUnkeptStoredSession(account, accessToken: "mat_b"))
        // A write on a clear account asks no recovery and is kept as before.
        let clear = try XCTUnwrap(accounts.admission(account, memberTapped: false) { _ in true })
        XCTAssertNil(accounts.recoverAndStoreSession(account, slot: Self.slotC, deviceId: Self.device,
                                                     accessToken: "mat_c", recovering: clear))
        XCTAssertFalse(accounts.isUnkeptStoredSession(account, accessToken: "mat_c"))
    }
}

/// A record whose next reads or writes fail, as many times as asked.
private final class FlakyEndedStore: MatrixAccessEndedStore, @unchecked Sendable {
    struct Failed: Error {}
    private let lock = NSLock()
    private var _keys: Set<String> = []
    private var _loadFailures = 0
    private var _saveFailures = 0
    private var _saves = 0
    var keys: Set<String> {
        get { lock.withLock { _keys } }
        set { lock.withLock { _keys = newValue } }
    }
    var loadFailures: Int {
        get { lock.withLock { _loadFailures } }
        set { lock.withLock { _loadFailures = newValue } }
    }
    var saveFailures: Int {
        get { lock.withLock { _saveFailures } }
        set { lock.withLock { _saveFailures = newValue } }
    }
    var saves: Int { lock.withLock { _saves } }
    func load() throws -> Set<String> {
        try lock.withLock {
            if _loadFailures > 0 { _loadFailures -= 1; throw Failed() }
            return _keys
        }
    }
    func save(_ keys: Set<String>) throws {
        try lock.withLock {
            if _saveFailures > 0 { _saveFailures -= 1; throw Failed() }
            _saves += 1
            _keys = keys
        }
    }
}
