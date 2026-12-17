import CryptoKit
import Foundation
import XCTest
@testable import KoderaAuth
@testable import KoderaClient
@testable import KoderaDomain

final class ConfidentialKeyBackupCoordinatorTests: XCTestCase {
    private let orgId = "01950000-0000-7000-8000-0000000000a1"
    private let accountId = "01950000-0000-7000-8000-0000000000b1"
    private let membershipId = "01950000-0000-7000-8000-0000000000c1"
    private let deviceId = "01950000-0000-7000-8000-0000000000d1"
    private let vaultId = "01950000-0000-7000-8000-0000000000e1"

    private var tempDir: URL!

    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let tempDir {
            try? FileManager.default.removeItem(at: tempDir)
        }
    }

    private var enabledGate: ConfidentialRelayFeatureGate {
        ConfidentialRelayFeatureGate(
            buildChannel: .debug,
            environment: { key in
                key == ConfidentialRelayFeatureGate.environmentVariable ? "true" : nil
            }
        )
    }

    private func makeScope(
        org: String? = nil,
        account: String? = nil,
        membership: String? = nil
    ) -> ConfidentialBackupScope {
        ConfidentialBackupScope(
            organisationId: org ?? orgId,
            accountId: account ?? accountId,
            membershipId: membership ?? membershipId,
            deviceId: deviceId
        )
    }

    private func makeStore(
        authority: ConfidentialAuthorityToken,
        seedDevice: Bool = false
    ) async throws -> AtomicConfidentialVaultStore {
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: tempDir,
            authority: authority
        )
        if seedDevice {
            let req = ConfidentialDeviceCasRequest(
                expectedHostGen: 0,
                newHostGen: 1,
                expectedDeviceNativeGen: 0,
                newNativeGen: 1,
                kmve1: Data("KMVE1-existing-envelope".utf8),
                checkpoint: Data("KDV1-existing-checkpoint".utf8),
                httpRecord: Data("{\"record\":1}".utf8)
            )
            _ = try await store.compareAndSwapDeviceAsync(req)
        }
        return store
    }

    // MARK: - Test Doubles

    private final class MockRelay: ConfidentialKeyBackupRelay, @unchecked Sendable {
        private let lock = NSLock()
        var getResult: Result<ConfidentialKeyBackup, ConfidentialRelayError> = .failure(
            .httpStatus(status: 404, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
        )
        var publishResults: [Result<ConfidentialKeyBackupMetadata, ConfidentialRelayError>] = []
        var publishHandler: (@Sendable (Data, String) -> Result<ConfidentialKeyBackupMetadata, ConfidentialRelayError>)?
        var deleteResult: Result<ConfidentialDiscardedKeyBackup, ConfidentialRelayError> = .success(
            ConfidentialDiscardedKeyBackup(nextBackupEpoch: nil)
        )
        private(set) var recordedPublishKeys: [String] = []
        private(set) var recordedPublishBodies: [Data] = []
        private(set) var getCount = 0
        private(set) var deleteCount = 0

        func getKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
            let res: Result<ConfidentialKeyBackup, ConfidentialRelayError> = lock.withLock {
                getCount += 1
                return getResult
            }
            return try res.get()
        }

        func publishKeyBackup(
            organisationId: String,
            signedBody: Data,
            idempotencyKey: String
        ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
            let res: Result<ConfidentialKeyBackupMetadata, ConfidentialRelayError> = lock.withLock {
                recordedPublishKeys.append(idempotencyKey)
                recordedPublishBodies.append(signedBody)
                if !publishResults.isEmpty {
                    return publishResults.removeFirst()
                }
                if let handler = publishHandler {
                    return handler(signedBody, idempotencyKey)
                }
                return .failure(.protocolViolation)
            }
            return try res.get()
        }

        func deleteKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
            let res: Result<ConfidentialDiscardedKeyBackup, ConfidentialRelayError> = lock.withLock {
                deleteCount += 1
                return deleteResult
            }
            return try res.get()
        }
    }

    private final class MockFence: ConfidentialPriorIncarnationFence, @unchecked Sendable {
        private let lock = NSLock()
        var receipt: Result<ConfidentialPriorIncarnationFenceReceipt, ConfidentialKeyBackupError>
        var onCall: (@Sendable () -> Void)?
        private(set) var callCount = 0
        private(set) var lastDeviceId: String?
        private(set) var lastMembershipId: String?
        private(set) var lastBackupEpoch: UInt64?

        init(
            orgId: String,
            accountId: String,
            deviceId: String,
            membershipId: String,
            fenced: Bool = true
        ) {
            self.receipt = .success(ConfidentialPriorIncarnationFenceReceipt(
                organisationId: orgId,
                accountId: accountId,
                deviceId: deviceId,
                membershipId: membershipId,
                fenced: fenced
            ))
        }

        func establishPriorIncarnationFence(
            organisationId: String,
            accountId: String,
            deviceId: String,
            membershipId: String,
            backupEpoch: UInt64
        ) async throws(ConfidentialKeyBackupError) -> ConfidentialPriorIncarnationFenceReceipt {
            let (res, hook): (Result<ConfidentialPriorIncarnationFenceReceipt, ConfidentialKeyBackupError>, (@Sendable () -> Void)?) = lock.withLock {
                callCount += 1
                lastDeviceId = deviceId
                lastMembershipId = membershipId
                lastBackupEpoch = backupEpoch
                return (receipt, onCall)
            }
            hook?()
            return try res.get()
        }
    }

    private func makeFence(
        deviceId overrideDeviceId: String? = nil,
        membershipId overrideMembershipId: String? = nil,
        fenced: Bool = true
    ) -> MockFence {
        MockFence(
            orgId: orgId,
            accountId: accountId,
            deviceId: overrideDeviceId ?? deviceId,
            membershipId: overrideMembershipId ?? membershipId,
            fenced: fenced
        )
    }

    /// Real pure-Swift KVKB1 test engine backed by `KoderaDomain.Kvkb1`.
    private final class RealKvkb1TestEngine: ConfidentialKeyBackupEngine, @unchecked Sendable {
        private let lock = NSLock()
        let scope: ConfidentialBackupScope
        let plaintextArchive: Data
        let restoredIdentity: ConfidentialRestoredIdentity
        private(set) var inspectCount = 0
        private(set) var sealCount = 0
        private(set) var openCount = 0
        private(set) var finalizeCount = 0
        private(set) var lastPriorIncarnationFenced: Bool?
        private(set) var callOrder: [String] = []
        private(set) var lastObservedSecret: ConfidentialSecretBytes?

        init(
            scope: ConfidentialBackupScope,
            plaintextArchive: Data = Data("{\"vault\":\"restored-device-state\"}".utf8),
            restoredIdentity: ConfidentialRestoredIdentity? = nil
        ) {
            self.scope = scope
            self.plaintextArchive = plaintextArchive
            self.restoredIdentity = restoredIdentity ?? ConfidentialRestoredIdentity(
                organisationId: scope.organisationId,
                accountId: scope.accountId,
                deviceId: scope.deviceId ?? "01950000-0000-7000-8000-0000000000d1",
                membershipId: scope.membershipId,
                kmve1Envelope: Data("KMVE1-restored-envelope-bytes".utf8),
                deviceCheckpoint: Data("KDV1-restored-checkpoint-bytes".utf8),
                deviceHttpRecord: Data("{\"admission\":\"fenced\"}".utf8),
                hostGeneration: 1,
                nativeGeneration: 1
            )
        }

        func recordExternalEvent(_ name: String) {
            lock.withLock { callOrder.append(name) }
        }

        func inspectHeader(
            capsule: Data,
            expectedOrganisationId: String,
            expectedAccountId: String,
            expectedEpoch: UInt64?,
            source: ConfidentialBackupSource
        ) throws(ConfidentialKeyBackupError) -> ConfidentialKvkb1InspectedHeader {
            lock.withLock {
                inspectCount += 1
                callOrder.append("inspectHeader")
            }
            return try Kvkb1HeaderInspector.inspect(
                capsule: capsule,
                expectedOrganisationId: expectedOrganisationId,
                expectedAccountId: expectedAccountId,
                expectedEpoch: expectedEpoch,
                source: source
            )
        }

        func sealMobileBackup(
            secret32: ConfidentialSecretBytes,
            kdf: ConfidentialKvkb1KdfSelection,
            backupEpoch: UInt64
        ) throws(ConfidentialKeyBackupError) -> ConfidentialSealedBackup {
            lock.withLock {
                sealCount += 1
                lastObservedSecret = secret32
                callOrder.append("sealMobileBackup(\(backupEpoch))")
            }
            let materialBytes = secret32.withUnsafeBytes { Data($0) }
            let explicitSalt: Data?
            switch kdf {
            case .recoveryKey:
                explicitSalt = nil
            case let .passphrase(_, salt):
                explicitSalt = salt
            }
            let capsule: Data
            do {
                capsule = try Kvkb1.sealMobileKvkb1WithSecret(
                    plaintextArchive,
                    context: Kvkb1Context(
                        organisationId: scope.organisationId,
                        accountId: scope.accountId,
                        backupEpoch: backupEpoch
                    ),
                    kdfKind: kdf.kind.rawValue,
                    iterations: kdf.iterations,
                    secret32: materialBytes,
                    explicitSalt: explicitSalt
                )
            } catch {
                throw .from(error)
            }
            return ConfidentialSealedBackup(
                capsule: capsule,
                capsuleSha256: Kvkb1.capsuleSha256(capsule),
                backupEpoch: backupEpoch,
                kdfKind: kdf.kind,
                iterations: kdf.iterations
            )
        }

        func signPublishKeyBackup(
            capsule: Data,
            capsuleSha256Hex: String,
            backupEpoch: UInt64
        ) throws(ConfidentialKeyBackupError) -> Data {
            guard Kvkb1.capsuleSha256(capsule) == capsuleSha256Hex else {
                throw .invalidHeader
            }
            let body = "{\"backupEpoch\":\(backupEpoch),\"capsule\":\"\(capsule.base64EncodedString())\",\"deviceId\":\"\(scope.deviceId ?? "")\",\"signature\":\"AAAA\"}"
            return Data(body.utf8)
        }

        func openMobileBackup(
            capsule: Data,
            secret32: ConfidentialSecretBytes,
            expectedOrganisationId: String,
            expectedAccountId: String
        ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity {
            lock.withLock {
                openCount += 1
                lastObservedSecret = secret32
                callOrder.append("openMobileBackup")
            }
            let inspected = try Kvkb1HeaderInspector.inspect(
                capsule: capsule,
                expectedOrganisationId: expectedOrganisationId,
                expectedAccountId: expectedAccountId,
                expectedEpoch: nil,
                source: .file
            )
            let materialBytes = secret32.withUnsafeBytes { Data($0) }
            do {
                _ = try Kvkb1.openKvkb1WithSecret(
                    capsule,
                    context: Kvkb1Context(
                        organisationId: expectedOrganisationId,
                        accountId: expectedAccountId,
                        backupEpoch: inspected.backupEpoch
                    ),
                    secret32: materialBytes,
                    maxCapsuleBytes: Kvkb1.maxFileCapsuleBytes
                )
            } catch {
                throw .from(error)
            }
            return restoredIdentity
        }

        func finalizeFencedRestore(
            _ restored: ConfidentialRestoredIdentity,
            priorIncarnationFenced: Bool
        ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity {
            lock.withLock {
                finalizeCount += 1
                lastPriorIncarnationFenced = priorIncarnationFenced
                callOrder.append("finalizeFencedRestore")
            }
            guard priorIncarnationFenced else { throw .restoreRequired }
            return restored
        }
    }

    // MARK: - 1. Pre-PBKDF2 Header Validation

    func testPbkdf2NeverRunsWhenHeaderInspectionFails() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let pbkdf2Calls = ManagedAtomicCounter()
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                pbkdf2Calls.increment()
                return try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
            },
            staleOwnerTombstonePresent: { false }
        )

        // Valid passphrase capsule for a DIFFERENT organisation.
        let otherOrg = "01950000-0000-7000-8000-0000000000ff"
        let wrongOrgCapsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("secret".utf8),
            context: Kvkb1Context(organisationId: otherOrg, accountId: accountId, backupEpoch: 1),
            kdfKind: "passphrase",
            iterations: 600_000,
            secret32: Data(repeating: 0x11, count: 32),
            explicitSalt: Data(repeating: 0x22, count: 16)
        )
        // Corrupt magic capsule.
        var badMagic = wrongOrgCapsule
        badMagic[0] = UInt8(ascii: "Z")
        // Recovery-key capsule supplied with passphrase input -> KDF kind mismatch.
        let recoveryCapsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("secret".utf8),
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 1),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: Data(repeating: 0x11, count: 32)
        )

        let cases: [(Data, UInt64?, ConfidentialKeyBackupError)] = [
            (Data("too-short".utf8), nil, .capsuleBounds),
            (badMagic, nil, .invalidMagic),
            (wrongOrgCapsule, nil, .organisationMismatch),
            (recoveryCapsule, nil, .kdfKindMismatch(expected: .recoveryKey, supplied: .passphrase)),
            (recoveryCapsule, 99, .backupEpochMismatch),
        ]

        for (capsule, expectedEpoch, expectedError) in cases {
            do {
                _ = try await coordinator.restoreBackup(
                    capsule: capsule,
                    source: .relay,
                    secretInput: .passphrase("ValidPassphrase1234"),
                    expectedEpoch: expectedEpoch
                )
                XCTFail("Expected \(expectedError)")
            } catch {
                XCTAssertEqual(error, expectedError)
            }
        }

        XCTAssertEqual(pbkdf2Calls.value, 0, "Host PBKDF2 MUST NOT run when header inspection fails")
        XCTAssertEqual(fence.callCount, 0, "Fence MUST NOT run when header inspection fails")
        XCTAssertEqual(engine.openCount, 0)
        XCTAssertEqual(engine.finalizeCount, 0)
    }

    // MARK: - 2. G-05 ConfidentialPbkdf2 Parity & Secret Zeroization

    func testConfidentialPbkdf2ParityAndOrderStrictlyAfterInspectHeader() async throws {
        let authority = ConfidentialAuthorityToken()
        let sealStore = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let sealEngine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let sealCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: sealStore,
            authority: authority,
            relay: relay,
            engine: sealEngine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        let passphrase = "CorrectHorseBatteryStaple!42"
        let prepared = try await sealCoordinator.sealWithPassphrase(passphrase, iterations: 600_000)

        // Verify direct cross-compatibility with KoderaDomain.Kvkb1.openKvkb1WithPassphrase!
        let openedViaDomain = try Kvkb1.openKvkb1WithPassphrase(
            prepared.sealed.capsule,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 1),
            passphrase: passphrase
        )
        XCTAssertEqual(openedViaDomain, sealEngine.plaintextArchive)

        // Restore into a fresh empty vault, verifying strict call order: inspectHeader -> PBKDF2 -> restoreMobileBackup.
        let restoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-restore-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: restoreDir) }
        try FileManager.default.createDirectory(at: restoreDir, withIntermediateDirectories: true)
        let restoreStore = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: restoreDir,
            authority: authority
        )
        let restoreEngine = RealKvkb1TestEngine(scope: scope)
        fence.onCall = { restoreEngine.recordExternalEvent("fence") }
        let pbkdf2Calls = ManagedAtomicCounter()
        let restoreCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: restoreStore,
            authority: authority,
            relay: relay,
            engine: restoreEngine,
            fence: fence,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                pbkdf2Calls.increment()
                restoreEngine.recordExternalEvent("pbkdf2")
                let secret = try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
                XCTAssertEqual(secret.description, "[redacted]")
                return secret
            },
            staleOwnerTombstonePresent: { false }
        )

        let ack = try await restoreCoordinator.restoreBackup(
            capsule: prepared.sealed.capsule,
            source: .relay,
            secretInput: .passphrase(passphrase),
            expectedEpoch: 1,
            sourceDeviceId: deviceId
        )
        XCTAssertEqual(ack.hostGen, 1)
        XCTAssertEqual(ack.nativeGen, 1)
        XCTAssertEqual(pbkdf2Calls.value, 1)
        XCTAssertEqual(
            restoreEngine.callOrder,
            ["inspectHeader", "pbkdf2", "openMobileBackup", "fence", "finalizeFencedRestore"]
        )
        XCTAssertEqual(restoreEngine.lastPriorIncarnationFenced, true)

        let persisted = try await restoreStore.loadSnapshotAsync()
        XCTAssertEqual(persisted.device?.kmve1, restoreEngine.restoredIdentity.kmve1Envelope)
        XCTAssertEqual(persisted.device?.checkpoint, restoreEngine.restoredIdentity.deviceCheckpoint)
        XCTAssertEqual(persisted.device?.httpRecord, restoreEngine.restoredIdentity.deviceHttpRecord)
    }

    // MARK: - 3. Single Idempotency-Key per Sealed Capsule

    func testSingleIdempotencyKeyReplayedOnRetryAndRotatedOnNewCapsule() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let key1 = "01950000-0000-7000-8000-000000000111"
        let key2 = "01950000-0000-7000-8000-000000000222"
        let keyQueue = ManagedStringQueue([key1, key2])

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            generateIdempotencyKey: { keyQueue.next() },
            staleOwnerTombstonePresent: { false }
        )

        let prepared1 = try await coordinator.sealWithRecoveryKey()
        XCTAssertEqual(prepared1.idempotencyKey, key1)
        XCTAssertNotNil(prepared1.formattedRecoveryKey)

        // First publish fails with transient 503; retry succeeds and MUST reuse key1!
        let meta1 = ConfidentialKeyBackupMetadata(
            backupEpoch: 1,
            kdfKind: "recovery-key",
            iterations: 0,
            capsuleSha256: prepared1.sealed.capsuleSha256,
            sourceDeviceId: deviceId,
            publishedAt: "2026-12-17T17:00:00Z"
        )
        relay.publishResults = [
            .failure(.httpStatus(status: 503, retryAfterSeconds: 5, nextVerificationRevision: nil, nextBackupEpoch: nil)),
            .success(meta1),
        ]

        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected transient serviceUnavailable")
        } catch {
            XCTAssertEqual(error, .serviceUnavailable(retryAfterSeconds: 5))
        }
        // Pending capsule is retained with the SAME key1.
        let pendingAfterTransient = await coordinator.pendingIdempotencyKey
        XCTAssertEqual(pendingAfterTransient, key1)

        let published1 = try await coordinator.publishPendingBackup()
        XCTAssertEqual(published1.backupEpoch, 1)
        XCTAssertEqual(relay.recordedPublishKeys, [key1, key1])

        // Next sealed capsule MUST rotate to key2 and epoch 2.
        let prepared2 = try await coordinator.sealWithRecoveryKey()
        XCTAssertEqual(prepared2.idempotencyKey, key2)
        XCTAssertEqual(prepared2.sealed.backupEpoch, 2)
    }

    // MARK: - 4. 409 X-Kodera-Next-Backup-Epoch Discard & Clean Re-seal

    func testConflict409DiscardsStaleCapsuleAdvancesEpochAndResealsCleanly() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let key1 = "01950000-0000-7000-8000-000000000301"
        let key2 = "01950000-0000-7000-8000-000000000302"
        let keyQueue = ManagedStringQueue([key1, key2])

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            generateIdempotencyKey: { keyQueue.next() },
            staleOwnerTombstonePresent: { false }
        )

        let prepared = try await coordinator.sealWithRecoveryKey()
        let rawKey = try Kvkb1.parseRecoveryKey(try XCTUnwrap(prepared.formattedRecoveryKey))
        let resealSecret = ConfidentialResealSecret.recoveryKey(try ConfidentialSecretBytes(rawKey))

        let conflictProblem = ConfidentialProblem(
            type: ConfidentialProblemType.conflict,
            status: 409,
            title: "Conflict",
            nextBackupEpoch: 7
        )
        let devId = deviceId
        relay.publishResults = [.failure(.problem(conflictProblem))]
        relay.publishHandler = { body, _ in
            guard let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
                  let capB64 = json["capsule"] as? String,
                  let capBytes = Data(base64Encoded: capB64),
                  let epoch = (json["backupEpoch"] as? NSNumber)?.uint64Value else {
                return .failure(.protocolViolation)
            }
            return .success(ConfidentialKeyBackupMetadata(
                backupEpoch: epoch,
                kdfKind: "recovery-key",
                iterations: 0,
                capsuleSha256: Kvkb1.capsuleSha256(capBytes),
                sourceDeviceId: devId,
                publishedAt: "2026-12-17T17:05:00Z"
            ))
        }

        let meta = try await coordinator.publishPendingBackup(resealSecret: resealSecret)
        XCTAssertEqual(meta.backupEpoch, 7)
        let currentEpoch = await coordinator.backupEpoch
        XCTAssertEqual(currentEpoch, 8)
        XCTAssertEqual(relay.recordedPublishKeys, [key1, key2])
        XCTAssertEqual(engine.sealCount, 2)
        XCTAssertNotEqual(relay.recordedPublishBodies[0], relay.recordedPublishBodies[1])
    }

    func testConflict409WithoutResealSecretDiscardsPendingAndRejectsOverflowEpoch() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        _ = try await coordinator.sealWithRecoveryKey()
        relay.publishResults = [
            .failure(.httpStatus(status: 409, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: 5))
        ]
        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected conflict(5)")
        } catch {
            XCTAssertEqual(error, .conflict(nextBackupEpoch: 5))
        }
        let pending = await coordinator.pendingIdempotencyKey
        XCTAssertNil(pending, "Stale sealed capsule MUST be discarded on 409")
        let advancedEpoch = await coordinator.backupEpoch
        XCTAssertEqual(advancedEpoch, 5)

        // Overflow nextBackupEpoch > UInt32.max must fail closed with .invalidEpoch.
        _ = try await coordinator.sealWithRecoveryKey()
        relay.publishResults = [
            .failure(.httpStatus(
                status: 409,
                retryAfterSeconds: nil,
                nextVerificationRevision: nil,
                nextBackupEpoch: UInt64(UInt32.max) + 1
            ))
        ]
        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected invalidEpoch")
        } catch {
            XCTAssertEqual(error, .invalidEpoch)
        }
    }

    // MARK: - 5. DELETE Preserves Monotonic Epoch

    func testDeleteServerBackupPreservesMonotonicEpoch() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            initialBackupEpoch: 4,
            staleOwnerTombstonePresent: { false }
        )

        relay.deleteResult = .success(ConfidentialDiscardedKeyBackup(nextBackupEpoch: 9))
        let discarded = try await coordinator.deleteServerBackup()
        XCTAssertEqual(discarded.nextBackupEpoch, 9)
        let epochAfterDelete = await coordinator.backupEpoch
        XCTAssertEqual(epochAfterDelete, 9)

        // Subsequent delete with lower or nil header must NEVER regress backupEpoch.
        relay.deleteResult = .success(ConfidentialDiscardedKeyBackup(nextBackupEpoch: 2))
        _ = try await coordinator.deleteServerBackup()
        let epochAfterSecondDelete = await coordinator.backupEpoch
        XCTAssertEqual(epochAfterSecondDelete, 9)
    }

    // MARK: - 6. DEC-4 Fenced Restore Refusals & Atomic Commit

    func testFencedRestoreRefusesWhenLocalVaultAlreadyExists() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()
        let pbkdf2Calls = ManagedAtomicCounter()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                pbkdf2Calls.increment()
                return try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
            },
            staleOwnerTombstonePresent: { false }
        )

        let key = Data(repeating: 0x44, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("payload".utf8),
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 1),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        do {
            _ = try await coordinator.restoreBackup(
                capsule: capsule,
                source: .relay,
                secretInput: .recoveryKey(formatted)
            )
            XCTFail("Expected vaultAlreadyExists")
        } catch {
            XCTAssertEqual(error, .vaultAlreadyExists)
        }
        XCTAssertEqual(engine.inspectCount, 0)
        XCTAssertEqual(fence.callCount, 0)
        XCTAssertEqual(pbkdf2Calls.value, 0)
        XCTAssertEqual(engine.openCount, 0)
        XCTAssertEqual(engine.finalizeCount, 0)
    }

    func testFencedRestoreRefusesWhenStaleOwnerTombstoneExists() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { true }
        )

        do {
            _ = try await coordinator.restoreBackup(
                capsule: Data(repeating: 0, count: 64),
                source: .relay,
                secretInput: .passphrase("ValidPassphrase1234")
            )
            XCTFail("Expected staleOwnerTombstone")
        } catch {
            XCTAssertEqual(error, .staleOwnerTombstone)
        }
        XCTAssertEqual(engine.inspectCount, 0)
        XCTAssertEqual(fence.callCount, 0)
    }

    func testFencedRestoreFailsClosedWithRestoreRequiredWhenFenceReturnsFalse() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence(fenced: false)
        let pbkdf2Calls = ManagedAtomicCounter()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                pbkdf2Calls.increment()
                return try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
            },
            staleOwnerTombstonePresent: { false }
        )

        let key = Data(repeating: 0x55, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("payload".utf8),
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 2),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        do {
            _ = try await coordinator.restoreBackup(
                capsule: capsule,
                source: .relay,
                secretInput: .recoveryKey(formatted),
                expectedEpoch: 2,
                sourceDeviceId: deviceId
            )
            XCTFail("Expected restoreRequired when prior incarnation fence is false")
        } catch {
            XCTAssertEqual(error, .restoreRequired)
        }

        XCTAssertEqual(fence.callCount, 1)
        XCTAssertEqual(pbkdf2Calls.value, 0)
        XCTAssertEqual(engine.openCount, 1)
        XCTAssertEqual(engine.finalizeCount, 0)
        let snapshot = try await store.loadSnapshotAsync()
        XCTAssertNil(snapshot.device, "Zero vault writes when fence cannot be established")
    }

    func testFencedRestoreWrongSecretReturnsAuthenticationFailedAndWritesNothing() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        let rightKey = Data(repeating: 0x66, count: 32)
        let wrongKey = Data(repeating: 0x77, count: 32)
        let wrongFormatted = try Kvkb1.formatRecoveryKey(wrongKey)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("payload".utf8),
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 3),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: rightKey
        )

        do {
            _ = try await coordinator.restoreBackup(
                capsule: capsule,
                source: .relay,
                secretInput: .recoveryKey(wrongFormatted),
                expectedEpoch: 3
            )
            XCTFail("Expected authenticationFailed")
        } catch {
            XCTAssertEqual(error, .authenticationFailed)
        }
        XCTAssertEqual(fence.callCount, 0, "Wrong secret MUST NOT call DEC-4 fence or retire prior device")
        XCTAssertEqual(engine.finalizeCount, 0)
        let snapshot = try await store.loadSnapshotAsync()
        XCTAssertNil(snapshot.device, "Wrong secret must not write anything to the vault")
    }

    func testFencedRestoreFromServerPersistsAtomicallyToVaultStore() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let key = Data(repeating: 0x88, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            engine.plaintextArchive,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 4),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )
        relay.getResult = .success(ConfidentialKeyBackup(
            metadata: ConfidentialKeyBackupMetadata(
                backupEpoch: 4,
                kdfKind: "recovery-key",
                iterations: 0,
                capsuleSha256: Kvkb1.capsuleSha256(capsule),
                sourceDeviceId: deviceId,
                publishedAt: "2026-12-17T17:10:00Z"
            ),
            capsule: capsule
        ))

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        let ack = try await coordinator.restoreFromServer(secretInput: .recoveryKey(formatted))
        XCTAssertEqual(ack.hostGen, 1)
        XCTAssertEqual(ack.nativeGen, 1)
        XCTAssertEqual(fence.callCount, 1)
        XCTAssertEqual(fence.lastDeviceId, deviceId)
        XCTAssertEqual(fence.lastMembershipId, membershipId)
        XCTAssertEqual(fence.lastBackupEpoch, 4)
        let nextEpoch = await coordinator.backupEpoch
        XCTAssertEqual(nextEpoch, 5)

        let persisted = try await store.loadSnapshotAsync()
        XCTAssertEqual(persisted.device?.kmve1, engine.restoredIdentity.kmve1Envelope)
        XCTAssertEqual(persisted.device?.checkpoint, engine.restoredIdentity.deviceCheckpoint)
        XCTAssertEqual(persisted.device?.httpRecord, engine.restoredIdentity.deviceHttpRecord)
    }

    // MARK: - 7. Release Gate Fail-Closed

    func testReleaseGateFailsClosedForAllBackupAndRestoreOperations() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()
        let pbkdf2Calls = ManagedAtomicCounter()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: .disabled,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                pbkdf2Calls.increment()
                return try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
            }
        )

        let gateEnabled = coordinator.featureGate.isEnabled
        XCTAssertFalse(gateEnabled)

        do {
            _ = try await coordinator.fetchServerBackup()
            XCTFail("Expected relayDisabled")
        } catch { XCTAssertEqual(error, .relayDisabled) }

        do {
            _ = try await coordinator.sealWithRecoveryKey()
            XCTFail("Expected relayDisabled")
        } catch { XCTAssertEqual(error, .relayDisabled) }

        do {
            _ = try await coordinator.sealWithPassphrase("ValidPassphrase1234")
            XCTFail("Expected relayDisabled")
        } catch { XCTAssertEqual(error, .relayDisabled) }

        do {
            _ = try await coordinator.deleteServerBackup()
            XCTFail("Expected relayDisabled")
        } catch { XCTAssertEqual(error, .relayDisabled) }

        do {
            _ = try await coordinator.restoreFromServer(secretInput: .passphrase("ValidPassphrase1234"))
            XCTFail("Expected relayDisabled")
        } catch { XCTAssertEqual(error, .relayDisabled) }

        XCTAssertEqual(relay.getCount, 0)
        XCTAssertEqual(relay.deleteCount, 0)
        XCTAssertEqual(engine.inspectCount, 0)
        XCTAssertEqual(fence.callCount, 0)
        XCTAssertEqual(pbkdf2Calls.value, 0)
    }

    // MARK: - 8. r2 Review Regression Tests

    func testFencedRestoreFailsClosedWhenFencedDeviceOrMembershipDoesNotMatchRestoredIdentity() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let otherDeviceId = "01950000-0000-7000-8000-0000000000dd"
        let mismatchedDeviceFence = makeFence(deviceId: otherDeviceId)

        let key = Data(repeating: 0x91, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            engine.plaintextArchive,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 2),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: mismatchedDeviceFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        do {
            _ = try await coordinator.restoreBackup(
                capsule: capsule,
                source: .file,
                secretInput: .recoveryKey(formatted)
            )
            XCTFail("Expected restoreRequired when fenced deviceId != restored.deviceId")
        } catch {
            XCTAssertEqual(error, .restoreRequired)
        }
        let snapshotAfterDeviceMismatch = try await store.loadSnapshotAsync()
        XCTAssertNil(snapshotAfterDeviceMismatch.device, "Zero vault writes when fenced deviceId mismatches")

        let otherMembershipId = "01950000-0000-7000-8000-0000000000cc"
        let mismatchedMembershipFence = makeFence(deviceId: deviceId, membershipId: otherMembershipId)
        let coordinator2 = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: mismatchedMembershipFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        do {
            _ = try await coordinator2.restoreBackup(
                capsule: capsule,
                source: .file,
                secretInput: .recoveryKey(formatted)
            )
            XCTFail("Expected restoreRequired when fenced membershipId mismatches scope")
        } catch {
            XCTAssertEqual(error, .restoreRequired)
        }
        let snapshotAfterMembershipMismatch = try await store.loadSnapshotAsync()
        XCTAssertNil(snapshotAfterMembershipMismatch.device)
    }

    func testFencedRestorePreservesHostAndNativeGenerationVerbatimOnDisk() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let restored = ConfidentialRestoredIdentity(
            organisationId: orgId,
            accountId: accountId,
            deviceId: deviceId,
            membershipId: membershipId,
            kmve1Envelope: Data("KMVE1-gen7-envelope".utf8),
            deviceCheckpoint: Data("KDV1-gen5-checkpoint".utf8),
            deviceHttpRecord: Data("{\"hostGen\":7}".utf8),
            hostGeneration: 7,
            nativeGeneration: 5
        )
        let engine = RealKvkb1TestEngine(scope: scope, restoredIdentity: restored)
        let fence = makeFence(deviceId: deviceId, membershipId: membershipId)

        let key = Data(repeating: 0x92, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            engine.plaintextArchive,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 6),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let ack = try await coordinator.restoreBackup(
            capsule: capsule,
            source: .relay,
            secretInput: .recoveryKey(formatted),
            expectedEpoch: 6,
            sourceDeviceId: deviceId
        )
        XCTAssertEqual(ack.hostGen, 7)
        XCTAssertEqual(ack.nativeGen, 5)

        let reloaded = try await store.loadSnapshotAsync()
        XCTAssertEqual(reloaded.device?.newHostGen, 7)
        XCTAssertEqual(reloaded.device?.newNativeGen, 5)
        XCTAssertEqual(reloaded.device?.kmve1, restored.kmve1Envelope)
        XCTAssertEqual(reloaded.device?.checkpoint, restored.deviceCheckpoint)
        XCTAssertEqual(reloaded.device?.httpRecord, restored.deviceHttpRecord)
    }

    func testConfidentialSecretBytesZeroizeDeterministicallyOnDirectCallAndCoordinatorExit() async throws {
        let direct = try ConfidentialSecretBytes(Data((1...32).map { UInt8($0) }))
        XCTAssertEqual(direct.withUnsafeBytes { Data($0) }, Data((1...32).map { UInt8($0) }))
        direct.zeroize()
        XCTAssertEqual(direct.withUnsafeBytes { Data($0) }, Data(repeating: 0, count: 32))
        direct.zeroize()
        XCTAssertEqual(direct.withUnsafeBytes { Data($0) }, Data(repeating: 0, count: 32))

        let authority = ConfidentialAuthorityToken()
        let sealStore = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let sealEngine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let sealCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: sealStore,
            authority: authority,
            relay: relay,
            engine: sealEngine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let prepared = try await sealCoordinator.sealWithPassphrase("ZeroizePassphrase!12", iterations: 600_000)
        let sealedSecret = try XCTUnwrap(sealEngine.lastObservedSecret)
        XCTAssertEqual(
            sealedSecret.withUnsafeBytes { Data($0) },
            Data(repeating: 0, count: 32),
            "Secret bytes MUST be deterministically zeroized before sealWithPassphrase returns"
        )

        let restoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-zeroize-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: restoreDir) }
        try FileManager.default.createDirectory(at: restoreDir, withIntermediateDirectories: true)
        let restoreStore = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: restoreDir,
            authority: authority
        )
        let restoreEngine = RealKvkb1TestEngine(scope: scope)
        let restoreCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: restoreStore,
            authority: authority,
            relay: relay,
            engine: restoreEngine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        _ = try await restoreCoordinator.restoreBackup(
            capsule: prepared.sealed.capsule,
            source: .relay,
            secretInput: .passphrase("ZeroizePassphrase!12")
        )
        let restoredSecret = try XCTUnwrap(restoreEngine.lastObservedSecret)
        XCTAssertEqual(
            restoredSecret.withUnsafeBytes { Data($0) },
            Data(repeating: 0, count: 32),
            "Secret bytes MUST be deterministically zeroized before restoreBackup returns"
        )
    }

    func testPublishRejectsNoPendingBackupAndMismatchedReceiptDigestOrEpoch() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected noPendingBackup")
        } catch {
            XCTAssertEqual(error, .noPendingBackup)
        }

        let prepared = try await coordinator.sealWithRecoveryKey()

        relay.publishResults = [.success(ConfidentialKeyBackupMetadata(
            backupEpoch: 1,
            kdfKind: "recovery-key",
            iterations: 0,
            capsuleSha256: String(repeating: "f", count: 64),
            sourceDeviceId: deviceId,
            publishedAt: "2026-12-17T17:15:00Z"
        ))]
        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected protocolViolation on digest mismatch")
        } catch {
            XCTAssertEqual(error, .protocolViolation)
        }
        let epochAfterBadDigest = await coordinator.backupEpoch
        let metaAfterBadDigest = await coordinator.lastPublishedMetadata
        XCTAssertEqual(epochAfterBadDigest, 1)
        XCTAssertNil(metaAfterBadDigest)

        relay.publishResults = [.success(ConfidentialKeyBackupMetadata(
            backupEpoch: 99,
            kdfKind: "recovery-key",
            iterations: 0,
            capsuleSha256: prepared.sealed.capsuleSha256,
            sourceDeviceId: deviceId,
            publishedAt: "2026-12-17T17:15:00Z"
        ))]
        do {
            _ = try await coordinator.publishPendingBackup()
            XCTFail("Expected protocolViolation on epoch mismatch")
        } catch {
            XCTAssertEqual(error, .protocolViolation)
        }
        let epochAfterBadEpoch = await coordinator.backupEpoch
        XCTAssertEqual(epochAfterBadEpoch, 1)
    }

    func testRestoreAcceptsWebSealedCapsuleAboveUInt32MaxWhileSealingRefusesOverflow() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let webEpoch = Kvkb1.maxMobileBackupEpoch + 100
        let key = Data(repeating: 0x95, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let webCapsule = try Kvkb1.seal(
            engine.plaintextArchive,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: webEpoch),
            secret: key,
            kind: "recovery-key",
            iterations: 0,
            salt: Data(0..<16),
            iv: Data(16..<28)
        )

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        let ack = try await coordinator.restoreBackup(
            capsule: webCapsule,
            source: .relay,
            secretInput: .recoveryKey(formatted),
            expectedEpoch: webEpoch,
            sourceDeviceId: deviceId
        )
        XCTAssertEqual(ack.hostGen, 1)

        do {
            _ = try await coordinator.sealWithRecoveryKey()
            XCTFail("Expected invalidEpoch when sealing above UInt32.max")
        } catch {
            XCTAssertEqual(error, .invalidEpoch)
        }
    }

    // MARK: - 9. r3 Security & Concurrency Regression Tests

    func testWrongPassphraseNeverCallsFenceAndWritesZeroVaultRecords() async throws {
        let authority = ConfidentialAuthorityToken()
        let sealStore = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let sealEngine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let sealCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: sealStore,
            authority: authority,
            relay: relay,
            engine: sealEngine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let prepared = try await sealCoordinator.sealWithPassphrase("RightPassphrase!123", iterations: 600_000)

        let restoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-wrong-pass-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: restoreDir) }
        try FileManager.default.createDirectory(at: restoreDir, withIntermediateDirectories: true)
        let restoreStore = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: restoreDir,
            authority: authority
        )
        let restoreEngine = RealKvkb1TestEngine(scope: scope)
        let restoreFence = makeFence()
        let restoreCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: restoreStore,
            authority: authority,
            relay: relay,
            engine: restoreEngine,
            fence: restoreFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )

        do {
            _ = try await restoreCoordinator.restoreBackup(
                capsule: prepared.sealed.capsule,
                source: .relay,
                secretInput: .passphrase("WrongPassphrase!123")
            )
            XCTFail("Expected authenticationFailed")
        } catch {
            XCTAssertEqual(error, .authenticationFailed)
        }
        XCTAssertEqual(restoreFence.callCount, 0, "Wrong passphrase MUST NEVER trigger prior-incarnation fencing")
        XCTAssertEqual(restoreEngine.finalizeCount, 0)
        let snapshot = try await restoreStore.loadSnapshotAsync()
        XCTAssertNil(snapshot.device)
    }

    func testFileRestoreEnforcesScopedDeviceAndNonEmptyMembershipAndPassesAuthenticatedIdentityToFence() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let key = Data(repeating: 0x3a, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            Data("{\"vault\":\"file-restore\"}".utf8),
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 2),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        // 1. Empty/non-canonical membershipId on opened identity fails closed with 0 fence calls.
        let badMembershipIdentity = ConfidentialRestoredIdentity(
            organisationId: orgId,
            accountId: accountId,
            deviceId: deviceId,
            membershipId: "",
            kmve1Envelope: Data("KMVE1-bad".utf8),
            deviceCheckpoint: Data("KDV1-bad".utf8),
            deviceHttpRecord: Data("{\"ok\":1}".utf8),
            hostGeneration: 1,
            nativeGeneration: 1
        )
        let badMembershipFence = makeFence()
        let badMembershipCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope, restoredIdentity: badMembershipIdentity),
            fence: badMembershipFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        do {
            _ = try await badMembershipCoordinator.restoreBackup(
                capsule: capsule,
                source: .file,
                secretInput: .recoveryKey(formatted)
            )
            XCTFail("Expected restoreRequired for empty membershipId")
        } catch {
            XCTAssertEqual(error, .restoreRequired)
        }
        XCTAssertEqual(badMembershipFence.callCount, 0)

        // 2. Mismatched deviceId against scope.deviceId on file restore fails closed with 0 fence calls.
        let otherDevice = "01950000-0000-7000-8000-0000000000ee"
        let mismatchedDeviceIdentity = ConfidentialRestoredIdentity(
            organisationId: orgId,
            accountId: accountId,
            deviceId: otherDevice,
            membershipId: membershipId,
            kmve1Envelope: Data("KMVE1-other".utf8),
            deviceCheckpoint: Data("KDV1-other".utf8),
            deviceHttpRecord: Data("{\"ok\":1}".utf8),
            hostGeneration: 1,
            nativeGeneration: 1
        )
        let mismatchedScopeFence = makeFence(deviceId: otherDevice)
        let mismatchedScopeCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope, restoredIdentity: mismatchedDeviceIdentity),
            fence: mismatchedScopeFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        do {
            _ = try await mismatchedScopeCoordinator.restoreBackup(
                capsule: capsule,
                source: .file,
                secretInput: .recoveryKey(formatted)
            )
            XCTFail("Expected restoreRequired when opened.deviceId != scope.deviceId")
        } catch {
            XCTAssertEqual(error, .restoreRequired)
        }
        XCTAssertEqual(mismatchedScopeFence.callCount, 0)

        // 3. Valid file restore with sourceDeviceId: nil passes authenticated deviceId & membershipId to fence!
        let validFence = makeFence(deviceId: deviceId, membershipId: membershipId)
        let validCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope),
            fence: validFence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let ack = try await validCoordinator.restoreBackup(
            capsule: capsule,
            source: .file,
            secretInput: .recoveryKey(formatted),
            sourceDeviceId: nil
        )
        XCTAssertEqual(ack.hostGen, 1)
        XCTAssertEqual(validFence.callCount, 1)
        XCTAssertEqual(validFence.lastDeviceId, deviceId)
        XCTAssertEqual(validFence.lastMembershipId, membershipId)
    }

    func testConfidentialSecretBytesConcurrentWithUnsafeBytesAndZeroizeIsThreadSafe() async throws {
        let original = Data((1...32).map { UInt8($0) })
        let zeroes = Data(repeating: 0, count: 32)
        let secret = try ConfidentialSecretBytes(original)

        await withTaskGroup(of: Bool.self) { group in
            for _ in 0..<8 {
                group.addTask {
                    for _ in 0..<250 {
                        let observed = secret.withUnsafeBytes { Data($0) }
                        if observed != original && observed != zeroes {
                            return false
                        }
                    }
                    return true
                }
            }
            group.addTask {
                secret.zeroize()
                return true
            }
            for await clean in group {
                XCTAssertTrue(clean, "Observed torn read during concurrent withUnsafeBytes + zeroize")
            }
        }
        XCTAssertEqual(secret.withUnsafeBytes { Data($0) }, zeroes)
    }

    func testPublishPendingBackupReentrancyGuardNeverClobbersNewerPendingCapsule() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = SuspendedPublishRelay(deviceId: deviceId)
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let keyA = "01950000-0000-7000-8000-000000000601"
        let keyB = "01950000-0000-7000-8000-000000000602"
        let keyQueue = ManagedStringQueue([keyA, keyB])

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            generateIdempotencyKey: { keyQueue.next() },
            staleOwnerTombstonePresent: { false }
        )

        // Seal A, start publish A (suspends on relay barrier).
        let preparedA = try await coordinator.sealWithRecoveryKey()
        XCTAssertEqual(preparedA.idempotencyKey, keyA)

        let publishATask = Task {
            try await coordinator.publishPendingBackup()
        }
        await relay.waitUntilEntered()

        // While publish A is suspended, seal newer backup B!
        let preparedB = try await coordinator.sealWithRecoveryKey()
        XCTAssertEqual(preparedB.idempotencyKey, keyB)

        // Resume publish A with success: MUST NOT clobber newer pending backup B!
        await relay.resumeWithSuccess()
        let metaA = try await publishATask.value
        XCTAssertEqual(metaA.capsuleSha256, preparedA.sealed.capsuleSha256)

        let pendingAfterA = await coordinator.pendingIdempotencyKey
        let sealedAfterA = await coordinator.pendingSealedBackup
        XCTAssertEqual(pendingAfterA, keyB, "In-flight publish A MUST NOT clear newer pending backup B")
        XCTAssertEqual(sealedAfterA?.capsuleSha256, preparedB.sealed.capsuleSha256)
    }

    func testPassphraseBackupSealedByCoordinatorOpensByteCompatiblyWithDomainKvkb1() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: true)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope, plaintextArchive: Data("cross-path-utf8-archive".utf8))
        let fence = makeFence()

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let passphrase = "Éléonore-passphrase-🔑"
        let prepared = try await coordinator.sealWithPassphrase(passphrase, iterations: 600_000)

        let opened = try Kvkb1.openKvkb1WithPassphrase(
            prepared.sealed.capsule,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 1),
            passphrase: passphrase,
            expectedCapsuleSha256: prepared.sealed.capsuleSha256
        )
        XCTAssertEqual(opened, Data("cross-path-utf8-archive".utf8))
    }

    func testFailClosedTombstoneDefaultValidateRestoredDeviceHttp401AndEmptyCustomMirrors() async throws {
        // 1. Default staleOwnerTombstonePresent fails closed (.staleOwnerTombstone) when omitted.
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let defaultCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate
        )
        do {
            _ = try await defaultCoordinator.restoreBackup(
                capsule: Data(repeating: 0, count: 64),
                source: .relay,
                secretInput: .passphrase("ValidPassphrase1234")
            )
            XCTFail("Expected fail-closed staleOwnerTombstone by default")
        } catch {
            XCTAssertEqual(error, .staleOwnerTombstone)
        }

        // 2. AtomicConfidentialVaultStore.restoreDeviceAsync enforces KDV1 checkpoint & nativeGeneration >= 1.
        do {
            _ = try await store.restoreDeviceAsync(ConfidentialDeviceCasRequest(
                expectedHostGen: 0,
                newHostGen: 3,
                expectedDeviceNativeGen: 0,
                newNativeGen: 1,
                kmve1: Data("KMVE1-valid".utf8),
                checkpoint: Data("NOT-KDV1-checkpoint".utf8),
                httpRecord: Data("{\"ok\":1}".utf8)
            ))
            XCTFail("Expected invalidInput for non-KDV1 device checkpoint")
        } catch let error as ConfidentialVaultError {
            XCTAssertEqual(error, .invalidInput)
        }
        do {
            _ = try await store.restoreDeviceAsync(ConfidentialDeviceCasRequest(
                expectedHostGen: 0,
                newHostGen: 3,
                expectedDeviceNativeGen: 0,
                newNativeGen: 0,
                kmve1: Data("KMVE1-valid".utf8),
                checkpoint: Data("KDV1-valid-checkpoint".utf8),
                httpRecord: Data("{\"ok\":1}".utf8)
            ))
            XCTFail("Expected invalidInput for nativeGeneration == 0")
        } catch let error as ConfidentialVaultError {
            XCTAssertEqual(error, .invalidInput)
        }

        // 3. HTTP 401 maps to .signedOut.
        XCTAssertEqual(
            ConfidentialKeyBackupError.from(.httpStatus(
                status: 401,
                retryAfterSeconds: nil,
                nextVerificationRevision: nil,
                nextBackupEpoch: nil
            )),
            .signedOut
        )
        XCTAssertEqual(
            ConfidentialKeyBackupError.from(.problem(ConfidentialProblem(
                type: ConfidentialProblemType.forbidden,
                status: 401
            ))),
            .signedOut
        )

        // 4. Empty customMirror hides secret fields from reflection on all 4 types.
        let secretInput = ConfidentialRestoreSecretInput.passphrase("ReflectTest123")
        XCTAssertTrue(Mirror(reflecting: secretInput).children.isEmpty)
        let reseal = ConfidentialResealSecret.passphrase("ReflectTest123", iterations: 600_000)
        XCTAssertTrue(Mirror(reflecting: reseal).children.isEmpty)
        let sealed = ConfidentialSealedBackup(
            capsule: Data(repeating: 0, count: 64),
            capsuleSha256: String(repeating: "a", count: 64),
            backupEpoch: 1,
            kdfKind: .recoveryKey,
            iterations: 0
        )
        let prepared = ConfidentialPreparedBackup(sealed: sealed, idempotencyKey: deviceId, formattedRecoveryKey: "secret")
        XCTAssertTrue(Mirror(reflecting: prepared).children.isEmpty)
        XCTAssertTrue(Mirror(reflecting: engine.restoredIdentity).children.isEmpty)
    }

    // MARK: - 10. r4 Final Hardening Regression Tests

    func testAuthorityInvalidationOrTombstoneDuringPbkdf2AbortsBeforeFenceWithZeroFenceCalls() async throws {
        let scope = makeScope()
        let relay = MockRelay()
        let passphrase = "AuthorityRacePassphrase!1"
        let sealAuthority = ConfidentialAuthorityToken()
        let sealStore = try await makeStore(authority: sealAuthority, seedDevice: true)
        let sealCoordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: sealStore,
            authority: sealAuthority,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope),
            fence: makeFence(),
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let prepared = try await sealCoordinator.sealWithPassphrase(passphrase, iterations: 600_000)

        // 1. Authority invalidated during PBKDF2 -> MUST abort with .authorityInvalidated and 0 fence calls!
        let dir1 = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-auth-race-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir1) }
        try FileManager.default.createDirectory(at: dir1, withIntermediateDirectories: true)
        let auth1 = ConfidentialAuthorityToken()
        let store1 = try await AtomicConfidentialVaultStore.openAsync(vaultId: vaultId, baseDirectory: dir1, authority: auth1)
        let fence1 = makeFence()
        let coordinator1 = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store1,
            authority: auth1,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope),
            fence: fence1,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                let derived = try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
                auth1.invalidate(.signOut)
                return derived
            },
            staleOwnerTombstonePresent: { false }
        )
        do {
            _ = try await coordinator1.restoreBackup(
                capsule: prepared.sealed.capsule,
                source: .relay,
                secretInput: .passphrase(passphrase)
            )
            XCTFail("Expected authorityInvalidated before fence")
        } catch {
            XCTAssertEqual(error, .authorityInvalidated)
        }
        XCTAssertEqual(fence1.callCount, 0, "Authority invalidation during PBKDF2 MUST make 0 fence calls")

        // 2. Stale owner tombstone appears during PBKDF2 -> MUST abort with .staleOwnerTombstone and 0 fence calls!
        let dir2 = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-g10-tomb-race-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir2) }
        try FileManager.default.createDirectory(at: dir2, withIntermediateDirectories: true)
        let auth2 = ConfidentialAuthorityToken()
        let store2 = try await AtomicConfidentialVaultStore.openAsync(vaultId: vaultId, baseDirectory: dir2, authority: auth2)
        let fence2 = makeFence()
        let tombstoneFlag = ManagedAtomicFlag()
        let coordinator2 = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store2,
            authority: auth2,
            relay: relay,
            engine: RealKvkb1TestEngine(scope: scope),
            fence: fence2,
            featureGate: enabledGate,
            pbkdf2Derive: { pass, salt, iter throws(ConfidentialVaultError) in
                let derived = try ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive(
                    passphrase: pass,
                    salt: salt,
                    iterations: iter
                )
                tombstoneFlag.set(true)
                return derived
            },
            staleOwnerTombstonePresent: { tombstoneFlag.value }
        )
        do {
            _ = try await coordinator2.restoreBackup(
                capsule: prepared.sealed.capsule,
                source: .relay,
                secretInput: .passphrase(passphrase)
            )
            XCTFail("Expected staleOwnerTombstone before fence")
        } catch {
            XCTAssertEqual(error, .staleOwnerTombstone)
        }
        XCTAssertEqual(fence2.callCount, 0, "Tombstone appearing during PBKDF2 MUST make 0 fence calls")
        let snapshot2 = try await store2.loadSnapshotAsync()
        XCTAssertNil(snapshot2.device)
    }

    func testFileRestorePreservesEpoch1ForEmptyRelayPublishAndConditionalDiscardPreservesNewerKey() async throws {
        let authority = ConfidentialAuthorityToken()
        let store = try await makeStore(authority: authority, seedDevice: false)
        let scope = makeScope()
        let relay = MockRelay()
        let engine = RealKvkb1TestEngine(scope: scope)
        let fence = makeFence()

        let key = Data(repeating: 0x4b, count: 32)
        let formatted = try Kvkb1.formatRecoveryKey(key)
        let fileCapsule = try Kvkb1.sealMobileKvkb1WithSecret(
            engine.plaintextArchive,
            context: Kvkb1Context(organisationId: orgId, accountId: accountId, backupEpoch: 1),
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: key
        )

        let key1 = "01950000-0000-7000-8000-000000000701"
        let key2 = "01950000-0000-7000-8000-000000000702"
        let keyQueue = ManagedStringQueue([key1, key2])

        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            generateIdempotencyKey: { keyQueue.next() },
            staleOwnerTombstonePresent: { false }
        )

        // Restore an unpublished local `.kvkb` file at epoch 1 -> MUST NOT advance backupEpoch to 2.
        _ = try await coordinator.restoreBackup(
            capsule: fileCapsule,
            source: .file,
            secretInput: .recoveryKey(formatted)
        )
        let epochAfterFileRestore = await coordinator.backupEpoch
        XCTAssertEqual(epochAfterFileRestore, 1, "Local file restore must not advance relay backupEpoch")

        // Sealing and publishing epoch 1 to an empty relay succeeds cleanly!
        let prepared1 = try await coordinator.sealWithRecoveryKey()
        XCTAssertEqual(prepared1.sealed.backupEpoch, 1)
        XCTAssertEqual(prepared1.idempotencyKey, key1)

        // Conditional discard with a non-matching key preserves prepared1; matching key clears it.
        await coordinator.discardPendingBackup(matchingIdempotencyKey: key2)
        let stillPending = await coordinator.pendingIdempotencyKey
        XCTAssertEqual(stillPending, key1)

        // publishPendingBackup with mismatched expectedIdempotencyKey fails closed (.noPendingBackup)
        // without touching pendingPublish or sending to relay!
        do {
            _ = try await coordinator.publishPendingBackup(expectedIdempotencyKey: key2)
            XCTFail("Expected noPendingBackup on mismatched expectedIdempotencyKey")
        } catch {
            XCTAssertEqual(error, .noPendingBackup)
        }
        XCTAssertTrue(relay.recordedPublishKeys.isEmpty)
        let stillPendingAfterStalePublish = await coordinator.pendingIdempotencyKey
        XCTAssertEqual(stillPendingAfterStalePublish, key1)

        await coordinator.discardPendingBackup(matchingIdempotencyKey: key1)
        let clearedPending = await coordinator.pendingIdempotencyKey
        XCTAssertNil(clearedPending)
    }
}

private final class ManagedAtomicFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var storage = false
    var value: Bool { lock.withLock { storage } }
    func set(_ next: Bool) { lock.withLock { storage = next } }
}

private actor SuspendedPublishRelay: ConfidentialKeyBackupRelay {
    let deviceId: String
    private var entered = false
    private var enteredContinuation: CheckedContinuation<Void, Never>?
    private var resumeContinuation: CheckedContinuation<Result<ConfidentialKeyBackupMetadata, ConfidentialRelayError>, Never>?
    private var capturedBody: Data?

    init(deviceId: String) { self.deviceId = deviceId }

    func waitUntilEntered() async {
        if entered { return }
        await withCheckedContinuation { enteredContinuation = $0 }
    }

    func resumeWithSuccess() {
        guard let body = capturedBody,
              let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let capB64 = json["capsule"] as? String,
              let capBytes = Data(base64Encoded: capB64),
              let epoch = (json["backupEpoch"] as? NSNumber)?.uint64Value else {
            resumeContinuation?.resume(returning: .failure(.protocolViolation))
            resumeContinuation = nil
            return
        }
        let meta = ConfidentialKeyBackupMetadata(
            backupEpoch: epoch,
            kdfKind: "recovery-key",
            iterations: 0,
            capsuleSha256: Kvkb1.capsuleSha256(capBytes),
            sourceDeviceId: deviceId,
            publishedAt: "2026-12-17T17:45:00Z"
        )
        resumeContinuation?.resume(returning: .success(meta))
        resumeContinuation = nil
    }

    func getKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
        throw .httpStatus(status: 404, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
    }

    func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        capturedBody = signedBody
        entered = true
        enteredContinuation?.resume()
        enteredContinuation = nil
        let result = await withCheckedContinuation { continuation in
            resumeContinuation = continuation
        }
        return try result.get()
    }

    func deleteKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
        ConfidentialDiscardedKeyBackup(nextBackupEpoch: nil)
    }
}

private final class ManagedAtomicCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var storage = 0
    var value: Int { lock.withLock { storage } }
    func increment() { lock.withLock { storage += 1 } }
}

private final class ManagedStringQueue: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String]
    init(_ items: [String]) { self.items = items }
    func next() -> String {
        lock.withLock {
            items.isEmpty ? UUID().uuidString.lowercased() : items.removeFirst()
        }
    }
}
