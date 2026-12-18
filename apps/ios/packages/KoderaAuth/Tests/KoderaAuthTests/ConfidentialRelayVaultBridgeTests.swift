import CryptoKit
import Foundation
import KoderaClient
import KoderaDomain
import XCTest
@testable import KoderaAuth

private struct BridgeEngineSealFailure: Error {}

private actor BridgeStubRelay: ConfidentialRelayTransport {
    let discovery: ConfidentialRoomDiscovery
    var page: ConfidentialEnvelopePage
    var listHandler: (@Sendable (UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage)?
    var readOpHandler: @Sendable (String, ConfidentialRecordedOperationName, Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome = { _, op, _ in
        .unknown(operation: op.kind, requestEpoch: 0)
    }
    var claimHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var commitHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var retireHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var revokeHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var publishBundleHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }

    init(discovery: ConfidentialRoomDiscovery, page: ConfidentialEnvelopePage) {
        self.discovery = discovery
        self.page = page
    }

    func setPage(_ next: ConfidentialEnvelopePage) { page = next }
    func setListHandler(_ fn: (@Sendable (UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage)?) { listHandler = fn }
    func setReadOpHandler(_ fn: @escaping @Sendable (String, ConfidentialRecordedOperationName, Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome) { readOpHandler = fn }
    func setClaimHandler(_ fn: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim) { claimHandler = fn }
    func setCommitHandler(_ fn: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted) { commitHandler = fn }
    func setRetireHandler(_ fn: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice) { retireHandler = fn }
    func setRevokeHandler(_ fn: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice) { revokeHandler = fn }
    func setPublishBundleHandler(_ fn: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle) { publishBundleHandler = fn }

    func discoverRoom(organisationId: String, roomId: String, deviceId: String) async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery {
        discovery
    }
    func listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage {
        if let listHandler { return try await listHandler(after) }
        return page
    }
    func commitEpoch(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted {
        try await commitHandler(signedBody, idempotencyKey)
    }
    func claimKeyPackage(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim {
        try await claimHandler(signedBody, idempotencyKey)
    }
    func retireRoomDevice(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice {
        try await retireHandler(signedBody, idempotencyKey)
    }
    func revokeDevice(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice {
        try await revokeHandler(signedBody, idempotencyKey)
    }
    func publishVerificationBundle(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle {
        try await publishBundleHandler(signedBody, idempotencyKey)
    }
    func readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperationName, signedBody: Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome {
        try await readOpHandler(operationId, operation, signedBody)
    }
    func sendApplication(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted {
        throw ConfidentialRelayError.transport(.other)
    }
}

private actor BridgeStubEngine: ConfidentialRoomEngine {
    var epoch: UInt64 = 1
    var stopMark: ConfidentialRoomTerminalStop?
    var failSealStop = false
    var restoreOverride: (@Sendable ([ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult)?
    private(set) var confirmedIDs: [String] = []

    func setEpoch(_ value: UInt64) { epoch = value }
    func setFailSealStop(_ value: Bool) { failSealStop = value }
    func setRestoreOverride(_ fn: (@Sendable ([ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult)?) { restoreOverride = fn }

    func readStopMark(roomId: String) async throws -> ConfidentialRoomTerminalStop? { stopMark }
    func sealStop(roomId: String, stop: ConfidentialRoomTerminalStop) async throws {
        if failSealStop { throw BridgeEngineSealFailure() }
        stopMark = stop
    }
    func restore(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult {
        if let restoreOverride { return try await restoreOverride(roster) }
        if let stopMark { return .refused(.terminal(stopMark)) }
        return .state(epoch: epoch, pendingCommit: nil, confirmedSequence: 0)
    }
    func create(roomId: String) async throws -> UInt64 { 0 }
    func join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> Result<UInt64, ConfidentialCoordinatorError> {
        epoch = welcome.epoch
        return .success(welcome.epoch)
    }
    func ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialIngestResult {
        if envelope.kind == .commit {
            epoch = envelope.epoch
            return .ingested(newEpoch: envelope.epoch)
        }
        return .ingested(newEpoch: nil)
    }
    func confirm(roomId: String, pendingCommitId: String, sequence: UInt64) async throws -> UInt64 {
        confirmedIDs.append(pendingCommitId)
        epoch += 1
        return epoch
    }
    func abort(roomId: String, pendingCommitId: String, roster: [ConfidentialRosterEntry]) async throws -> UInt64 { epoch }
    func signClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data { Data("{\"epoch\":\(epoch)}".utf8) }
    func stageAdd(roomId: String, claim: ConfidentialKeyPackageClaim, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func stageRemove(roomId: String, targetDeviceIds: [String], roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func stageRotate(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func signRevokeDevice(targetDeviceId: String) async throws -> Data {
        Data("{\"targetDeviceId\":\"\(targetDeviceId)\"}".utf8)
    }
    func signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data {
        Data("{\"targetDeviceId\":\"\(targetDeviceId)\",\"epoch\":\(epoch)}".utf8)
    }
    func prepareVerificationBundle(revision: UInt64) async throws -> Data {
        Data("{\"revision\":\(revision)}".utf8)
    }
}

final class ConfidentialRelayVaultBridgeTests: XCTestCase {
    private let ownerID = "01950000-0000-7000-8000-0000000000a0"
    private let orgID = "01950000-0000-7000-8000-0000000000a1"
    private let memberID = "01950000-0000-7000-8000-0000000000a2"
    private let roomID = "01950000-0000-7000-8000-0000000000a3"
    private let deviceID = "01950000-0000-7000-8000-0000000000a4"
    private let otherID = "01950000-0000-7000-8000-0000000000a5"
    private let channelID = "01950000-0000-7000-8000-0000000000a6"
    private let envID = "01950000-0000-7000-8000-0000000000e1"
    private let pkgID = "01950000-0000-7000-8000-0000000000d1"
    private let pendingID = "01950000-0000-4000-8000-0000000000f1"

    private let enabledGate = ConfidentialRelayFeatureGate(
        buildChannel: .debug,
        environment: { $0 == "KODERA_E2EE_RELAY_ENABLED" ? "true" : nil }
    )

    private func makeTempDir() throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-vault-bridge-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        return dir
    }

    private func makeScope(publicKey: Data) -> ConfidentialRoomScope {
        let hex = publicKey.map { String(format: "%02x", $0) }.joined()
        return ConfidentialRoomScope(
            ownerID: ownerID,
            orgID: orgID,
            membershipID: memberID,
            devicePublicKey: hex,
            deviceID: deviceID,
            roomID: roomID
        )
    }

    private func makeDiscovery() -> ConfidentialRoomDiscovery {
        ConfidentialRoomDiscovery(
            roomId: roomID,
            channelId: channelID,
            epoch: 1,
            algorithm: .openMLS,
            rekeyRequired: false,
            deviceIds: [deviceID],
            commitSequence: 1,
            commitDigest: String(repeating: "a", count: 64),
            acceptedAt: "2026-12-17T12:00:00Z",
            verificationBundles: []
        )
    }

    private func seedInitialVault(
        store: AtomicConfidentialVaultStore,
        scope: ConfidentialRoomScope,
        epoch: UInt64 = 1,
        cursor: UInt64 = 0
    ) async throws {
        let deviceReq = ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1".utf8) + Data(repeating: 0x01, count: 32),
            checkpoint: Data(repeating: 0x02, count: 48),
            httpRecord: Data(repeating: 0x03, count: 32)
        )
        let roomReq = ConfidentialRoomCasRequest(
            scope: scope,
            expectedRoomGen: 0,
            roomGen: 1,
            expectedMarksGen: 0,
            marksGen: 1,
            epoch: epoch,
            cursor: cursor,
            checkpoint: Data("KRI1".utf8) + Data(repeating: 0x11, count: 40),
            marks: Data(repeating: 0x22, count: 16),
            pendingSends: []
        )
        let initial = ConfidentialInitialRoomCasRequest(scope: scope, device: deviceReq, room: roomReq)
        _ = try await store.compareAndSwapInitialRoomAsync(initial)
    }

    func testKRS1GoldenByteVectorsMatchRustAndWebSpec() {
        XCTAssertEqual(
            ConfidentialVaultRelayBridge.stopCheckpoint(for: .reAdmissionRequired),
            Data([0x4B, 0x52, 0x53, 0x31, 0x01])
        )
        XCTAssertEqual(
            ConfidentialVaultRelayBridge.stopCheckpoint(for: .catchUpRequired),
            Data([0x4B, 0x52, 0x53, 0x31, 0x02])
        )
        XCTAssertEqual(
            ConfidentialVaultRelayBridge.parseStopCheckpoint(Data([0x4B, 0x52, 0x53, 0x31, 0x01])),
            .reAdmissionRequired
        )
        XCTAssertEqual(
            ConfidentialVaultRelayBridge.parseStopCheckpoint(Data([0x4B, 0x52, 0x53, 0x31, 0x02])),
            .catchUpRequired
        )
        XCTAssertNil(ConfidentialVaultRelayBridge.parseStopCheckpoint(Data([0x4B, 0x52, 0x53, 0x31, 0x00])))
        XCTAssertNil(ConfidentialVaultRelayBridge.parseStopCheckpoint(Data([0x4B, 0x52, 0x53, 0x31, 0x03])))
    }

    func testDisabledGateFailsClosedBeforeVault() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-disabled-test", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope)

        let disabledBridge = ConfidentialVaultRelayBridge(
            store: store, authority: authority, scope: scope, featureGate: .disabled
        )
        do {
            _ = try await disabledBridge.loadSnapshot()
            XCTFail("Expected relayDisabled")
        } catch let error as ConfidentialRelayError {
            XCTAssertEqual(error, .relayDisabled)
        }
    }

    #if DEBUG

    func testVaultBridgeFailsClosedWhenAuthorityInvalidated() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-gate-test", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope)

        let enabledBridge = ConfidentialVaultRelayBridge(
            store: store, authority: authority, scope: scope, featureGate: enabledGate
        )
        let snapshot = try await enabledBridge.loadSnapshot()
        XCTAssertNotNil(snapshot.rooms[roomID])

        let entry = ConfidentialRosterEntry(
            deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString()
        )
        let relay = BridgeStubRelay(
            discovery: makeDiscovery(),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 0, devices: [entry], envelopes: [])
        )
        let coordinator = try await enabledBridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: BridgeStubEngine()
        )

        authority.invalidate(.signOut)
        do {
            _ = try await enabledBridge.loadSnapshot()
            XCTFail("Expected cancelled")
        } catch let error as ConfidentialVaultError {
            XCTAssertEqual(error, .cancelled)
        }

        do {
            _ = try await coordinator.sync()
            XCTFail("Expected authorityInvalidated")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }

    func testCompetingSameEpochSameCursorStaleGenerationRejectedAndRestartReplayNoOpsCleanly() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-cas-gen", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope, epoch: 2, cursor: 5)

        let bridge = ConfidentialVaultRelayBridge(
            store: store,
            authority: authority,
            scope: scope,
            featureGate: enabledGate,
            transactionProvider: { epoch, cursor in
                ConfidentialEngineRoomTransaction(
                    expectedRoomGeneration: 1,
                    expectedMarksGeneration: 1,
                    epoch: epoch,
                    cursor: cursor,
                    checkpoint: Data("KDR1".utf8) + Data(repeating: 0x55, count: 40),
                    marks: Data(repeating: 0x66, count: 16)
                )
            }
        )

        // Post-restart replay from cursor 0 within same persisted epoch (2, cursor 2 < persisted 5) MUST no-op cleanly!
        let replayAck = try await bridge.didAdvanceState(roomId: roomID, epoch: 2, cursor: 2)
        XCTAssertEqual(replayAck, .verifiedReplay)
        let afterReplay = try await bridge.loadSnapshot()
        XCTAssertEqual(afterReplay.rooms[roomID]?.request.roomGen, 1)
        XCTAssertEqual(afterReplay.rooms[roomID]?.request.cursor, 5)

        // Two competing transactions at exact same (epoch: 2, cursor: 5) carrying expectedGen = 1:
        // First commits (bumps to gen 2); second MUST fail with hostStorageConflict!
        let txA = ConfidentialEngineRoomTransaction(
            expectedRoomGeneration: 1,
            expectedMarksGeneration: 1,
            epoch: 2,
            cursor: 5,
            checkpoint: Data("KDR1".utf8) + Data(repeating: 0x77, count: 40),
            marks: Data(repeating: 0x88, count: 16)
        )
        let txB = ConfidentialEngineRoomTransaction(
            expectedRoomGeneration: 1,
            expectedMarksGeneration: 1,
            epoch: 2,
            cursor: 5,
            checkpoint: Data("KDR1".utf8) + Data(repeating: 0x99, count: 40),
            marks: Data(repeating: 0xAA, count: 16)
        )
        let ackA = try await bridge.persistRoomTransaction(txA)
        XCTAssertEqual(ackA.roomGeneration, 2)
        XCTAssertEqual(ackA.marksGeneration, 2)

        do {
            _ = try await bridge.persistRoomTransaction(txB)
            XCTFail("Expected hostStorageConflict on stale expectedRoomGeneration even with equal epoch/cursor")
        } catch let error as ConfidentialVaultError {
            XCTAssertEqual(error, .hostStorageConflict)
        }
    }

    func testEngineAuthenticatedTerminalStopTransactionAndHonestFailureWhenAbsent() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-stop-tx", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope)

        // 1. Bridge WITHOUT terminalStopTransactionProvider MUST honestly return false (never reuse stale marks!)
        let bridgeWithoutStopTx = ConfidentialVaultRelayBridge(
            store: store, authority: authority, scope: scope, featureGate: enabledGate
        )
        let keptWithoutProvider = await bridgeWithoutStopTx.write(roomId: roomID, stop: .reAdmissionRequired)
        XCTAssertFalse(keptWithoutProvider)
        let unsealed = try await bridgeWithoutStopTx.readSealedStopFromVault()
        XCTAssertNil(unsealed)

        // 2. Bridge WITH engine-authenticated terminal stop transaction seals KRS1 + fresh marks atomically!
        let freshTerminalMarks = Data("AUTH-STOP-MARKS!".utf8)
        let bridge = ConfidentialVaultRelayBridge(
            store: store,
            authority: authority,
            scope: scope,
            featureGate: enabledGate,
            terminalStopTransactionProvider: { stop in
                ConfidentialEngineTerminalStopTransaction(
                    stop: stop,
                    expectedRoomGeneration: 1,
                    expectedMarksGeneration: 1,
                    marks: freshTerminalMarks,
                    pendingSends: []
                )
            }
        )

        let entry = ConfidentialRosterEntry(
            deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString()
        )
        let welcome = ConfidentialRelayEnvelope(
            id: envID, kind: .welcome, epoch: 3, sequence: 5,
            senderDeviceId: otherID, ciphertext: Data(repeating: 0xBB, count: 24), roster: [entry]
        )
        let relay = BridgeStubRelay(
            discovery: makeDiscovery(),
            page: ConfidentialEnvelopePage(
                roomId: roomID, epoch: 3, rekeyRequired: false, hasMore: false, nextAfter: 5, devices: [entry], envelopes: [welcome]
            )
        )
        let coordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: BridgeStubEngine()
        )

        do {
            _ = try await coordinator.sync()
            XCTFail("Expected reAdmissionRequired")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .terminal(.reAdmissionRequired))
        }

        let sealedSnapshot = try await bridge.loadSnapshot()
        let roomRecord = try XCTUnwrap(sealedSnapshot.rooms[roomID])
        XCTAssertEqual(roomRecord.request.checkpoint, Data([0x4B, 0x52, 0x53, 0x31, 0x01]))
        XCTAssertEqual(roomRecord.request.marks, freshTerminalMarks)
        XCTAssertEqual(roomRecord.request.roomGen, 2)
        XCTAssertEqual(roomRecord.request.marksGen, 2)

        // Fresh coordinator across restart sees persisted KRS1 stop immediately
        let freshCoordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: BridgeStubEngine()
        )
        do {
            _ = try await freshCoordinator.sync()
            XCTFail("Expected persisted terminal stop across restart")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .terminal(.reAdmissionRequired))
        }
        let freshSnap = await freshCoordinator.snapshot
        XCTAssertEqual(freshSnap.terminalStop, .reAdmissionRequired)
    }

    func testFileConfidentialClaimKeyStoreSurvivesDiskRestartWithheldRecoveryAndAuthorityInvalidation() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-claim-disk", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let targetSigner = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope)

        // 1. Persist a retained claim on disk via instance #1 of FileConfidentialClaimKeyStore
        let claimBody = try ConfidentialRelayStatementBuilder.sign(
            statement: .claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: otherID, epoch: 1),
            organisationId: orgID, membershipId: memberID, signer: signer
        ).body
        let fileStore1 = try FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
        let savedClaim = try await fileStore1.retainClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1) { claimBody }

        // 2. Open a BRAND-NEW FileConfidentialClaimKeyStore + BRAND-NEW ConfidentialRelayCoordinator from disk
        //    (via ConfidentialVaultRelayBridge.makeCoordinator default durable store!) and prove withheld-unknown
        //    recovery reads the exact persisted verbatim bytes and settles the slot on disk after commit confirmation!
        let bridge2 = ConfidentialVaultRelayBridge(
            store: store, authority: authority, scope: scope, featureGate: enabledGate
        )
        let ownEntry = ConfidentialRosterEntry(
            deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString()
        )
        let targetEntry = ConfidentialRosterEntry(
            deviceId: otherID, publicKey: targetSigner.publicKey, signingKeyBase64: targetSigner.publicKey.base64EncodedString()
        )
        let commitCiphertext = Data(repeating: 0xAA, count: 32)
        let commitDigest = SHA256.hash(data: commitCiphertext).map { String(format: "%02x", $0) }.joined()
        let signedCommit = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 1, deviceIds: [deviceID, otherID], ciphertext: commitCiphertext, welcome: nil),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        let savedClaimUUID = try XCTUnwrap(UUID(uuidString: savedClaim.idempotencyKey))
        let boundTargets = [ConfidentialClaimTarget(targetDeviceId: otherID, expectedKey: savedClaimUUID)]
        let pending = ConfidentialPendingCommit(
            id: pendingID,
            commitRequestBody: signedCommit.body,
            claimTargets: boundTargets
        )
        let parked = ConfidentialParkedCommit(
            id: pendingID, commitRequestBody: signedCommit.body,
            targets: [targetEntry], claimTargets: boundTargets
        )

        let relay = BridgeStubRelay(
            discovery: makeDiscovery(),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 0, devices: [ownEntry], envelopes: [])
        )
        final class RestartState: @unchecked Sendable {
            let lock = NSLock()
            var committed = false
            var observedClaimKey: String?
            var observedClaimBody: Data?
        }
        let state = RestartState()
        let committedEnv = ConfidentialRelayEnvelope(
            id: envID, kind: .commit, epoch: 2, sequence: 3,
            senderDeviceId: deviceID, ciphertext: commitCiphertext, roster: [ownEntry, targetEntry]
        )
        await relay.setListHandler { [roomID] after in
            let done = state.lock.withLock { state.committed }
            if done && after < 3 {
                return ConfidentialEnvelopePage(
                    roomId: roomID,
                    epoch: 2,
                    rekeyRequired: false,
                    hasMore: false,
                    nextAfter: 3,
                    devices: [ownEntry, targetEntry],
                    envelopes: [committedEnv]
                )
            }
            // Wire-valid empty page: nextAfter == after
            return ConfidentialEnvelopePage(
                roomId: roomID,
                epoch: done ? 2 : 1,
                rekeyRequired: false,
                hasMore: false,
                nextAfter: after,
                devices: done ? [ownEntry, targetEntry] : [ownEntry],
                envelopes: []
            )
        }
        await relay.setReadOpHandler { [pkgID, otherID] _, op, _ in
            if op == .commitEpoch {
                return .unknown(operation: .commit, requestEpoch: 1)
            }
            return .acceptedClaim(requestEpoch: 1, roomEpoch: 1, epoch: 1, targetDeviceId: otherID, keyPackageId: pkgID)
        }
        await relay.setClaimHandler { [pkgID, otherID] body, key in
            state.lock.withLock {
                state.observedClaimKey = key
                state.observedClaimBody = body
            }
            return ConfidentialKeyPackageClaim(
                keyPackageId: pkgID,
                deviceId: otherID,
                publicKey: targetSigner.publicKey,
                signingKeyBase64: targetSigner.publicKey.base64EncodedString(),
                keyPackage: Data(repeating: 0x77, count: 32),
                epoch: 1
            )
        }
        await relay.setCommitHandler { [envID] _, _ in
            state.lock.withLock { state.committed = true }
            return ConfidentialEpochCommitted(epoch: 2, commitEnvelopeId: envID, commitSequence: 3, headSequence: 3, commitSha256: commitDigest)
        }

        let engine2 = BridgeStubEngine()
        await engine2.setRestoreOverride { roster in
            if state.lock.withLock({ state.committed }) {
                return .state(epoch: 2, pendingCommit: nil, confirmedSequence: 3)
            }
            if roster.contains(where: { $0.deviceId == targetEntry.deviceId }) {
                return .state(epoch: 1, pendingCommit: pending, confirmedSequence: 0)
            }
            return .withheld(epoch: 1, parked: parked)
        }

        let coordinator2 = try await bridge2.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine2
        )
        let reached = try await coordinator2.sync()
        XCTAssertTrue(reached)

        // Exact persisted key + verbatim body must have crossed the restart!
        let (obsKey, obsBody) = state.lock.withLock { (state.observedClaimKey, state.observedClaimBody) }
        XCTAssertEqual(obsKey, savedClaim.idempotencyKey)
        XCTAssertEqual(obsBody, savedClaim.signedRequestBody)

        // Fresh third FileConfidentialClaimKeyStore verifies the slot was durably settled on disk!
        let fileStore3 = try FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
        let afterSettle = try await fileStore3.retainedClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1)
        XCTAssertNil(afterSettle)

        // Invalidated authority refuses reads & writes on FileConfidentialClaimKeyStore
        authority.invalidate(.revocation)
        do {
            _ = try await fileStore3.retainClaim(roomId: roomID, targetDeviceId: otherID, epoch: 2) { claimBody }
            XCTFail("Expected authorityInvalidated")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }

    func testRestartWithNonZeroPersistedCursorAndPendingCommitConfirmsCleanlyWithoutStorageConflict() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-restart-cursor", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        // Persist room at (epoch: 2, cursor: 5, roomGen: 1, marksGen: 1).
        try await seedInitialVault(store: store, scope: scope, epoch: 2, cursor: 5)

        final class GenBox: @unchecked Sendable {
            let lock = NSLock()
            var gen: UInt64 = 1
            var committed = false
        }
        let box = GenBox()

        let bridge = ConfidentialVaultRelayBridge(
            store: store,
            authority: authority,
            scope: scope,
            featureGate: enabledGate,
            transactionProvider: { epoch, effectiveCursor in
                let expected = box.lock.withLock { box.gen }
                defer { box.lock.withLock { box.gen += 1 } }
                return ConfidentialEngineRoomTransaction(
                    expectedRoomGeneration: expected,
                    expectedMarksGeneration: expected,
                    epoch: epoch,
                    cursor: effectiveCursor,
                    checkpoint: Data("KDR1".utf8) + Data(repeating: 0x33, count: 40),
                    marks: Data(repeating: 0x44, count: 16)
                )
            }
        )

        let ownEntry = ConfidentialRosterEntry(
            deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString()
        )
        let commitCiphertext = Data(repeating: 0xBB, count: 32)
        let commitDigest = SHA256.hash(data: commitCiphertext).map { String(format: "%02x", $0) }.joined()
        let signedCommit = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 2, deviceIds: [deviceID], ciphertext: commitCiphertext, welcome: nil),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        let pending = ConfidentialPendingCommit(id: pendingID, commitRequestBody: signedCommit.body)
        let commitEnv = ConfidentialRelayEnvelope(
            id: envID, kind: .commit, epoch: 3, sequence: 6,
            senderDeviceId: deviceID, ciphertext: commitCiphertext, roster: [ownEntry]
        )

        let relay = BridgeStubRelay(
            discovery: makeDiscovery(),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 5, devices: [ownEntry], envelopes: [])
        )
        await relay.setListHandler { [roomID] after in
            let done = box.lock.withLock { box.committed }
            if done && after < 6 {
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: 3, rekeyRequired: false, hasMore: false, nextAfter: 6,
                    devices: [ownEntry], envelopes: [commitEnv]
                )
            }
            return ConfidentialEnvelopePage(
                roomId: roomID, epoch: done ? 3 : 2, rekeyRequired: false, hasMore: false, nextAfter: after,
                devices: [ownEntry], envelopes: []
            )
        }
        await relay.setCommitHandler { [envID] _, _ in
            box.lock.withLock { box.committed = true }
            return ConfidentialEpochCommitted(epoch: 3, commitEnvelopeId: envID, commitSequence: 6, headSequence: 6, commitSha256: commitDigest)
        }

        let engine = BridgeStubEngine()
        await engine.setEpoch(2)
        await engine.setRestoreOverride { _ in
            if box.lock.withLock({ box.committed }) {
                return .state(epoch: 3, pendingCommit: nil, confirmedSequence: 6)
            }
            return .state(epoch: 2, pendingCommit: pending, confirmedSequence: 5)
        }

        // Fresh coordinator spawned from bridge automatically seeds initialCursor = 5 from vault snapshot!
        let coordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine
        )
        let initialSnap = await coordinator.snapshot
        XCTAssertEqual(initialSnap.cursor, 5)

        let reached = try await coordinator.sync()
        XCTAssertTrue(reached)
        let finalSnap = await coordinator.snapshot
        XCTAssertEqual(finalSnap.phase, .ready)
        XCTAssertEqual(finalSnap.localEpoch, 3)
        XCTAssertEqual(finalSnap.cursor, 6)

        let vaultSnap = try await bridge.loadSnapshot()
        XCTAssertEqual(vaultSnap.rooms[roomID]?.request.epoch, 3)
        XCTAssertEqual(vaultSnap.rooms[roomID]?.request.cursor, 6)

        // Even if a caller explicitly passes initialCursor = 0 after restart, didAdvanceState computes
        // effectiveCursor = max(0, persistedCursor 6) = 6 and commits cleanly without hostStorageConflict!
        let ack = try await bridge.didAdvanceState(roomId: roomID, epoch: 4, cursor: 0)
        XCTAssertEqual(ack, .committed(epoch: 4, cursor: 6))
    }

    func testReplacementClaimProtectedAcrossRestoredAndWithheldCommitsOnFileStore() async throws {
        let dir = try makeTempDir()
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(vaultId: "vault-replace-claim", baseDirectory: dir, authority: authority)
        let signer = CryptoKitEd25519RelaySigner()
        let targetSigner = CryptoKitEd25519RelaySigner()
        let scope = makeScope(publicKey: signer.publicKey)
        try await seedInitialVault(store: store, scope: scope)

        let fileStore = try FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
        let claimBody1 = try ConfidentialRelayStatementBuilder.sign(
            statement: .claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: otherID, epoch: 1),
            organisationId: orgID, membershipId: memberID, signer: signer
        ).body
        let oldClaim = try await fileStore.retainClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1) { claimBody1 }
        let oldUUID = try XCTUnwrap(UUID(uuidString: oldClaim.idempotencyKey))

        // Settle oldClaim and insert a replacement claim at the same (roomId, otherID, epoch: 1) slot under a NEW UUID.
        await fileStore.settle(roomId: roomID, targetDeviceId: otherID, epoch: 1, expectedKey: oldUUID)
        let replacementClaim = try await fileStore.retainClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1) { claimBody1 }
        XCTAssertNotEqual(replacementClaim.idempotencyKey, oldClaim.idempotencyKey)

        // Also seed a stale epoch-0 claim to test pruneEpochsBelow on disk.
        let epoch0Body = try ConfidentialRelayStatementBuilder.sign(
            statement: .claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: otherID, epoch: 0),
            organisationId: orgID, membershipId: memberID, signer: signer
        ).body
        _ = try await fileStore.retainClaim(roomId: roomID, targetDeviceId: otherID, epoch: 0) { epoch0Body }

        let ownEntry = ConfidentialRosterEntry(
            deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString()
        )
        let targetEntry = ConfidentialRosterEntry(
            deviceId: otherID, publicKey: targetSigner.publicKey, signingKeyBase64: targetSigner.publicKey.base64EncodedString()
        )
        let signedCommit = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 1, deviceIds: [deviceID, otherID], ciphertext: Data(repeating: 0xCC, count: 32), welcome: nil),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        let staleTargets = [ConfidentialClaimTarget(targetDeviceId: otherID, expectedKey: oldUUID)]

        // 1. Aborted restored pending commit carrying oldUUID MUST NOT delete replacementClaim!
        do {
            let bridge = ConfidentialVaultRelayBridge(store: store, authority: authority, scope: scope, featureGate: enabledGate)
            let relay = BridgeStubRelay(
                discovery: makeDiscovery(),
                page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 0, devices: [ownEntry], envelopes: [])
            )
            await relay.setCommitHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.conflict, status: 409))
            }
            await relay.setReadOpHandler { _, _, _ in
                .refused(operation: .commit, requestEpoch: 1, roomEpoch: 1, status: 409)
            }
            let engine = BridgeStubEngine()
            let restoredPending = ConfidentialPendingCommit(id: pendingID, commitRequestBody: signedCommit.body, claimTargets: staleTargets)
            await engine.setRestoreOverride { _ in .state(epoch: 1, pendingCommit: restoredPending, confirmedSequence: 0) }
            let coordinator = try await bridge.makeCoordinator(
                channelId: channelID, signingKeyBase64: signer.publicKey.base64EncodedString(),
                relay: relay, engine: engine
            )
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected conflict on refused restored pending commit")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let reloaded = try await FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
                .retainedClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1)
            XCTAssertEqual(reloaded, replacementClaim, "Aborted restored commit with stale expectedKey must preserve replacement claim")
        }

        // 2. Aborted withheld (parked) commit carrying oldUUID (and one with empty claimTargets) MUST NOT delete replacementClaim!
        for targetsForParked in [staleTargets, []] {
            let bridge = ConfidentialVaultRelayBridge(store: store, authority: authority, scope: scope, featureGate: enabledGate)
            let relay = BridgeStubRelay(
                discovery: makeDiscovery(),
                page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 0, devices: [ownEntry], envelopes: [])
            )
            await relay.setReadOpHandler { _, _, _ in
                .refused(operation: .commit, requestEpoch: 1, roomEpoch: 1, status: 409)
            }
            let engine = BridgeStubEngine()
            let parked = ConfidentialParkedCommit(
                id: pendingID, commitRequestBody: signedCommit.body,
                targets: [targetEntry], claimTargets: targetsForParked
            )
            await engine.setRestoreOverride { _ in .withheld(epoch: 1, parked: parked) }
            let coordinator = try await bridge.makeCoordinator(
                channelId: channelID, signingKeyBase64: signer.publicKey.base64EncodedString(),
                relay: relay, engine: engine
            )
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected conflict on refused withheld commit")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let reloaded = try await FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
                .retainedClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1)
            XCTAssertEqual(reloaded, replacementClaim, "Refused withheld commit must preserve replacement claim on disk")
        }

        // 3. pruneEpochsBelow removes stale epoch-0 slot on disk while preserving epoch-1 replacementClaim!
        await fileStore.pruneEpochsBelow(roomId: roomID, minEpoch: 1)
        let verifier = try FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
        let prunedEpoch0 = try await verifier.retainedClaim(roomId: roomID, targetDeviceId: otherID, epoch: 0)
        let keptEpoch1 = try await verifier.retainedClaim(roomId: roomID, targetDeviceId: otherID, epoch: 1)
        XCTAssertNil(prunedEpoch0)
        XCTAssertEqual(keptEpoch1, replacementClaim)
    }

    func testSelfRevokeTearsDownVaultCustodyAndTrustStoreViaBridge() async throws {
        final class BridgeKeychainStub: ConfidentialKeychainBackend, @unchecked Sendable {
            private let lock = NSLock()
            private var items: [String: Data] = [:]
            var failDelete = false
            var itemCount: Int { lock.withLock { items.count } }
            func read(_ alias: String) throws -> Data? { lock.withLock { items[alias] } }
            func write(_ data: Data, alias: String) throws { lock.withLock { items[alias] = data } }
            func delete(_ alias: String) throws {
                try lock.withLock {
                    if failDelete { throw ConfidentialKeychainFailure(errSecNotAvailable) }
                    items.removeValue(forKey: alias)
                }
            }
            func aliases(prefix: String) throws -> [String] { lock.withLock { items.keys.filter { $0.hasPrefix(prefix) } } }
            func createSecureEnclaveKey(_ alias: String) throws { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func wrap(_ data: Data, keyAlias: String) throws -> Data { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func unwrap(_ data: Data, keyAlias: String) throws -> Data { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func deleteKey(_ alias: String) throws {}
            func keyExists(_ alias: String) throws -> Bool { false }
            func keyAliases(prefix: String) throws -> [String] { [] }
        }

        let base = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-bridge-revoke-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: base) }
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: "vault-self-revoke",
            baseDirectory: base,
            authority: authority
        )
        let backend = BridgeKeychainStub()
        let custody = ConfidentialHostSecretCustody(backend: backend)
        _ = try await custody.loadOrCreateAsync(vaultId: "vault-self-revoke", persistedBlobsExist: false)
        XCTAssertGreaterThan(backend.itemCount, 0)

        let signer = CryptoKitEd25519RelaySigner()
        let scope = ConfidentialRoomScope(
            ownerID: ownerID, orgID: orgID, membershipID: memberID,
            devicePublicKey: signer.publicKey.map { String(format: "%02x", $0) }.joined(),
            deviceID: deviceID, roomID: roomID
        )
        let trustStore = try FileConfidentialTrustStore(vaultStore: store, authority: authority)
        let trustScope = try ConfidentialTrustScope(organisationId: orgID, membershipId: memberID, ownDeviceId: deviceID)
        try await trustStore.pin(deviceId: otherID, masterKeyBase64: Data(repeating: 0x44, count: 32).base64EncodedString(), scope: trustScope)

        let bridge = ConfidentialVaultRelayBridge(store: store, authority: authority, scope: scope, featureGate: enabledGate)
        let ownEntry = ConfidentialRosterEntry(deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString())
        let relay = BridgeStubRelay(
            discovery: ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 1, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID], commitSequence: 1,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            ),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [ownEntry], envelopes: [])
        )
        await relay.setRevokeHandler { [deviceID] _, _ in
            ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
        }
        let engine = BridgeStubEngine()
        let coordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine,
            trustStore: trustStore,
            custody: custody
        )

        let revoked = try await coordinator.revokeDevice(targetDeviceId: deviceID)
        XCTAssertEqual(revoked.deviceId, deviceID)
        XCTAssertTrue(revoked.revoked)

        // Authority is invalidated, vault directory is wiped, custody is wiped, and trust store is wiped.
        XCTAssertThrowsError(try authority.checkCurrent())
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: store.directory.path).isEmpty)
        XCTAssertEqual(backend.itemCount, 0)

        do {
            _ = try await coordinator.sync()
            XCTFail("Revoked coordinator must remain locked")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }

    func testSelfRevokeTeardownFailureNeverSwallowedAndKeepsCoordinatorLocked() async throws {
        final class FailingKeychainStub: ConfidentialKeychainBackend, @unchecked Sendable {
            private let lock = NSLock()
            private var items: [String: Data] = [:]
            func read(_ alias: String) throws -> Data? { lock.withLock { items[alias] } }
            func write(_ data: Data, alias: String) throws { lock.withLock { items[alias] = data } }
            func delete(_ alias: String) throws { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func aliases(prefix: String) throws -> [String] { lock.withLock { items.keys.filter { $0.hasPrefix(prefix) } } }
            func createSecureEnclaveKey(_ alias: String) throws { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func wrap(_ data: Data, keyAlias: String) throws -> Data { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func unwrap(_ data: Data, keyAlias: String) throws -> Data { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func deleteKey(_ alias: String) throws { throw ConfidentialKeychainFailure(errSecNotAvailable) }
            func keyExists(_ alias: String) throws -> Bool { false }
            func keyAliases(prefix: String) throws -> [String] { [] }
        }

        let base = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-bridge-revoke-fail-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: base) }
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: "vault-revoke-fail",
            baseDirectory: base,
            authority: authority
        )
        let backend = FailingKeychainStub()
        let custody = ConfidentialHostSecretCustody(backend: backend)
        // Write a fallback item so wipeCustody attempts deletion and fails.
        try backend.write(Data(repeating: 0x77, count: 32), alias: ConfidentialVaultNamespace.keyAliasPrefix + "vault-revoke-fail.kc-secret")
        let signer = CryptoKitEd25519RelaySigner()
        let scope = ConfidentialRoomScope(
            ownerID: ownerID, orgID: orgID, membershipID: memberID,
            devicePublicKey: signer.publicKey.map { String(format: "%02x", $0) }.joined(),
            deviceID: deviceID, roomID: roomID
        )
        let bridge = ConfidentialVaultRelayBridge(store: store, authority: authority, scope: scope, featureGate: enabledGate)
        let ownEntry = ConfidentialRosterEntry(deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString())
        let relay = BridgeStubRelay(
            discovery: ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 1, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID], commitSequence: 1,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            ),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [ownEntry], envelopes: [])
        )
        await relay.setRevokeHandler { [deviceID] _, _ in
            ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
        }
        let engine = BridgeStubEngine()
        let coordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine,
            custody: custody
        )

        do {
            _ = try await coordinator.revokeDevice(targetDeviceId: deviceID)
            XCTFail("Self-revoke MUST throw .selfRevokedWipeFailed when custody teardown fails")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .selfRevokedWipeFailed)
        }

        // Coordinator remains permanently locked.
        do {
            _ = try await coordinator.sync()
            XCTFail("Coordinator must stay locked after failed teardown")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }

    func testMakeCoordinatorWithoutCustodyFailsSelfRevokeLoudlyAndBrokenTrustStoreDoesNotBlockSync() async throws {
        let base = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-bridge-lazy-trust-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: base) }
        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: "vault-lazy-trust",
            baseDirectory: base,
            authority: authority
        )
        // Corrupt the trust-pins path by placing a regular file where trust-pins directory belongs.
        let badTrustPath = store.directory.appendingPathComponent(FileConfidentialTrustStore.vaultSubdirectoryName)
        try Data("not-a-dir".utf8).write(to: badTrustPath)

        let signer = CryptoKitEd25519RelaySigner()
        let scope = ConfidentialRoomScope(
            ownerID: ownerID, orgID: orgID, membershipID: memberID,
            devicePublicKey: signer.publicKey.map { String(format: "%02x", $0) }.joined(),
            deviceID: deviceID, roomID: roomID
        )
        let bridge = ConfidentialVaultRelayBridge(store: store, authority: authority, scope: scope, featureGate: enabledGate)
        let ownEntry = ConfidentialRosterEntry(deviceId: deviceID, publicKey: signer.publicKey, signingKeyBase64: signer.publicKey.base64EncodedString())
        let relay = BridgeStubRelay(
            discovery: ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 1, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID], commitSequence: 1,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            ),
            page: ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [ownEntry], envelopes: [])
        )
        await relay.setRevokeHandler { [deviceID] _, _ in
            ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
        }
        let engine = BridgeStubEngine()

        // 1. makeCoordinator MUST succeed (lazy trust store) and sync() MUST NOT be blocked by broken trust storage!
        let coordinator = try await bridge.makeCoordinator(
            channelId: channelID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine
        )
        let synced = try await coordinator.sync()
        XCTAssertTrue(synced)

        // 2. Trust refresh fails loudly with .storage on broken trust-pins path.
        do {
            _ = try await coordinator.refreshDeviceTrust()
            XCTFail("Broken trust-pins path must fail refreshDeviceTrust with .storage")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .storage)
        }

        // 3. Self-revoke without custody/onSelfDeviceRevoked MUST fail loudly with .selfRevokedWipeFailed and lock coordinator!
        do {
            _ = try await coordinator.revokeDevice(targetDeviceId: deviceID)
            XCTFail("Self-revoke without custody must fail loudly with .selfRevokedWipeFailed")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .selfRevokedWipeFailed)
        }
        do {
            _ = try await coordinator.sync()
            XCTFail("Coordinator must remain locked after self-revoke without custody")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }
    #endif
}
