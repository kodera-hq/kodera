import CryptoKit
import Foundation
import KoderaDomain
import XCTest
@testable import KoderaClient

private struct UntypedEngineFailure: Error {}

private actor AsyncBarrier {
    private var entered = false
    private var released = false
    private var entryWaiters: [CheckedContinuation<Void, Never>] = []
    private var releaseWaiters: [CheckedContinuation<Void, Never>] = []

    func pause() async {
        entered = true
        for waiter in entryWaiters { waiter.resume() }
        entryWaiters.removeAll()
        if !released {
            await withCheckedContinuation { continuation in
                releaseWaiters.append(continuation)
            }
        }
    }

    func waitUntilEntered() async {
        if entered { return }
        await withCheckedContinuation { continuation in
            entryWaiters.append(continuation)
        }
    }

    func release() {
        released = true
        for waiter in releaseWaiters { waiter.resume() }
        releaseWaiters.removeAll()
    }
}

private actor CountingSignal {
    private var count = 0
    private var waiters: [(target: Int, continuation: CheckedContinuation<Void, Never>)] = []

    func signal() {
        count += 1
        var remaining: [(Int, CheckedContinuation<Void, Never>)] = []
        for entry in waiters {
            if count >= entry.target {
                entry.continuation.resume()
            } else {
                remaining.append(entry)
            }
        }
        waiters = remaining
    }

    func wait(for target: Int) async {
        if count >= target { return }
        await withCheckedContinuation { continuation in
            waiters.append((target, continuation))
        }
    }
}

private actor FailingPersistenceHook: ConfidentialCoordinatorPersistenceHook {
    var shouldFailNextAdvance = false
    var returnUnavailable = false
    private(set) var recordedAdvances: [(epoch: UInt64, cursor: UInt64)] = []

    func setFailNext(_ value: Bool) { shouldFailNextAdvance = value }
    func setReturnUnavailable(_ value: Bool) { returnUnavailable = value }

    func beforeOperation(roomId: String) async throws {}

    func didAdvanceState(roomId: String, epoch: UInt64, cursor: UInt64) async throws -> ConfidentialPersistenceAck {
        if shouldFailNextAdvance {
            shouldFailNextAdvance = false
            throw ConfidentialCoordinatorError.storage
        }
        if returnUnavailable {
            return .unavailable
        }
        recordedAdvances.append((epoch, cursor))
        return .committed(epoch: epoch, cursor: cursor)
    }
}

private actor MockRelayTransport: ConfidentialRelayTransport {
    var discoverHandler: @Sendable () async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery
    var listHandler: @Sendable (UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage = { (_: UInt64) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var commitHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }
    var claimHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim = { (_: Data, _: String) async throws(ConfidentialRelayError) in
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
    var readOperationHandler: @Sendable (String, ConfidentialRecordedOperationName, Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome = { _, op, _ in
        .unknown(operation: op.kind, requestEpoch: 0)
    }
    var sendHandler: @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted = { (_: Data, _: String) async throws(ConfidentialRelayError) in
        throw ConfidentialRelayError.transport(.other)
    }

    private(set) var discoverCalls = 0
    private(set) var listCursors: [UInt64] = []
    private(set) var commitKeys: [String] = []
    private(set) var claimSubmissions: [(key: String, body: Data)] = []
    private(set) var retireSubmissions: [(key: String, body: Data)] = []
    private(set) var revokeSubmissions: [(key: String, body: Data)] = []
    private(set) var publishBundleSubmissions: [(key: String, body: Data)] = []
    private(set) var readOperationCalls: [(String, ConfidentialRecordedOperationName)] = []
    private(set) var sendKeys: [String] = []

    var claimKeys: [String] { claimSubmissions.map(\.key) }

    init(roomID: String, channelID: String, deviceID: String) {
        let digest = String(repeating: "a", count: 64)
        self.discoverHandler = {
            ConfidentialRoomDiscovery(
                roomId: roomID,
                channelId: channelID,
                epoch: 0,
                algorithm: .openMLS,
                rekeyRequired: false,
                deviceIds: [deviceID],
                commitSequence: 0,
                commitDigest: digest,
                acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            )
        }
    }

    func setDiscoverHandler(_ handler: @escaping @Sendable () async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery) {
        discoverHandler = handler
    }
    func setListHandler(_ handler: @escaping @Sendable (UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage) {
        listHandler = handler
    }
    func setCommitHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted) {
        commitHandler = handler
    }
    func setClaimHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim) {
        claimHandler = handler
    }
    func setRetireHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice) {
        retireHandler = handler
    }
    func setRevokeHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice) {
        revokeHandler = handler
    }
    func setPublishBundleHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle) {
        publishBundleHandler = handler
    }
    func setReadOperationHandler(_ handler: @escaping @Sendable (String, ConfidentialRecordedOperationName, Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome) {
        readOperationHandler = handler
    }
    func setSendHandler(_ handler: @escaping @Sendable (Data, String) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted) {
        sendHandler = handler
    }

    func discoverRoom(organisationId: String, roomId: String, deviceId: String) async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery {
        discoverCalls += 1
        return try await discoverHandler()
    }

    func listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage {
        listCursors.append(after)
        return try await listHandler(after)
    }

    func commitEpoch(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted {
        commitKeys.append(idempotencyKey)
        return try await commitHandler(signedBody, idempotencyKey)
    }

    func claimKeyPackage(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim {
        claimSubmissions.append((idempotencyKey, signedBody))
        return try await claimHandler(signedBody, idempotencyKey)
    }

    func retireRoomDevice(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice {
        retireSubmissions.append((idempotencyKey, signedBody))
        return try await retireHandler(signedBody, idempotencyKey)
    }

    func revokeDevice(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice {
        revokeSubmissions.append((idempotencyKey, signedBody))
        return try await revokeHandler(signedBody, idempotencyKey)
    }

    func publishVerificationBundle(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle {
        publishBundleSubmissions.append((idempotencyKey, signedBody))
        return try await publishBundleHandler(signedBody, idempotencyKey)
    }

    func readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperationName, signedBody: Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome {
        readOperationCalls.append((operationId, operation))
        return try await readOperationHandler(operationId, operation, signedBody)
    }

    func sendApplication(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted {
        sendKeys.append(idempotencyKey)
        return try await sendHandler(signedBody, idempotencyKey)
    }
}

private actor MockRoomEngine: ConfidentialRoomEngine {
    let orgID: String
    let memberID: String
    let roomID: String
    let deviceID: String
    let signer: CryptoKitEd25519RelaySigner

    var epoch: UInt64 = 0
    var pendingCommit: ConfidentialPendingCommit?
    var confirmedSequence: UInt64 = 0
    var stopMark: ConfidentialRoomTerminalStop?
    var absent = false
    var restoreOverride: (@Sendable ([ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult)?
    var joinOverride: (@Sendable (ConfidentialRelayEnvelope) async throws -> Result<UInt64, ConfidentialCoordinatorError>)?
    var ingestResultOverride: (@Sendable (ConfidentialRelayEnvelope) -> ConfidentialIngestResult)?

    private(set) var confirmedIDs: [(String, UInt64)] = []
    private(set) var abortedIDs: [String] = []
    private(set) var rotateCount = 0
    private(set) var addCount = 0
    private(set) var removeTargets: [[String]] = []
    private(set) var signClaimCount = 0
    private(set) var signRevokeTargets: [String] = []
    private(set) var signRetireCalls: [(String, UInt64)] = []
    private(set) var preparedBundleRevisions: [UInt64] = []
    private(set) var ingestedSequences: [UInt64] = []
    var ownMasterKeyBase64Value: String?
    var groupDeviceIdsValue: Set<String>?
    let masterSigner = CryptoKitEd25519RelaySigner()
    let selfSigningSigner = CryptoKitEd25519RelaySigner()

    init(orgID: String, memberID: String, roomID: String, deviceID: String, signer: CryptoKitEd25519RelaySigner) {
        self.orgID = orgID
        self.memberID = memberID
        self.roomID = roomID
        self.deviceID = deviceID
        self.signer = signer
    }

    func setPendingCommit(_ pending: ConfidentialPendingCommit?) { pendingCommit = pending }
    func setEpoch(_ value: UInt64) { epoch = value }
    func setAbsent(_ value: Bool) { absent = value }
    func setRestoreOverride(_ fn: (@Sendable ([ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult)?) { restoreOverride = fn }
    func setJoinOverride(_ fn: (@Sendable (ConfidentialRelayEnvelope) async throws -> Result<UInt64, ConfidentialCoordinatorError>)?) { joinOverride = fn }
    func setIngestOverride(_ fn: (@Sendable (ConfidentialRelayEnvelope) -> ConfidentialIngestResult)?) { ingestResultOverride = fn }
    func setOwnMasterKeyBase64(_ value: String?) { ownMasterKeyBase64Value = value }
    func setGroupDeviceIds(_ value: Set<String>?) { groupDeviceIdsValue = value }

    func readStopMark(roomId: String) async throws -> ConfidentialRoomTerminalStop? { stopMark }
    func sealStop(roomId: String, stop: ConfidentialRoomTerminalStop) async throws { stopMark = stop }

    func restore(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult {
        if let restoreOverride { return try await restoreOverride(roster) }
        if let stopMark { return .refused(.terminal(stopMark)) }
        if absent { return .absent }
        return .state(epoch: epoch, pendingCommit: pendingCommit, confirmedSequence: confirmedSequence)
    }

    func create(roomId: String) async throws -> UInt64 {
        absent = false
        epoch = 0
        return 0
    }

    func join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> Result<UInt64, ConfidentialCoordinatorError> {
        if let joinOverride { return try await joinOverride(welcome) }
        absent = false
        epoch = welcome.epoch
        return .success(welcome.epoch)
    }

    func ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialIngestResult {
        ingestedSequences.append(envelope.sequence)
        if let ingestResultOverride { return ingestResultOverride(envelope) }
        if envelope.kind == .commit {
            epoch = envelope.epoch
            return .ingested(newEpoch: envelope.epoch)
        }
        return .ingested(newEpoch: nil)
    }

    func confirm(roomId: String, pendingCommitId: String, sequence: UInt64) async throws -> UInt64 {
        confirmedIDs.append((pendingCommitId, sequence))
        pendingCommit = nil
        epoch += 1
        confirmedSequence = max(confirmedSequence, sequence)
        return epoch
    }

    func abort(roomId: String, pendingCommitId: String, roster: [ConfidentialRosterEntry]) async throws -> UInt64 {
        abortedIDs.append(pendingCommitId)
        pendingCommit = nil
        return epoch
    }

    func signClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data {
        signClaimCount += 1
        return try ConfidentialRelayStatementBuilder.sign(
            statement: .claimKeyPackage(roomId: roomId, deviceId: deviceID, targetDeviceId: targetDeviceId, epoch: epoch),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        ).body
    }

    func stageAdd(roomId: String, claim: ConfidentialKeyPackageClaim, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        addCount += 1
        let signed = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(
                roomId: roomId,
                deviceId: deviceID,
                epoch: epoch,
                deviceIds: roster.map(\.deviceId),
                ciphertext: Data(repeating: 0xAA, count: 32),
                welcome: Data(repeating: 0xBB, count: 32)
            ),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        )
        let pending = ConfidentialPendingCommit(
            id: UUID().uuidString.lowercased(),
            commitRequestBody: signed.body
        )
        pendingCommit = pending
        return pending
    }

    func stageRemove(roomId: String, targetDeviceIds: [String], roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        removeTargets.append(targetDeviceIds)
        let signed = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(
                roomId: roomId,
                deviceId: deviceID,
                epoch: epoch,
                deviceIds: roster.map(\.deviceId),
                ciphertext: Data(repeating: 0xDD, count: 32),
                welcome: nil
            ),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        )
        let pending = ConfidentialPendingCommit(
            id: UUID().uuidString.lowercased(),
            commitRequestBody: signed.body
        )
        pendingCommit = pending
        return pending
    }

    func signRevokeDevice(targetDeviceId: String) async throws -> Data {
        signRevokeTargets.append(targetDeviceId)
        return try ConfidentialRelayStatementBuilder.sign(
            statement: .revokeDevice(deviceId: deviceID, targetDeviceId: targetDeviceId),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        ).body
    }

    func signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data {
        signRetireCalls.append((targetDeviceId, epoch))
        return try ConfidentialRelayStatementBuilder.sign(
            statement: .retireRoomDevice(roomId: roomId, deviceId: deviceID, targetDeviceId: targetDeviceId, epoch: epoch),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        ).body
    }

    func prepareVerificationBundle(revision: UInt64) async throws -> Data {
        preparedBundleRevisions.append(revision)
        return try ConfidentialRelayStatementBuilder.prepareVerificationBundle(
            deviceId: deviceID,
            revision: revision,
            organisationId: orgID,
            membershipId: memberID,
            masterSigner: masterSigner,
            selfSigningSigner: selfSigningSigner,
            deviceSigner: signer
        ).body
    }

    func ownCrossSigningMasterKeyBase64() async -> String? {
        ownMasterKeyBase64Value
    }

    func currentGroupDeviceIds(roomId: String) async -> Set<String>? {
        groupDeviceIdsValue
    }

    func stageRotate(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        rotateCount += 1
        let signed = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(
                roomId: roomId,
                deviceId: deviceID,
                epoch: epoch,
                deviceIds: roster.map(\.deviceId),
                ciphertext: Data(repeating: 0xCC, count: 32),
                welcome: nil
            ),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        )
        let pending = ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: signed.body)
        pendingCommit = pending
        return pending
    }
}

final class ConfidentialRelayCoordinatorTests: XCTestCase {
    private let orgID = "01950000-0000-7000-8000-0000000000a1"
    private let memberID = "01950000-0000-7000-8000-0000000000a2"
    private let roomID = "01950000-0000-7000-8000-0000000000a3"
    private let deviceID = "01950000-0000-7000-8000-0000000000a4"
    private let targetID = "01950000-0000-7000-8000-0000000000a5"
    private let channelID = "01950000-0000-7000-8000-0000000000a6"
    private let wrongChannelID = "01950000-0000-7000-8000-0000000000a9"
    private let pendingID = "01950000-0000-4000-8000-0000000000f1"
    private let envID1 = "01950000-0000-7000-8000-0000000000e1"
    private let envID2 = "01950000-0000-7000-8000-0000000000e2"
    private let pkgID = "01950000-0000-7000-8000-0000000000d1"

    private let enabledGate = ConfidentialRelayFeatureGate(
        buildChannel: .debug,
        environment: { $0 == "KODERA_E2EE_RELAY_ENABLED" ? "true" : nil }
    )

    private func makeSignedCommit(
        signer: CryptoKitEd25519RelaySigner,
        epoch: UInt64,
        ciphertext: Data = Data(repeating: 0x55, count: 32),
        deviceIds: [String]? = nil,
        claimTargets: [ConfidentialClaimTarget] = []
    ) throws -> (ConfidentialPendingCommit, String) {
        let signed = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(
                roomId: roomID,
                deviceId: deviceID,
                epoch: epoch,
                deviceIds: deviceIds ?? [deviceID],
                ciphertext: ciphertext,
                welcome: nil
            ),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        )
        let digest = SHA256.hash(data: ciphertext).map { String(format: "%02x", $0) }.joined()
        return (ConfidentialPendingCommit(id: pendingID, commitRequestBody: signed.body, claimTargets: claimTargets), digest)
    }

    private func makeFixture(
        gate: ConfidentialRelayFeatureGate? = nil,
        pageBudget: Int = 1_000,
        claimKeys: InMemoryConfidentialClaimKeyStore = InMemoryConfidentialClaimKeyStore(),
        persistenceHook: (any ConfidentialCoordinatorPersistenceHook)? = nil,
        trustStore: (any ConfidentialTrustStore)? = nil,
        onSelfDeviceRevoked: (@Sendable () async throws -> Void)? = nil,
        onGateWaiterEnqueued: (@Sendable () -> Void)? = nil
    ) -> (ConfidentialRelayCoordinator, MockRelayTransport, MockRoomEngine, InMemoryConfidentialClaimKeyStore, CryptoKitEd25519RelaySigner) {
        let signer = CryptoKitEd25519RelaySigner()
        let relay = MockRelayTransport(roomID: roomID, channelID: channelID, deviceID: deviceID)
        let engine = MockRoomEngine(orgID: orgID, memberID: memberID, roomID: roomID, deviceID: deviceID, signer: signer)
        let coordinator = ConfidentialRelayCoordinator(
            organisationId: orgID,
            membershipId: memberID,
            roomId: roomID,
            channelId: channelID,
            deviceId: deviceID,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine,
            featureGate: gate ?? enabledGate,
            claimKeys: claimKeys,
            persistenceHook: persistenceHook,
            trustStore: trustStore,
            onSelfDeviceRevoked: onSelfDeviceRevoked,
            pageBudget: pageBudget,
            onGateWaiterEnqueued: onGateWaiterEnqueued
        )
        return (coordinator, relay, engine, claimKeys, signer)
    }

    private func rosterEntry(_ id: String, key: Data) -> ConfidentialRosterEntry {
        ConfidentialRosterEntry(deviceId: id, publicKey: key, signingKeyBase64: key.base64EncodedString())
    }

    // MARK: - Always-On Tests (Debug + Release)

    func testKRS1TerminalStopWireCodesMatchRustAndWebGoldenBytes() {
        XCTAssertEqual(ConfidentialRoomTerminalStop.reAdmissionRequired.rawValue, 1)
        XCTAssertEqual(ConfidentialRoomTerminalStop.catchUpRequired.rawValue, 2)
        let reAdmissionBytes = Data([0x4B, 0x52, 0x53, 0x31, ConfidentialRoomTerminalStop.reAdmissionRequired.rawValue])
        let catchUpBytes = Data([0x4B, 0x52, 0x53, 0x31, ConfidentialRoomTerminalStop.catchUpRequired.rawValue])
        XCTAssertEqual(reAdmissionBytes, Data([0x4B, 0x52, 0x53, 0x31, 0x01]))
        XCTAssertEqual(catchUpBytes, Data([0x4B, 0x52, 0x53, 0x31, 0x02]))
    }

    func testDisabledFeatureGateRefusesAllCoordinatorOperations() async throws {
        let (coordinator, relay, _, _, signer) = makeFixture(gate: .disabled)
        let (pending, _) = try makeSignedCommit(signer: signer, epoch: 0)

        do { _ = try await coordinator.sync(); XCTFail("Expected relayDisabled") }
        catch let error as ConfidentialCoordinatorError { XCTAssertEqual(error, .relayDisabled) }

        do { try await coordinator.publishPendingCommit(pending); XCTFail("Expected relayDisabled") }
        catch let error as ConfidentialCoordinatorError { XCTAssertEqual(error, .relayDisabled) }

        do { try await coordinator.addDevice(targetDeviceId: targetID); XCTFail("Expected relayDisabled") }
        catch let error as ConfidentialCoordinatorError { XCTAssertEqual(error, .relayDisabled) }

        do { try await coordinator.rotate(); XCTFail("Expected relayDisabled") }
        catch let error as ConfidentialCoordinatorError { XCTAssertEqual(error, .relayDisabled) }

        do { _ = try await coordinator.sendApplication(signedBody: Data("{}".utf8)); XCTFail("Expected relayDisabled") }
        catch let error as ConfidentialCoordinatorError { XCTAssertEqual(error, .relayDisabled) }

        let listCalls = await relay.listCursors.count
        XCTAssertEqual(listCalls, 0)
    }

    func testExpectedKeySettlementNeverDeletesReplacementClaim() async throws {
        let store = InMemoryConfidentialClaimKeyStore()
        let first = try await store.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1) { Data("{\"v\":1}".utf8) }
        let firstUUID = try XCTUnwrap(UUID(uuidString: first.idempotencyKey))
        let wrongUUID = try XCTUnwrap(UUID(uuidString: "01950000-0000-4000-8000-000000000099"))
        // Settle with wrong expectedKey -> must NOT delete `first`
        await store.settle(roomId: roomID, targetDeviceId: targetID, epoch: 1, expectedKey: wrongUUID)
        let stillThere = try await store.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        XCTAssertEqual(stillThere, first)

        // Settle with exact matching expectedKey -> deletes `first`
        await store.settle(roomId: roomID, targetDeviceId: targetID, epoch: 1, expectedKey: firstUUID)
        let gone = try await store.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        XCTAssertNil(gone)

        // Replacement claim inserted under a new key; delayed settlement naming `firstUUID` must NOT delete `second`!
        let second = try await store.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1) { Data("{\"v\":2}".utf8) }
        XCTAssertNotEqual(second.idempotencyKey, first.idempotencyKey)
        await store.settle(roomId: roomID, targetDeviceId: targetID, epoch: 1, expectedKey: firstUUID)
        let preserved = try await store.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        XCTAssertEqual(preserved, second)

        // Pruning epochs below 2 clears epoch 1 while leaving epoch 2 intact.
        let epoch2Claim = try await store.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 2) { Data("{\"v\":3}".utf8) }
        await store.pruneEpochsBelow(roomId: roomID, minEpoch: 2)
        let prunedOld = try await store.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        let keptCurrent = try await store.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 2)
        XCTAssertNil(prunedOld)
        XCTAssertEqual(keptCurrent, epoch2Claim)
    }

    #if !DEBUG
    func testReleaseBuildUnconditionallyDisablesCoordinatorEvenWhenRequested() async throws {
        let gate = ConfidentialRelayFeatureGate(buildChannel: .debug, environment: { _ in "true" })
        XCTAssertFalse(gate.isEnabled)
        XCTAssertEqual(gate.buildChannel, .release)
        let (coordinator, _, _, _, _) = makeFixture(gate: gate)
        do {
            _ = try await coordinator.sync()
            XCTFail("Expected relayDisabled in Release build")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .relayDisabled)
        }
    }
    #endif

    #if DEBUG

    // MARK: - P0/P1-01 & P2-01 Deterministic 3-Operation FIFO Async Serialization (Zero Sleep)

    func testThreeQueuedOperationsSerializeStrictlyInFIFOOrderWithoutInterleaving() async throws {
        let waiterSignal = CountingSignal()
        let (coordinator, relay, engine, _, signer) = makeFixture(
            onGateWaiterEnqueued: { Task { await waiterSignal.signal() } }
        )
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let targetKey = CryptoKitEd25519RelaySigner().publicKey
        let targetEntry = rosterEntry(targetID, key: targetKey)
        let (pending, digest) = try makeSignedCommit(signer: signer, epoch: 1)
        await engine.setEpoch(1)
        await engine.setPendingCommit(pending)

        let op1Barrier = AsyncBarrier()
        final class Trace: @unchecked Sendable {
            let lock = NSLock()
            var events: [String] = []
            var roomEpoch: UInt64 = 1
            var seq: UInt64 = 1
            var commitIndex = 0
            var currentRoster: [ConfidentialRosterEntry]
            init(initial: [ConfidentialRosterEntry]) { self.currentRoster = initial }
            func record(_ event: String) { lock.withLock { events.append(event) } }
        }
        let trace = Trace(initial: [entry])

        await relay.setListHandler { [roomID] _ in
            let (ep, sq, r) = trace.lock.withLock { (trace.roomEpoch, trace.seq, trace.currentRoster) }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: ep, rekeyRequired: false, hasMore: false, nextAfter: sq, devices: r, envelopes: [])
        }
        await relay.setCommitHandler { [envID1] body, _ in
            let index = trace.lock.withLock { trace.commitIndex += 1; return trace.commitIndex }
            if index == 1 {
                trace.record("op1-sync-commit-start")
                await op1Barrier.pause()
                trace.record("op1-sync-commit-end")
                let (newEp, newSeq) = trace.lock.withLock {
                    trace.roomEpoch += 1
                    trace.seq += 1
                    return (trace.roomEpoch, trace.seq)
                }
                return ConfidentialEpochCommitted(epoch: newEp, commitEnvelopeId: envID1, commitSequence: newSeq, headSequence: newSeq, commitSha256: digest)
            }
            let obj = try! StrictJSON.parse(body, byteLimit: 786_432).object!
            let ct = Data(base64Encoded: obj["ciphertext"]!.string!)!
            let d = SHA256.hash(data: ct).map { String(format: "%02x", $0) }.joined()
            if index == 2 {
                trace.record("op2-add-commit")
                let (newEp, newSeq) = trace.lock.withLock {
                    trace.roomEpoch += 1
                    trace.seq += 1
                    trace.currentRoster = [entry, targetEntry]
                    return (trace.roomEpoch, trace.seq)
                }
                return ConfidentialEpochCommitted(epoch: newEp, commitEnvelopeId: envID1, commitSequence: newSeq, headSequence: newSeq, commitSha256: d)
            }
            trace.record("op3-rotate-commit")
            let (newEp, newSeq) = trace.lock.withLock {
                trace.roomEpoch += 1
                trace.seq += 1
                return (trace.roomEpoch, trace.seq)
            }
            return ConfidentialEpochCommitted(epoch: newEp, commitEnvelopeId: envID1, commitSequence: newSeq, headSequence: newSeq, commitSha256: d)
        }
        await relay.setClaimHandler { [pkgID, targetID] _, _ in
            trace.record("op2-add-claim")
            let ep = trace.lock.withLock { trace.roomEpoch }
            return ConfidentialKeyPackageClaim(
                keyPackageId: pkgID,
                deviceId: targetID,
                publicKey: targetKey,
                signingKeyBase64: targetKey.base64EncodedString(),
                keyPackage: Data(repeating: 0x77, count: 32),
                epoch: ep
            )
        }

        // Start op1 (sync), wait deterministically until it suspends inside commit
        let op1 = Task { try await coordinator.sync() }
        await op1Barrier.waitUntilEntered()

        // Enqueue op2 (addDevice), wait deterministically until its waiter is registered on the FIFO gate
        let target = targetID
        let op2 = Task { try await coordinator.addDevice(targetDeviceId: target) }
        await waiterSignal.wait(for: 1)

        // Enqueue op3 (rotate), wait deterministically until its waiter is registered behind op2
        let op3 = Task { try await coordinator.rotate() }
        await waiterSignal.wait(for: 2)

        // Neither op2 nor op3 can have progressed while op1 holds the gate
        XCTAssertEqual(trace.lock.withLock { trace.events }, ["op1-sync-commit-start"])

        await op1Barrier.release()
        let op1Result = try await op1.value
        try await op2.value
        try await op3.value
        XCTAssertTrue(op1Result)

        // Strict FIFO order: op1 -> op2 -> op3, zero interleaving, zero double-confirm, zero aborts
        XCTAssertEqual(
            trace.lock.withLock { trace.events },
            ["op1-sync-commit-start", "op1-sync-commit-end", "op2-add-claim", "op2-add-commit", "op3-rotate-commit"]
        )
        let confirmed = await engine.confirmedIDs
        let aborted = await engine.abortedIDs
        XCTAssertEqual(confirmed.count, 3)
        XCTAssertEqual(confirmed[0].0, pendingID)
        XCTAssertTrue(aborted.isEmpty)
    }

    // MARK: - Task Cancellation Waiting on Gate & During Join

    func testCancelledQueuedOperationThrowsCancellationErrorAndReleasesGate() async throws {
        let waiterSignal = CountingSignal()
        let (coordinator, relay, engine, _, signer) = makeFixture(
            onGateWaiterEnqueued: { Task { await waiterSignal.signal() } }
        )
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        await engine.setEpoch(1)

        let op1Barrier = AsyncBarrier()
        final class State: @unchecked Sendable {
            let lock = NSLock()
            var pausedOnce = false
        }
        let state = State()
        await relay.setListHandler { [roomID] _ in
            let shouldPause = state.lock.withLock {
                if state.pausedOnce { return false }
                state.pausedOnce = true
                return true
            }
            if shouldPause { await op1Barrier.pause() }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
        }

        let op1 = Task { try await coordinator.sync() }
        await op1Barrier.waitUntilEntered()

        let op2 = Task { try await coordinator.sync() }
        await waiterSignal.wait(for: 1)
        op2.cancel()

        await op1Barrier.release()
        _ = try await op1.value

        do {
            _ = try await op2.value
            XCTFail("Expected CancellationError")
        } catch is CancellationError {
            // Expected: NOT misclassified as .storage
        }

        // Gate must remain usable for subsequent operations
        let op3Result = try await coordinator.sync()
        XCTAssertTrue(op3Result)
    }

    func testCancellationDuringEngineJoinThrowsCancellationErrorWithoutHaltingRoom() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        // Older roster-less welcome (welcome.epoch < page.epoch): a real join failure would seal
        // catchUpRequired, whereas task cancellation MUST propagate CancellationError cleanly!
        let welcome = ConfidentialRelayEnvelope(
            id: envID1, kind: .welcome, epoch: 1, sequence: 1,
            senderDeviceId: targetID, ciphertext: Data(repeating: 0xAB, count: 24), roster: nil
        )
        await engine.setAbsent(true)
        await relay.setListHandler { [roomID] after in
            if after == 0 {
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 1,
                    devices: [entry], envelopes: [welcome]
                )
            }
            return ConfidentialEnvelopePage(
                roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: after,
                devices: [entry], envelopes: []
            )
        }

        let joinBarrier = AsyncBarrier()
        await engine.setJoinOverride { _ in
            await joinBarrier.pause()
            try Task.checkCancellation()
            return .success(1)
        }

        let syncTask = Task { try await coordinator.sync() }
        await joinBarrier.waitUntilEntered()
        syncTask.cancel()
        await joinBarrier.release()

        do {
            _ = try await syncTask.value
            XCTFail("Expected CancellationError from cancelled engine.join")
        } catch is CancellationError {
            // Expected
        }

        let snapAfterCancel = await coordinator.snapshot
        XCTAssertNil(snapAfterCancel.terminalStop, "Cancelled join must NOT seal catchUpRequired")
        let engineStop = await engine.stopMark
        XCTAssertNil(engineStop)

        // Room remains recoverable on a subsequent sync
        await engine.setJoinOverride { _ in .success(2) }
        let recovered = try await coordinator.sync()
        XCTAssertTrue(recovered)
        let recoveredSnap = await coordinator.snapshot
        XCTAssertEqual(recoveredSnap.phase, .ready)
    }

    func testPersistenceUnavailableDoesNotAdvanceDurableCursor() async throws {
        let hook = FailingPersistenceHook()
        let (coordinator, relay, engine, _, signer) = makeFixture(persistenceHook: hook)
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let ct = Data(repeating: 0xAA, count: 24)
        let env1 = ConfidentialRelayEnvelope(id: envID1, kind: .application, epoch: 1, sequence: 1, senderDeviceId: deviceID, ciphertext: ct)
        let env2 = ConfidentialRelayEnvelope(id: envID2, kind: .application, epoch: 1, sequence: 2, senderDeviceId: deviceID, ciphertext: ct)
        await engine.setEpoch(1)
        await hook.setReturnUnavailable(true)

        await relay.setListHandler { [roomID] after in
            if after == 0 {
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: true, nextAfter: 1,
                    devices: [entry], envelopes: [env1]
                )
            }
            if after == 1 {
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 2,
                    devices: [entry], envelopes: [env2]
                )
            }
            return ConfidentialEnvelopePage(
                roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: after,
                devices: [entry], envelopes: []
            )
        }

        // Page 1 returns .unavailable (does not advance durableCursor); fail page 2 persistence!
        await engine.setIngestOverride { env in
            if env.sequence == 2 {
                return .refused(.storage)
            }
            return .ingested(newEpoch: nil)
        }

        do {
            _ = try await coordinator.sync()
            XCTFail("Expected storage failure on page 2")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .storage)
        }
        // Because page 1 returned .unavailable, durableCursor stayed at 0 and rollback MUST restore cursor == 0!
        let snapAfterFail = await coordinator.snapshot
        XCTAssertEqual(snapAfterFail.cursor, 0)
    }

    // MARK: - P1-03 Durable Cursor Rollback on Persistence Failure

    func testFailedPersistenceHookRollsBackCursorAndReplaysUncommittedEnvelopes() async throws {
        let hook = FailingPersistenceHook()
        let (coordinator, relay, engine, _, signer) = makeFixture(persistenceHook: hook)
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let ct = Data(repeating: 0xAA, count: 24)
        let env1 = ConfidentialRelayEnvelope(id: envID1, kind: .application, epoch: 1, sequence: 1, senderDeviceId: deviceID, ciphertext: ct)
        let env2 = ConfidentialRelayEnvelope(id: envID2, kind: .application, epoch: 1, sequence: 2, senderDeviceId: deviceID, ciphertext: ct)
        await engine.setEpoch(1)
        await hook.setFailNext(true)

        await relay.setListHandler { [roomID] after in
            if after == 0 {
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 2, devices: [entry], envelopes: [env1, env2])
            }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: after, devices: [entry], envelopes: [])
        }

        // First sync fails inside didAdvanceState -> cursor MUST remain at 0 (not 2!)
        do {
            _ = try await coordinator.sync()
            XCTFail("Expected storage failure from persistenceHook")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .storage)
        }
        let snapAfterFailure = await coordinator.snapshot
        XCTAssertEqual(snapAfterFailure.cursor, 0)

        // Second sync MUST request after=0 again so env1 & env2 are replayed and durably committed!
        let reached = try await coordinator.sync()
        XCTAssertTrue(reached)
        let cursors = await relay.listCursors
        XCTAssertEqual(cursors, [0, 0])
        let snapAfterRecovery = await coordinator.snapshot
        XCTAssertEqual(snapAfterRecovery.cursor, 2)
        let advances = await hook.recordedAdvances
        XCTAssertEqual(advances.count, 1)
        XCTAssertEqual(advances[0].cursor, 2)
    }

    // MARK: - P1-04 & P1-05 Room-to-Channel Binding Across sync() AND publishPendingCommit()

    func testChannelMismatchRefusesBeforeReadingEnvelopesAndBeforePublishPendingCommit() async throws {
        let (coordinator, relay, _, _, signer) = makeFixture()
        let (pending, _) = try makeSignedCommit(signer: signer, epoch: 1)
        let digest = String(repeating: "c", count: 64)
        await relay.setDiscoverHandler { [roomID, wrongChannelID, deviceID] in
            ConfidentialRoomDiscovery(
                roomId: roomID,
                channelId: wrongChannelID,
                epoch: 0,
                algorithm: .openMLS,
                rekeyRequired: false,
                deviceIds: [deviceID],
                commitSequence: 0,
                commitDigest: digest,
                acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            )
        }

        // Direct publishPendingCommit before discovery MUST bind channel and refuse on mismatch
        // with ZERO commitEpoch and ZERO readOperation calls!
        do {
            try await coordinator.publishPendingCommit(pending)
            XCTFail("Expected channelMismatch")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .channelMismatch)
        }
        let commitCalls1 = await relay.commitKeys.count
        let readOpCalls1 = await relay.readOperationCalls.count
        XCTAssertEqual(commitCalls1, 0)
        XCTAssertEqual(readOpCalls1, 0)

        // Subsequent sync stays refused without re-querying discovery or envelopes
        do {
            _ = try await coordinator.sync()
            XCTFail("Expected persistent channelMismatch")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .channelMismatch)
        }
        let listCalls = await relay.listCursors.count
        let discoverCalls = await relay.discoverCalls
        XCTAssertEqual(listCalls, 0)
        XCTAssertEqual(discoverCalls, 1)
    }

    // MARK: - P1-02, P1-4, P2-02 Mismatched Claim & Undecided Commit Claim Preservation

    func testMismatched200ClaimFailsProtocolViolationWithoutRetiringRetainedClaimSlot() async throws {
        let (coordinator, relay, engine, claimKeys, signer) = makeFixture()
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let targetKey = CryptoKitEd25519RelaySigner().publicKey
        await engine.setEpoch(1)

        await relay.setListHandler { [roomID] _ in
            ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
        }
        // Server returns wrong epoch (epoch 99 != requested 1) in a 200 claim response
        await relay.setClaimHandler { [pkgID, targetID] _, _ in
            ConfidentialKeyPackageClaim(
                keyPackageId: pkgID,
                deviceId: targetID,
                publicKey: targetKey,
                signingKeyBase64: targetKey.base64EncodedString(),
                keyPackage: Data(repeating: 0x77, count: 32),
                epoch: 99
            )
        }

        do {
            try await coordinator.addDevice(targetDeviceId: targetID)
            XCTFail("Expected protocolViolation on mismatched 200 claim")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .protocolViolation)
        }
        let retained = try await claimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        XCTAssertNotNil(retained, "Mismatched 200 claim must NOT retire the retained claim slot")
    }

    func testUndecided409Or403CommitRetainsBothStagedCommitAndClaimKey() async throws {
        for status in [409, 403] {
            let (coordinator, relay, engine, claimKeys, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            let targetKey = CryptoKitEd25519RelaySigner().publicKey
            await engine.setEpoch(1)

            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            await relay.setClaimHandler { [pkgID, targetID] _, _ in
                ConfidentialKeyPackageClaim(
                    keyPackageId: pkgID,
                    deviceId: targetID,
                    publicKey: targetKey,
                    signingKeyBase64: targetKey.base64EncodedString(),
                    keyPackage: Data(repeating: 0x77, count: 32),
                    epoch: 1
                )
            }
            await relay.setCommitHandler { _, _ throws(ConfidentialRelayError) in
                let type = status == 403 ? ConfidentialProblemType.forbidden : ConfidentialProblemType.conflict
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: type, status: status))
            }
            await relay.setReadOperationHandler { _, _, _ in
                .unknown(operation: .commit, requestEpoch: 1)
            }

            do {
                try await coordinator.addDevice(targetDeviceId: targetID)
                XCTFail("Expected failure for \(status)")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, status == 403 ? .forbidden : .conflict)
            }

            let stillPending = await engine.pendingCommit
            let aborted = await engine.abortedIDs
            let retained = try await claimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertNotNil(stillPending)
            XCTAssertTrue(aborted.isEmpty)
            XCTAssertNotNil(retained, "Claim key MUST remain retained when commit settlement was undecided for status \(status)")
        }
    }

    func testClaimRetryTransmitsIdenticalVerbatimBytesAndRestoredCommitSettlesClaimSlot() async throws {
        let sharedClaimKeys = InMemoryConfidentialClaimKeyStore()
        let (coordinator1, relay1, engine1, _, signer) = makeFixture(claimKeys: sharedClaimKeys)
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        await engine1.setEpoch(1)

        await relay1.setListHandler { [roomID] after in
            ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: after, devices: [entry], envelopes: [])
        }
        await relay1.setClaimHandler { _, _ throws(ConfidentialRelayError) in
            throw ConfidentialRelayError.transport(.timeout)
        }
        await relay1.setReadOperationHandler { _, _, _ in
            .unknown(operation: .claim, requestEpoch: 1)
        }

        for _ in 0..<2 {
            do {
                try await coordinator1.addDevice(targetDeviceId: targetID)
                XCTFail("Expected network")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .network)
            }
        }
        let submissions = await relay1.claimSubmissions
        let signCalls = await engine1.signClaimCount
        XCTAssertEqual(submissions.count, 2)
        XCTAssertEqual(submissions[0].key, submissions[1].key)
        XCTAssertEqual(submissions[0].body, submissions[1].body)
        XCTAssertEqual(signCalls, 1)

        // Fresh coordinator restores pending commit with targetID claim target and settles on confirm.
        let (coordinator2, relay2, engine2, _, _) = makeFixture(claimKeys: sharedClaimKeys)
        let submittedUUID = try XCTUnwrap(UUID(uuidString: submissions[0].key))
        let (restoredPending, digest) = try makeSignedCommit(
            signer: signer,
            epoch: 1,
            claimTargets: [ConfidentialClaimTarget(targetDeviceId: targetID, expectedKey: submittedUUID)]
        )
        await engine2.setEpoch(1)
        await engine2.setPendingCommit(restoredPending)

        await relay2.setListHandler { [roomID, envID1, deviceID] after in
            if after < 2 {
                let commitEnv = ConfidentialRelayEnvelope(
                    id: envID1,
                    kind: .commit,
                    epoch: 2,
                    sequence: 2,
                    senderDeviceId: deviceID,
                    ciphertext: Data(repeating: 0x22, count: 32),
                    roster: [entry]
                )
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 2, devices: [entry], envelopes: [commitEnv])
            }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: after, devices: [entry], envelopes: [])
        }
        await relay2.setCommitHandler { [envID1] _, _ in
            ConfidentialEpochCommitted(epoch: 2, commitEnvelopeId: envID1, commitSequence: 2, headSequence: 2, commitSha256: digest)
        }

        _ = try await coordinator2.sync()
        let settled = try await sharedClaimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        XCTAssertNil(settled)
    }

    // MARK: - P1-6 & P2-04 Withheld (Parked) Restore Settlement (accepted / refused / unknown)

    func testWithheldRestoreSettlementAcceptedRefusedAndUnknownBranches() async throws {
        let targetKey = CryptoKitEd25519RelaySigner().publicKey
        let targetEntry = rosterEntry(targetID, key: targetKey)

        // 1. Accepted: initial roster has ONLY ownEntry (target NOT present!) -> restore genuinely returns `.withheld` ->
        //    fetches recorded roster via listEnvelopes(after: commitSequence - 1), restores with it, confirms with ZERO commitEpoch calls!
        do {
            let claimKeys = InMemoryConfidentialClaimKeyStore()
            let (coordinator, relay, engine, _, signer) = makeFixture(claimKeys: claimKeys)
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            let recordedRoster = [ownEntry, targetEntry]
            let retainedClaim = try await claimKeys.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1) { Data("{\"epoch\":1}".utf8) }
            let retainedUUID = try XCTUnwrap(UUID(uuidString: retainedClaim.idempotencyKey))
            let boundTargets = [ConfidentialClaimTarget(targetDeviceId: targetID, expectedKey: retainedUUID)]
            let (pending, digest) = try makeSignedCommit(
                signer: signer, epoch: 1, deviceIds: [deviceID, targetID],
                claimTargets: boundTargets
            )
            let parked = ConfidentialParkedCommit(
                id: pending.id, commitRequestBody: pending.commitRequestBody,
                targets: [targetEntry], claimTargets: boundTargets
            )

            await engine.setEpoch(1)
            await engine.setPendingCommit(pending)
            await engine.setRestoreOverride { [engine] roster in
                let currentPending = await engine.pendingCommit
                if currentPending == nil {
                    let ep = await engine.epoch
                    let conf = await engine.confirmedSequence
                    return .state(epoch: ep, pendingCommit: nil, confirmedSequence: conf)
                }
                if roster.contains(where: { $0.deviceId == targetEntry.deviceId }) {
                    return .state(epoch: 1, pendingCommit: currentPending, confirmedSequence: 0)
                }
                return .withheld(epoch: 1, parked: parked)
            }

            let commitEnv = ConfidentialRelayEnvelope(
                id: envID1, kind: .commit, epoch: 2, sequence: 5,
                senderDeviceId: deviceID, ciphertext: Data(repeating: 0x55, count: 32), roster: recordedRoster
            )
            await relay.setListHandler { [roomID] after in
                if after < 5 {
                    return ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 5, devices: [ownEntry], envelopes: [commitEnv])
                }
                // Wire-valid empty page: nextAfter == after
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: after, devices: [ownEntry], envelopes: [])
            }
            await relay.setReadOperationHandler { _, _, _ in
                .acceptedCommit(requestEpoch: 1, roomEpoch: 2, epoch: 2, commitSequence: 5, commitSha256: digest)
            }

            let reached = try await coordinator.sync()
            XCTAssertTrue(reached)
            let confirmed = await engine.confirmedIDs
            let commitCalls = await relay.commitKeys.count
            let listCursors = await relay.listCursors
            XCTAssertEqual(confirmed.count, 1)
            XCTAssertEqual(confirmed[0].0, pending.id)
            XCTAssertEqual(confirmed[0].1, 5)
            XCTAssertEqual(commitCalls, 0, "Accepted withheld commit MUST confirm without re-POSTing commitEpoch")
            XCTAssertTrue(listCursors.contains(4), "Must query listEnvelopes(after: commitSequence - 1) for recorded roster")
            let remainingClaim = try await claimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertNil(remainingClaim)
        }

        // 2. Refused: aborts by parked ID, settles target claim, throws .conflict
        do {
            let claimKeys = InMemoryConfidentialClaimKeyStore()
            let (coordinator, relay, engine, _, signer) = makeFixture(claimKeys: claimKeys)
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            let retainedClaim = try await claimKeys.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1) { Data("{\"epoch\":1}".utf8) }
            let retainedUUID = try XCTUnwrap(UUID(uuidString: retainedClaim.idempotencyKey))
            let boundTargets = [ConfidentialClaimTarget(targetDeviceId: targetID, expectedKey: retainedUUID)]
            let (pending, _) = try makeSignedCommit(
                signer: signer, epoch: 1, deviceIds: [deviceID, targetID],
                claimTargets: boundTargets
            )
            let parked = ConfidentialParkedCommit(
                id: pending.id, commitRequestBody: pending.commitRequestBody,
                targets: [targetEntry], claimTargets: boundTargets
            )

            await engine.setRestoreOverride { _ in .withheld(epoch: 1, parked: parked) }
            await relay.setListHandler { [roomID] after in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: after, devices: [ownEntry], envelopes: [])
            }
            await relay.setReadOperationHandler { _, _, _ in
                .refused(operation: .commit, requestEpoch: 1, roomEpoch: 1, status: 409)
            }

            do {
                _ = try await coordinator.sync()
                XCTFail("Expected conflict")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let aborted = await engine.abortedIDs
            XCTAssertEqual(aborted, [pending.id])
            let remainingClaim = try await claimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertNil(remainingClaim)
        }

        // 3. Unknown: verifies target's accepted claim via readOperation + re-claim, restores with widened roster, and publishes!
        do {
            let claimKeys = InMemoryConfidentialClaimKeyStore()
            let (coordinator, relay, engine, _, signer) = makeFixture(claimKeys: claimKeys)
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            let retainedClaim = try await claimKeys.retainClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1) { [orgID, memberID, roomID, deviceID, targetID] in
                try ConfidentialRelayStatementBuilder.sign(
                    statement: .claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: targetID, epoch: 1),
                    organisationId: orgID, membershipId: memberID, signer: signer
                ).body
            }
            let retainedUUID = try XCTUnwrap(UUID(uuidString: retainedClaim.idempotencyKey))
            let boundTargets = [ConfidentialClaimTarget(targetDeviceId: targetID, expectedKey: retainedUUID)]
            let (pending, digest) = try makeSignedCommit(
                signer: signer, epoch: 1, deviceIds: [deviceID, targetID],
                claimTargets: boundTargets
            )
            let parked = ConfidentialParkedCommit(
                id: pending.id, commitRequestBody: pending.commitRequestBody,
                targets: [targetEntry], claimTargets: boundTargets
            )

            final class State: @unchecked Sendable {
                let lock = NSLock()
                var committed = false
            }
            let state = State()
            await engine.setEpoch(1)
            await engine.setRestoreOverride { roster in
                if state.lock.withLock({ state.committed }) {
                    return .state(epoch: 2, pendingCommit: nil, confirmedSequence: 3)
                }
                if roster.contains(where: { $0.deviceId == targetEntry.deviceId }) {
                    return .state(epoch: 1, pendingCommit: pending, confirmedSequence: 0)
                }
                return .withheld(epoch: 1, parked: parked)
            }
            let committedEnv = ConfidentialRelayEnvelope(
                id: envID1, kind: .commit, epoch: 2, sequence: 3,
                senderDeviceId: deviceID, ciphertext: Data(repeating: 0x55, count: 32), roster: [ownEntry, targetEntry]
            )
            await relay.setListHandler { [roomID] after in
                let done = state.lock.withLock { state.committed }
                if done && after < 3 {
                    return ConfidentialEnvelopePage(
                        roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 3,
                        devices: [ownEntry, targetEntry], envelopes: [committedEnv]
                    )
                }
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
            await relay.setReadOperationHandler { [pkgID, targetID] _, op, _ in
                if op == .commitEpoch {
                    return .unknown(operation: .commit, requestEpoch: 1)
                }
                return .acceptedClaim(requestEpoch: 1, roomEpoch: 1, epoch: 1, targetDeviceId: targetID, keyPackageId: pkgID)
            }
            await relay.setClaimHandler { [pkgID, targetID] _, _ in
                ConfidentialKeyPackageClaim(
                    keyPackageId: pkgID,
                    deviceId: targetID,
                    publicKey: targetKey,
                    signingKeyBase64: targetKey.base64EncodedString(),
                    keyPackage: Data(repeating: 0x77, count: 32),
                    epoch: 1
                )
            }
            await relay.setCommitHandler { [envID1] _, _ in
                state.lock.withLock { state.committed = true }
                return ConfidentialEpochCommitted(epoch: 2, commitEnvelopeId: envID1, commitSequence: 3, headSequence: 3, commitSha256: digest)
            }

            let reached = try await coordinator.sync()
            XCTAssertTrue(reached)
            let confirmed = await engine.confirmedIDs
            XCTAssertEqual(confirmed.count, 1)
            XCTAssertEqual(confirmed[0].0, pending.id)
            let remainingClaim = try await claimKeys.retainedClaim(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertNil(remainingClaim)
        }
    }

    // MARK: - P1-1 Plain Catch Engine Error Reset & Throwing Join Catch-Up Halt

    func testUntypedEngineErrorResetsOpenedAndPhaseAndThrowingJoinHaltsCatchUpRequired() async throws {
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setRestoreOverride { _ in throw UntypedEngineFailure() }
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected storage error")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .storage)
            }
            let snap = await coordinator.snapshot
            XCTAssertEqual(snap.phase, .error(.storage))
        }

        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setAbsent(true)
            await engine.setJoinOverride { _ in throw UntypedEngineFailure() }
            let oldWelcomeNoRoster = ConfidentialRelayEnvelope(
                id: envID1, kind: .welcome, epoch: 1, sequence: 2,
                senderDeviceId: targetID, ciphertext: Data(repeating: 0xAA, count: 24), roster: nil
            )
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 3, rekeyRequired: false, hasMore: false, nextAfter: 2, devices: [entry], envelopes: [oldWelcomeNoRoster])
            }
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected catchUpRequired")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .terminal(.catchUpRequired))
            }
            let stopMark = await engine.stopMark
            XCTAssertEqual(stopMark, .catchUpRequired)
        }
    }

    // MARK: - P2-01 Incomplete Drain Clears Ready Phase

    func testIncompleteDrainClearsReadyPhaseAndBlocksSend() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        await engine.setEpoch(2)

        final class State: @unchecked Sendable {
            let lock = NSLock()
            var lagging = false
        }
        let state = State()
        await relay.setListHandler { [roomID] _ in
            let ep: UInt64 = state.lock.withLock { state.lagging ? 1 : 2 }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: ep, rekeyRequired: false, hasMore: false, nextAfter: 2, devices: [entry], envelopes: [])
        }

        let first = try await coordinator.sync()
        XCTAssertTrue(first)
        let snap1 = await coordinator.snapshot
        XCTAssertEqual(snap1.phase, .ready)

        state.lock.withLock { state.lagging = true }
        let second = try await coordinator.sync()
        XCTAssertFalse(second)
        let snap2 = await coordinator.snapshot
        XCTAssertNotEqual(snap2.phase, .ready)

        do {
            _ = try await coordinator.sendApplication(signedBody: Data("{\"ok\":true}".utf8))
            XCTFail("Expected notReady after incomplete drain")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .notReady)
        }
    }

    // MARK: - Staged-Commit Loop (NEVER-ABORT-ON-UNKNOWN)

    func testStagedCommit201MatchingDigestConfirmsImmediatelyWithoutReadOperation() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let (pending, digest) = try makeSignedCommit(signer: signer, epoch: 2)
        await engine.setEpoch(2)
        await engine.setPendingCommit(pending)

        await relay.setCommitHandler { [envID1] _, _ in
            ConfidentialEpochCommitted(epoch: 3, commitEnvelopeId: envID1, commitSequence: 10, headSequence: 10, commitSha256: digest)
        }

        try await coordinator.publishPendingCommit(pending)
        let confirmed = await engine.confirmedIDs
        let aborted = await engine.abortedIDs
        let readCalls = await relay.readOperationCalls
        XCTAssertEqual(confirmed.count, 1)
        XCTAssertEqual(confirmed[0].0, pendingID)
        XCTAssertEqual(confirmed[0].1, 10)
        XCTAssertTrue(aborted.isEmpty)
        XCTAssertTrue(readCalls.isEmpty)
    }

    func testStagedCommit201DigestMismatchFallsBackToReadOperationAndNeverAbortsOnUnknown() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let (pending, _) = try makeSignedCommit(signer: signer, epoch: 2)
        await engine.setEpoch(2)
        await engine.setPendingCommit(pending)

        let wrongDigest = String(repeating: "0", count: 64)
        await relay.setCommitHandler { [envID1] _, _ in
            ConfidentialEpochCommitted(epoch: 3, commitEnvelopeId: envID1, commitSequence: 10, headSequence: 10, commitSha256: wrongDigest)
        }
        await relay.setReadOperationHandler { _, _, _ in
            .unknown(operation: .commit, requestEpoch: 2)
        }

        do {
            try await coordinator.publishPendingCommit(pending)
            XCTFail("Expected network error on mismatch + unknown")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .network)
        }
        let confirmed = await engine.confirmedIDs
        let aborted = await engine.abortedIDs
        let stillPending = await engine.pendingCommit
        let readCalls = await relay.readOperationCalls
        XCTAssertTrue(confirmed.isEmpty)
        XCTAssertTrue(aborted.isEmpty)
        XCTAssertEqual(stillPending?.id, pendingID)
        XCTAssertEqual(readCalls.count, 1)
    }

    func testStagedCommitNeverAbortsOn404Unknown429OperationCap503OrTransportError() async throws {
        let failureCases: [(ConfidentialRelayError, ConfidentialOperationOutcome?, ConfidentialCoordinatorError)] = [
            (.transport(.timeout), .unknown(operation: .commit, requestEpoch: 2), .network),
            (.problem(ConfidentialProblem(type: ConfidentialProblemType.operationCap, status: 429, retryAfterSeconds: 5)),
             .unknown(operation: .commit, requestEpoch: 2), .operationCap),
            (.problem(ConfidentialProblem(type: ConfidentialProblemType.serviceUnavailable, status: 503, retryAfterSeconds: 9)),
             nil, .serviceUnavailable(retryAfterSeconds: 9)),
            (.transport(.offline), nil, .network),
            (.problem(ConfidentialProblem(type: ConfidentialProblemType.conflict, status: 409)),
             .superseded(operation: .commit, requestEpoch: 2, roomEpoch: 2), .conflict),
        ]

        for (commitError, readOutcome, expectedError) in failureCases {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let (pending, _) = try makeSignedCommit(signer: signer, epoch: 2)
            await engine.setEpoch(2)
            await engine.setPendingCommit(pending)

            await relay.setCommitHandler { _, _ throws(ConfidentialRelayError) in throw commitError }
            await relay.setReadOperationHandler { _, _, _ throws(ConfidentialRelayError) in
                if let readOutcome { return readOutcome }
                throw commitError
            }

            do {
                try await coordinator.publishPendingCommit(pending)
                XCTFail("Expected \(expectedError)")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, expectedError)
            }
            let aborted = await engine.abortedIDs
            let stillPending = await engine.pendingCommit
            XCTAssertTrue(aborted.isEmpty, "MUST NEVER abort for \(commitError)")
            XCTAssertEqual(stillPending?.id, pendingID)
        }
    }

    func testStagedCommitAbortsOnRefused409Refused403AndSupersededPastEpoch() async throws {
        for (status, outcome, expected) in [
            (409, ConfidentialOperationOutcome.refused(operation: .commit, requestEpoch: 2, roomEpoch: 2, status: 409), ConfidentialCoordinatorError.conflict),
            (403, ConfidentialOperationOutcome.refused(operation: .commit, requestEpoch: 2, roomEpoch: 2, status: 403), ConfidentialCoordinatorError.forbidden),
            (409, ConfidentialOperationOutcome.superseded(operation: .commit, requestEpoch: 2, roomEpoch: 3), ConfidentialCoordinatorError.conflict),
        ] {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let (pending, _) = try makeSignedCommit(signer: signer, epoch: 2)
            await engine.setEpoch(2)
            await engine.setPendingCommit(pending)
            await relay.setCommitHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.conflict, status: status))
            }
            await relay.setReadOperationHandler { _, _, _ in outcome }
            do {
                try await coordinator.publishPendingCommit(pending)
                XCTFail("Expected \(expected)")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, expected)
            }
            let aborted = await engine.abortedIDs
            XCTAssertEqual(aborted, [pendingID])
        }
    }

    // MARK: - Epoch Feed Pagination, Re-Admission, Catch-Up & MustReach

    func testMultiPageDrainAndMustReachFreshReread() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let ct = Data(repeating: 0xAA, count: 24)
        let (pending, digest) = try makeSignedCommit(signer: signer, epoch: 0, ciphertext: ct)
        await engine.setPendingCommit(pending)

        final class Counter: @unchecked Sendable {
            let lock = NSLock()
            var listCalls = 0
            func next() -> Int { lock.withLock { listCalls += 1; return listCalls } }
        }
        let counter = Counter()

        await relay.setCommitHandler { [envID1] _, _ in
            ConfidentialEpochCommitted(epoch: 1, commitEnvelopeId: envID1, commitSequence: 2, headSequence: 2, commitSha256: digest)
        }
        await relay.setListHandler { [roomID, deviceID, envID1, envID2] _ in
            let call = counter.next()
            if call == 1 {
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 0, rekeyRequired: false, hasMore: false, nextAfter: 0, devices: [entry], envelopes: [])
            } else if call == 2 {
                let env1 = ConfidentialRelayEnvelope(id: envID1, kind: .application, epoch: 0, sequence: 1, senderDeviceId: deviceID, ciphertext: ct)
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: true, nextAfter: 1, devices: [entry], envelopes: [env1])
            } else if call == 3 {
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            } else {
                let env2 = ConfidentialRelayEnvelope(id: envID2, kind: .commit, epoch: 1, sequence: 2, senderDeviceId: deviceID, ciphertext: ct, roster: [entry])
                return ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 2, devices: [entry], envelopes: [env2])
            }
        }

        let reached = try await coordinator.sync()
        XCTAssertTrue(reached)
        let snap = await coordinator.snapshot
        XCTAssertEqual(snap.phase, .ready)
        XCTAssertEqual(snap.cursor, 2)
        XCTAssertEqual(snap.mustReach, 2)
        let listCursors = await relay.listCursors
        XCTAssertEqual(listCursors, [0, 0, 1, 1])
    }

    func testReAdmissionRequiredAndCatchUpRequiredHaltPermanently() async throws {
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            let welcome = ConfidentialRelayEnvelope(
                id: envID1, kind: .welcome, epoch: 2, sequence: 5,
                senderDeviceId: targetID, ciphertext: Data(repeating: 0xAA, count: 24), roster: [entry]
            )
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: false, hasMore: false, nextAfter: 5, devices: [entry], envelopes: [welcome])
            }
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected reAdmissionRequired")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .terminal(.reAdmissionRequired))
            }
            let stopMark = await engine.stopMark
            XCTAssertEqual(stopMark, .reAdmissionRequired)
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected terminal stop")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .terminal(.reAdmissionRequired))
            }
            let listCount = await relay.listCursors.count
            XCTAssertEqual(listCount, 1)
        }

        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            await engine.setIngestOverride { _ in .refused(.protocolViolation) }
            let oldCommitNoRoster = ConfidentialRelayEnvelope(
                id: envID1, kind: .commit, epoch: 2, sequence: 5,
                senderDeviceId: targetID, ciphertext: Data(repeating: 0xAA, count: 24), roster: nil
            )
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 3, rekeyRequired: false, hasMore: false, nextAfter: 5, devices: [entry], envelopes: [oldCommitNoRoster])
            }
            do {
                _ = try await coordinator.sync()
                XCTFail("Expected catchUpRequired")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .terminal(.catchUpRequired))
            }
            let stopMark = await engine.stopMark
            XCTAssertEqual(stopMark, .catchUpRequired)
        }
    }

    // MARK: - Bounded 410 Package-Unavailable Recovery

    func testTyped410TriggersSingleRotateAndSecondClaimSucceeds() async throws {
        let (coordinator, relay, engine, claimKeys, signer) = makeFixture()
        let entry = rosterEntry(deviceID, key: signer.publicKey)
        let targetKey = CryptoKitEd25519RelaySigner().publicKey

        final class State: @unchecked Sendable {
            let lock = NSLock()
            var roomEpoch: UInt64 = 1
            var seq: UInt64 = 1
            var claims = 0
        }
        let state = State()

        await relay.setListHandler { [roomID] _ in
            let (ep, sq) = state.lock.withLock { (state.roomEpoch, state.seq) }
            return ConfidentialEnvelopePage(roomId: roomID, epoch: ep, rekeyRequired: false, hasMore: false, nextAfter: sq, devices: [entry], envelopes: [])
        }
        await relay.setClaimHandler { [pkgID, targetID] _, _ throws(ConfidentialRelayError) in
            let attempt = state.lock.withLock { state.claims += 1; return state.claims }
            if attempt == 1 {
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.packageUnavailable, status: 410))
            }
            let ep = state.lock.withLock { state.roomEpoch }
            return ConfidentialKeyPackageClaim(
                keyPackageId: pkgID,
                deviceId: targetID,
                publicKey: targetKey,
                signingKeyBase64: targetKey.base64EncodedString(),
                keyPackage: Data(repeating: 0x77, count: 32),
                epoch: ep
            )
        }
        await relay.setCommitHandler { [envID1] body, _ in
            let obj = try! StrictJSON.parse(body, byteLimit: 786_432).object!
            let ct = Data(base64Encoded: obj["ciphertext"]!.string!)!
            let digest = SHA256.hash(data: ct).map { String(format: "%02x", $0) }.joined()
            let (newEp, newSeq) = state.lock.withLock {
                state.roomEpoch += 1
                state.seq += 1
                return (state.roomEpoch, state.seq)
            }
            return ConfidentialEpochCommitted(epoch: newEp, commitEnvelopeId: envID1, commitSequence: newSeq, headSequence: newSeq, commitSha256: digest)
        }

        await engine.setEpoch(1)
        try await coordinator.addDevice(targetDeviceId: targetID)

        let rotateCount = await engine.rotateCount
        let addCount = await engine.addCount
        let claimKeyList = await relay.claimKeys
        XCTAssertEqual(rotateCount, 1)
        XCTAssertEqual(addCount, 1)
        XCTAssertEqual(claimKeyList.count, 2)
        XCTAssertNotEqual(claimKeyList[0], claimKeyList[1])
        let keyAt1 = await claimKeys.retainedKey(roomId: roomID, targetDeviceId: targetID, epoch: 1)
        let keyAt2 = await claimKeys.retainedKey(roomId: roomID, targetDeviceId: targetID, epoch: 2)
        XCTAssertNil(keyAt1)
        XCTAssertNil(keyAt2)
    }

    func testGeneric410DoesNotTriggerRotateAndSecondTyped410FailsConflictWithoutSecondRotate() async throws {
        do {
            let (coordinator, relay, engine, claimKeys, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            await relay.setClaimHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.httpStatus(status: 410, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
            }
            await relay.setReadOperationHandler { _, _, _ in
                .unknown(operation: .claim, requestEpoch: 1)
            }
            do {
                try await coordinator.addDevice(targetDeviceId: targetID)
                XCTFail("Expected network error on generic 410")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .network)
            }
            let rotateCount = await engine.rotateCount
            let retained = await claimKeys.retainedKey(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertEqual(rotateCount, 0)
            XCTAssertNotNil(retained)
        }

        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            final class State: @unchecked Sendable {
                let lock = NSLock()
                var ep: UInt64 = 1
                var seq: UInt64 = 1
            }
            let state = State()
            await relay.setListHandler { [roomID] _ in
                let (ep, sq) = state.lock.withLock { (state.ep, state.seq) }
                return ConfidentialEnvelopePage(roomId: roomID, epoch: ep, rekeyRequired: false, hasMore: false, nextAfter: sq, devices: [entry], envelopes: [])
            }
            await relay.setClaimHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.packageUnavailable, status: 410))
            }
            await relay.setCommitHandler { [envID1] body, _ in
                let obj = try! StrictJSON.parse(body, byteLimit: 786_432).object!
                let ct = Data(base64Encoded: obj["ciphertext"]!.string!)!
                let digest = SHA256.hash(data: ct).map { String(format: "%02x", $0) }.joined()
                let (newEp, newSeq) = state.lock.withLock { state.ep += 1; state.seq += 1; return (state.ep, state.seq) }
                return ConfidentialEpochCommitted(epoch: newEp, commitEnvelopeId: envID1, commitSequence: newSeq, headSequence: newSeq, commitSha256: digest)
            }
            do {
                try await coordinator.addDevice(targetDeviceId: targetID)
                XCTFail("Expected conflict on 2nd typed 410")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let rotateCount = await engine.rotateCount
            let claimCount = await relay.claimKeys.count
            XCTAssertEqual(rotateCount, 1)
            XCTAssertEqual(claimCount, 2)
        }

        do {
            let (coordinator, relay, engine, claimKeys, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            await relay.setClaimHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.notFound, status: 404))
            }
            do {
                try await coordinator.addDevice(targetDeviceId: targetID)
                XCTFail("Expected deviceUnavailable")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .deviceUnavailable)
            }
            let retained = await claimKeys.retainedKey(roomId: roomID, targetDeviceId: targetID, epoch: 1)
            XCTAssertNil(retained)
        }
    }

    // MARK: - Application Send Retry

    func testApplicationSendRetainsSingleIdempotencyKeyAcrossTransientErrorsAndStopsOnTerminalErrors() async throws {
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            _ = try await coordinator.sync()

            final class Counter: @unchecked Sendable {
                let lock = NSLock()
                var attempts = 0
                func next() -> Int { lock.withLock { attempts += 1; return attempts } }
            }
            let counter = Counter()
            await relay.setSendHandler { [envID1] _, _ throws(ConfidentialRelayError) in
                let n = counter.next()
                if n < 3 { throw ConfidentialRelayError.transport(.timeout) }
                return ConfidentialEnvelopeAccepted(envelopeId: envID1, sequence: 7, epoch: 1)
            }
            let accepted = try await coordinator.sendApplication(signedBody: Data("{\"ok\":true}".utf8))
            XCTAssertEqual(accepted.sequence, 7)
            let keys = await relay.sendKeys
            XCTAssertEqual(keys.count, 3)
            XCTAssertEqual(Set(keys).count, 1)
        }

        // Stops immediately on 4xx (403/409), 503, protocolViolation, and payloadTooLarge
        for terminalError in [
            ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.forbidden, status: 403)),
            ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.conflict, status: 409)),
            ConfidentialRelayError.problem(ConfidentialProblem(type: ConfidentialProblemType.serviceUnavailable, status: 503, retryAfterSeconds: 4)),
            ConfidentialRelayError.protocolViolation,
            ConfidentialRelayError.payloadTooLarge,
        ] {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let entry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(1)
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [entry], envelopes: [])
            }
            _ = try await coordinator.sync()
            await relay.setSendHandler { _, _ throws(ConfidentialRelayError) in throw terminalError }
            do {
                _ = try await coordinator.sendApplication(signedBody: Data("{\"ok\":true}".utf8))
                XCTFail("Expected immediate failure")
            } catch {}
            let keys = await relay.sendKeys
            XCTAssertEqual(keys.count, 1, "Must stop immediately on \(terminalError)")
        }
    }

    // MARK: - G-08: Remove, Retire, Rekey, Revoke & G-09: Verification Bundle / Trust Pinning

    func testRemoveDeviceDrainsStagesRemoveAndNeverAbortsOnUnknown() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
        let targetSigner = CryptoKitEd25519RelaySigner()
        let targetEntry = rosterEntry(targetID, key: targetSigner.publicKey)
        await engine.setEpoch(2)
        await relay.setListHandler { [roomID] _ in
            ConfidentialEnvelopePage(
                roomId: roomID, epoch: 2, rekeyRequired: true,
                hasMore: false, nextAfter: 5, devices: [ownEntry, targetEntry], envelopes: []
            )
        }
        // First attempt: 500 + readOperation == .unknown -> MUST NOT abort staged commit.
        await relay.setCommitHandler { _, _ throws(ConfidentialRelayError) in
            throw ConfidentialRelayError.httpStatus(status: 500, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
        }
        await relay.setReadOperationHandler { _, op, _ in
            .unknown(operation: op.kind, requestEpoch: 2)
        }

        do {
            try await coordinator.removeDevice(targetDeviceId: targetID)
            XCTFail("Expected network error on unknown commit outcome")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .network)
        }
        let aborted = await engine.abortedIDs
        let removeTargets = await engine.removeTargets
        XCTAssertTrue(aborted.isEmpty, "NEVER abort staged remove commit on unknown outcome")
        XCTAssertEqual(removeTargets, [[targetID]])

        // Self-removal must be refused with .invalidInput.
        do {
            try await coordinator.removeDevice(targetDeviceId: deviceID)
            XCTFail("Self removeDevice must be refused")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .invalidInput)
        }
    }

    func testRetireParticipantFailsClosedAndLatchesRekeyUntilLocalEpochAdvances() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
        let targetSigner = CryptoKitEd25519RelaySigner()
        let targetEntry = rosterEntry(targetID, key: targetSigner.publicKey)
        await engine.setEpoch(2)

        final class ServerState: @unchecked Sendable {
            let lock = NSLock()
            var pageEpoch: UInt64 = 2
            var rekeyRequired = false
            var commitEnvelope: ConfidentialRelayEnvelope?
        }
        let serverState = ServerState()
        await relay.setListHandler { [roomID, serverState] _ in
            let snap = serverState.lock.withLock { (serverState.pageEpoch, serverState.rekeyRequired, serverState.commitEnvelope) }
            return ConfidentialEnvelopePage(
                roomId: roomID, epoch: snap.0, rekeyRequired: snap.1,
                hasMore: false, nextAfter: snap.2?.sequence ?? 5,
                devices: [ownEntry, targetEntry], envelopes: snap.2.map { [$0] } ?? []
            )
        }

        // 1. Server returns rekeyRequired == false -> fail-closed protocolViolation.
        await relay.setRetireHandler { _, _ in
            ConfidentialRetiredDevice(epoch: 2, rekeyRequired: false)
        }
        do {
            _ = try await coordinator.retireParticipant(targetDeviceId: targetID)
            XCTFail("retireParticipant must fail closed if server returns rekeyRequired == false")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .protocolViolation)
        }

        // 1b. Server returns mismatched epoch / deviceId / roomId -> fail-closed protocolViolation.
        await relay.setRetireHandler { _, _ in
            ConfidentialRetiredDevice(epoch: 99, rekeyRequired: true)
        }
        do {
            _ = try await coordinator.retireParticipant(targetDeviceId: targetID)
            XCTFail("retireParticipant must reject mismatched epoch")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .protocolViolation)
        }
        await relay.setRetireHandler { [deviceID] _, _ in
            ConfidentialRetiredDevice(epoch: 2, rekeyRequired: true, deviceId: deviceID)
        }
        do {
            _ = try await coordinator.retireParticipant(targetDeviceId: targetID)
            XCTFail("retireParticipant must reject mismatched deviceId")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .protocolViolation)
        }

        // 2. Server returns rekeyRequired == true -> latches rekeyPinnedAtEpoch = 2.
        await relay.setRetireHandler { _, _ in
            ConfidentialRetiredDevice(epoch: 2, rekeyRequired: true)
        }
        let retired = try await coordinator.retireParticipant(targetDeviceId: targetID)
        XCTAssertTrue(retired.rekeyRequired)
        var snap = await coordinator.snapshot
        XCTAssertTrue(snap.rekeyRequired)

        // 3. Same-epoch poll returning server rekeyRequired == false MUST keep rekeyRequired == true!
        _ = try await coordinator.sync()
        snap = await coordinator.snapshot
        XCTAssertTrue(snap.rekeyRequired, "Latch must hold rekeyRequired across same-epoch polls")

        // 4. Server discovery/page showing higher epoch 3 WITHOUT local engine committing epoch 3 MUST STILL hold rekeyRequired == true!
        serverState.lock.withLock {
            serverState.pageEpoch = 3
            serverState.rekeyRequired = false
        }
        await relay.setDiscoverHandler { [roomID, channelID, deviceID] in
            ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 3, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID], commitSequence: 6,
                commitDigest: String(repeating: "b", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            )
        }
        let trustWhileLocalStuck = try await coordinator.refreshDeviceTrust()
        XCTAssertTrue(trustWhileLocalStuck.rekeyRequired, "Server-only epoch advance must NOT release local rekey latch")
        snap = await coordinator.snapshot
        XCTAssertTrue(snap.rekeyRequired)

        // 5. Once local engine ingests & commits epoch 3 (> pinnedEpoch 2), latch releases!
        serverState.lock.withLock {
            serverState.commitEnvelope = ConfidentialRelayEnvelope(
                id: envID1, kind: .commit, epoch: 3, sequence: 6,
                senderDeviceId: deviceID, ciphertext: Data(repeating: 0xEE, count: 32), roster: [ownEntry]
            )
        }
        _ = try await coordinator.sync()
        snap = await coordinator.snapshot
        XCTAssertEqual(snap.localEpoch, 3)
        XCTAssertFalse(snap.rekeyRequired, "Rekey latch releases only after local engine epoch strictly exceeds pinnedEpoch")
    }

    func testRekeyRoomFailsClosedWithoutMembershipEvidenceRemovesStaleAndRotatesOnlyWhenClean() async throws {
        // 1. currentGroupDeviceIds == nil -> FAIL CLOSED even when explicitRemoveDeviceIds is non-empty!
        //    Also missing self in currentGroupDeviceIds fails closed, and self in explicitRemoveDeviceIds throws .invalidInput.
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(2)
            await engine.setGroupDeviceIds(nil)
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(roomId: roomID, epoch: 2, rekeyRequired: true, hasMore: false, nextAfter: 5, devices: [ownEntry], envelopes: [])
            }
            await relay.setDiscoverHandler { [roomID, channelID, deviceID] in
                ConfidentialRoomDiscovery(
                    roomId: roomID, channelId: channelID, epoch: 2, algorithm: .openMLS,
                    rekeyRequired: true, deviceIds: [deviceID], commitSequence: 5,
                    commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                    verificationBundles: []
                )
            }
            do {
                try await coordinator.rekeyRoom()
                XCTFail("rekeyRoom must fail closed when local MLS membership evidence is nil")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .notReady)
            }
            do {
                try await coordinator.rekeyRoom(explicitRemoveDeviceIds: [targetID])
                XCTFail("rekeyRoom must fail closed unconditionally when currentGroupDeviceIds is nil")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .notReady)
            }
            await engine.setGroupDeviceIds([targetID]) // excludes own deviceId
            do {
                try await coordinator.rekeyRoom(explicitRemoveDeviceIds: [targetID])
                XCTFail("rekeyRoom must fail closed when currentGroupDeviceIds omits own device")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .notReady)
            }
            do {
                try await coordinator.rekeyRoom(explicitRemoveDeviceIds: [deviceID])
                XCTFail("rekeyRoom must reject own deviceId in explicitRemoveDeviceIds with .invalidInput")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .invalidInput)
            }
            let rotates = await engine.rotateCount
            let removes = await engine.removeTargets
            XCTAssertEqual(rotates, 0, "Must NEVER silently rotate when currentGroupDeviceIds is nil or omits self")
            XCTAssertTrue(removes.isEmpty)
        }

        // 2. Stale MLS member (targetID in local group, absent from fresh discovery) -> calls stageRemove (NOT stageRotate).
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            let targetEntry = rosterEntry(targetID, key: CryptoKitEd25519RelaySigner().publicKey)
            await engine.setEpoch(2)
            await engine.setGroupDeviceIds([deviceID, targetID])
            final class EpochBox: @unchecked Sendable {
                let lock = NSLock()
                var epoch: UInt64 = 2
                var rekey = true
            }
            let box = EpochBox()
            await relay.setListHandler { [roomID, box] _ in
                let s = box.lock.withLock { (box.epoch, box.rekey) }
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: s.0, rekeyRequired: s.1,
                    hasMore: false, nextAfter: s.0 == 2 ? 5 : 6,
                    devices: s.0 == 2 ? [ownEntry, targetEntry] : [ownEntry], envelopes: []
                )
            }
            await relay.setDiscoverHandler { [roomID, channelID, deviceID] in
                ConfidentialRoomDiscovery(
                    roomId: roomID, channelId: channelID, epoch: 2, algorithm: .openMLS,
                    rekeyRequired: true, deviceIds: [deviceID], commitSequence: 5,
                    commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                    verificationBundles: []
                )
            }
            let expectedDigest = SHA256.hash(data: Data(repeating: 0xDD, count: 32)).map { String(format: "%02x", $0) }.joined()
            await relay.setCommitHandler { [envID1, deviceID, box] _, _ in
                box.lock.withLock { box.epoch = 3; box.rekey = false }
                return ConfidentialEpochCommitted(
                    epoch: 3, commitEnvelopeId: envID1, commitSequence: 6, headSequence: 6,
                    deviceIds: [deviceID], commitSha256: expectedDigest
                )
            }

            try await coordinator.rekeyRoom()
            let removes = await engine.removeTargets
            let rotates = await engine.rotateCount
            XCTAssertEqual(removes, [[targetID]])
            XCTAssertEqual(rotates, 0)
            let snap = await coordinator.snapshot
            XCTAssertEqual(snap.localEpoch, 3)
            XCTAssertFalse(snap.rekeyRequired)
        }

        // 3. currentGroupDeviceIds non-nil AND no stale members -> calls stageRotate.
        do {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(2)
            await engine.setGroupDeviceIds([deviceID])
            final class EpochBox: @unchecked Sendable {
                let lock = NSLock()
                var epoch: UInt64 = 2
                var rekey = true
            }
            let box = EpochBox()
            await relay.setListHandler { [roomID, box] _ in
                let s = box.lock.withLock { (box.epoch, box.rekey) }
                return ConfidentialEnvelopePage(
                    roomId: roomID, epoch: s.0, rekeyRequired: s.1,
                    hasMore: false, nextAfter: s.0 == 2 ? 5 : 6, devices: [ownEntry], envelopes: []
                )
            }
            await relay.setDiscoverHandler { [roomID, channelID, deviceID, box] in
                let s = box.lock.withLock { (box.epoch, box.rekey) }
                return ConfidentialRoomDiscovery(
                    roomId: roomID, channelId: channelID, epoch: s.0, algorithm: .openMLS,
                    rekeyRequired: s.1, deviceIds: [deviceID], commitSequence: 5,
                    commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                    verificationBundles: []
                )
            }
            let expectedDigest = SHA256.hash(data: Data(repeating: 0xCC, count: 32)).map { String(format: "%02x", $0) }.joined()
            await relay.setCommitHandler { [envID1, deviceID, box] _, _ in
                box.lock.withLock { box.epoch = 3; box.rekey = false }
                return ConfidentialEpochCommitted(
                    epoch: 3, commitEnvelopeId: envID1, commitSequence: 6, headSequence: 6,
                    deviceIds: [deviceID], commitSha256: expectedDigest
                )
            }

            try await coordinator.rekeyRoom()
            let removes = await engine.removeTargets
            let rotates = await engine.rotateCount
            XCTAssertTrue(removes.isEmpty)
            XCTAssertEqual(rotates, 1)
        }
    }

    func testSelfRevokeLocksCoordinatorWipesTrustStoreAndPropagatesTeardownFailure() async throws {
        // 1. Clean self-revoke wipes ONLY the revoked scope, invokes callback, and locks coordinator.
        do {
            let trustStore = InMemoryConfidentialTrustStore()
            let scope = try ConfidentialTrustScope(organisationId: orgID, membershipId: memberID, ownDeviceId: deviceID)
            let otherScope = try ConfidentialTrustScope(
                organisationId: "01950000-0000-7000-8000-0000000000ff",
                membershipId: memberID,
                ownDeviceId: deviceID
            )
            let keyB64 = Data(repeating: 0x42, count: 32).base64EncodedString()
            try await trustStore.pin(deviceId: targetID, masterKeyBase64: keyB64, scope: scope)
            try await trustStore.pin(deviceId: targetID, masterKeyBase64: keyB64, scope: otherScope)

            let callbackFlag = CountingSignal()
            let (coordinator, relay, _, _, _) = makeFixture(
                trustStore: trustStore,
                onSelfDeviceRevoked: { await callbackFlag.signal() }
            )
            await relay.setRevokeHandler { [deviceID] _, _ in
                ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
            }

            let revoked = try await coordinator.revokeDevice(targetDeviceId: deviceID)
            XCTAssertEqual(revoked.deviceId, deviceID)
            await callbackFlag.wait(for: 1)
            let remainingPins = try await trustStore.pinnedMasterKeys(for: scope)
            let otherPins = try await trustStore.pinnedMasterKeys(for: otherScope)
            XCTAssertTrue(remainingPins.isEmpty)
            XCTAssertEqual(otherPins, [targetID: keyB64], "Self-revoke must wipe only the revoked scope on a shared trust store")

            // Subsequent operations MUST be fenced with .authorityInvalidated.
            do {
                _ = try await coordinator.sync()
                XCTFail("Locked coordinator must refuse subsequent operations")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .authorityInvalidated)
            }
        }

        // 2. Missing teardown callback (onSelfDeviceRevoked == nil) MUST fail loudly with .storage AND stay locked!
        do {
            let (coordinator, relay, _, _, _) = makeFixture(onSelfDeviceRevoked: nil)
            await relay.setRevokeHandler { [deviceID] _, _ in
                ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
            }
            do {
                _ = try await coordinator.revokeDevice(targetDeviceId: deviceID)
                XCTFail("Self-revoke without teardown capability must fail loudly with .selfRevokedWipeFailed")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .selfRevokedWipeFailed)
                XCTAssertEqual(
                    ConfidentialDeviceActionResult.fromRevokeError(error),
                    .selfRevokedWithWipeFailure(.storage)
                )
            }
            do {
                _ = try await coordinator.sync()
                XCTFail("Coordinator must stay locked when teardown capability was absent")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .authorityInvalidated)
            }
        }

        // 3. Teardown callback throws -> NEVER report success; keep coordinator locked and throw .selfRevokedWipeFailed!
        do {
            let trustStore = InMemoryConfidentialTrustStore()
            let (coordinator, relay, _, _, _) = makeFixture(
                trustStore: trustStore,
                onSelfDeviceRevoked: { throw UntypedEngineFailure() }
            )
            await relay.setRevokeHandler { [deviceID] _, _ in
                ConfidentialRevokedDevice(deviceId: deviceID, revoked: true)
            }

            do {
                _ = try await coordinator.revokeDevice(targetDeviceId: deviceID)
                XCTFail("Self-revoke must throw .selfRevokedWipeFailed when teardown fails")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .selfRevokedWipeFailed)
                XCTAssertEqual(
                    ConfidentialDeviceActionResult.fromRevokeError(error),
                    .selfRevokedWithWipeFailure(.storage)
                )
            }
            // Coordinator MUST remain locked even after teardown failure.
            do {
                _ = try await coordinator.sync()
                XCTFail("Coordinator must stay locked after failed teardown")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .authorityInvalidated)
            }
        }
    }

    func testPublishOwnVerificationBundleBounded409RetryAndStrictValidation() async throws {
        // 1. Single bounded 409 retry with strictly increasing X-Kodera-Next-Verification-Revision succeeds.
        do {
            let (coordinator, relay, engine, _, _) = makeFixture()
            final class Counter: @unchecked Sendable {
                let lock = NSLock()
                var attempts = 0
            }
            let counter = Counter()
            await relay.setPublishBundleHandler { [deviceID, counter] _, _ throws(ConfidentialRelayError) in
                let attempt = counter.lock.withLock { counter.attempts += 1; return counter.attempts }
                if attempt == 1 {
                    throw ConfidentialRelayError.problem(ConfidentialProblem(
                        type: ConfidentialProblemType.conflict, status: 409, nextVerificationRevision: 5
                    ))
                }
                return ConfidentialPublishedVerificationBundle(deviceId: deviceID, revision: 5)
            }

            let published = try await coordinator.publishOwnVerificationBundle()
            XCTAssertEqual(published.revision, 5)
            let revisions = await engine.preparedBundleRevisions
            XCTAssertEqual(revisions, [1, 5])

            // Next publish starts from ownKnownRevision + 1 = 6.
            await relay.setPublishBundleHandler { [deviceID] _, _ in
                ConfidentialPublishedVerificationBundle(deviceId: deviceID, revision: 6)
            }
            let nextPublished = try await coordinator.publishOwnVerificationBundle()
            XCTAssertEqual(nextPublished.revision, 6)
        }

        // 2. Non-increasing nextVerificationRevision fails closed without retrying.
        do {
            let (coordinator, relay, engine, _, _) = makeFixture()
            await relay.setPublishBundleHandler { _, _ throws(ConfidentialRelayError) in
                throw ConfidentialRelayError.problem(ConfidentialProblem(
                    type: ConfidentialProblemType.conflict, status: 409, nextVerificationRevision: 3
                ))
            }
            do {
                _ = try await coordinator.publishOwnVerificationBundle(startingRevision: 3)
                XCTFail("Non-increasing nextVerificationRevision must fail closed")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let revisions = await engine.preparedBundleRevisions
            XCTAssertEqual(revisions, [3], "Must not retry when next revision is not strictly greater")
        }

        // 3. Second 409 fails closed (single retry cap).
        do {
            let (coordinator, relay, engine, _, _) = makeFixture()
            final class Counter: @unchecked Sendable {
                let lock = NSLock()
                var attempts = 0
            }
            let counter = Counter()
            await relay.setPublishBundleHandler { [counter] _, _ throws(ConfidentialRelayError) in
                let attempt = counter.lock.withLock { counter.attempts += 1; return counter.attempts }
                throw ConfidentialRelayError.problem(ConfidentialProblem(
                    type: ConfidentialProblemType.conflict, status: 409, nextVerificationRevision: UInt64(attempt + 1)
                ))
            }
            do {
                _ = try await coordinator.publishOwnVerificationBundle()
                XCTFail("Second 409 must fail closed")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let revisions = await engine.preparedBundleRevisions
            XCTAssertEqual(revisions, [1, 2])
        }
    }

    func testPinDeviceToctouDefenseAndTrustStoreReadErrorPropagation() async throws {
        let trustStore = InMemoryConfidentialTrustStore()
        let (coordinator, relay, engine, _, signer) = makeFixture(trustStore: trustStore)

        let peerDeviceSigner = CryptoKitEd25519RelaySigner()
        let peerMasterA = CryptoKitEd25519RelaySigner()
        let peerMasterB = CryptoKitEd25519RelaySigner()
        let peerSelfSigning = CryptoKitEd25519RelaySigner()

        func makeSignedBundle(
            deviceId: String,
            master: CryptoKitEd25519RelaySigner,
            selfSigning: CryptoKitEd25519RelaySigner,
            device: CryptoKitEd25519RelaySigner,
            revision: UInt64
        ) throws -> ConfidentialDiscoveredVerificationBundle {
            let mB64 = master.publicKey.base64EncodedString()
            let sB64 = selfSigning.publicKey.base64EncodedString()
            let dB64 = device.publicKey.base64EncodedString()
            let crossStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: orgID, membershipId: memberID, deviceId: deviceId, revision: revision,
                masterKeyBase64: mB64, selfSigningKeyBase64: sB64, signingKeyBase64: dB64, purpose: "self-signing-key"
            )
            let devStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: orgID, membershipId: memberID, deviceId: deviceId, revision: revision,
                masterKeyBase64: mB64, selfSigningKeyBase64: sB64, signingKeyBase64: dB64, purpose: "device-verification"
            )
            return ConfidentialDiscoveredVerificationBundle(
                deviceId: deviceId, revision: revision,
                masterKeyBase64: mB64, selfSigningKeyBase64: sB64,
                crossSigningSignatureBase64: try master.sign(preimage: crossStmt).base64EncodedString(),
                deviceSignatureBase64: try selfSigning.sign(preimage: devStmt).base64EncodedString(),
                signatureBase64: try device.sign(preimage: Data("sig".utf8)).base64EncodedString(),
                signingKeyBase64: dB64, membershipId: memberID
            )
        }

        let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
        let peerEntry = rosterEntry(targetID, key: peerDeviceSigner.publicKey)
        let ownBundle = try makeSignedBundle(
            deviceId: deviceID, master: engine.masterSigner,
            selfSigning: engine.selfSigningSigner, device: signer, revision: 1
        )
        let peerBundleA = try makeSignedBundle(
            deviceId: targetID, master: peerMasterA,
            selfSigning: peerSelfSigning, device: peerDeviceSigner, revision: 1
        )
        let peerBundleB = try makeSignedBundle(
            deviceId: targetID, master: peerMasterB,
            selfSigning: peerSelfSigning, device: peerDeviceSigner, revision: 2
        )

        await engine.setEpoch(1)
        await engine.setOwnMasterKeyBase64(engine.masterSigner.publicKey.base64EncodedString())
        await relay.setListHandler { [roomID] _ in
            ConfidentialEnvelopePage(
                roomId: roomID, epoch: 1, rekeyRequired: false,
                hasMore: false, nextAfter: 1, devices: [ownEntry, peerEntry], envelopes: []
            )
        }
        await relay.setDiscoverHandler { [roomID, channelID, deviceID, targetID] in
            ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 1, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID, targetID], commitSequence: 1,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: [ownBundle, peerBundleA]
            )
        }
        _ = try await coordinator.sync()

        // Peer rotates key to peerBundleB BEFORE user taps "Mark verified" with peerBundleA's masterKey -> TOCTOU rejected!
        await relay.setDiscoverHandler { [roomID, channelID, deviceID, targetID] in
            ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 1, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID, targetID], commitSequence: 1,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: [ownBundle, peerBundleB]
            )
        }
        do {
            _ = try await coordinator.pinDevice(
                targetDeviceId: targetID,
                expectedMasterKeyBase64: peerMasterA.publicKey.base64EncodedString()
            )
            XCTFail("TOCTOU pin against rotated master key must fail with .conflict")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .conflict)
        }

        // Pinning with fresh matching peerBundleB masterKey succeeds and lifts verificationLevel to .verified.
        let pinnedTrust = try await coordinator.pinDevice(
            targetDeviceId: targetID,
            expectedMasterKeyBase64: peerMasterB.publicKey.base64EncodedString()
        )
        XCTAssertEqual(pinnedTrust.verificationLevel, .verified)
        XCTAssertEqual(pinnedTrust.devices.first(where: { $0.deviceId == targetID })?.status, .verified)

        // Discovery epoch mismatch (server ahead of local MLS epoch 1 -> epoch 2) MUST fail closed:
        // refreshDeviceTrust MUST NOT return .verified and pinDevice MUST refuse with .conflict!
        await relay.setDiscoverHandler { [roomID, channelID, deviceID, targetID] in
            ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 2, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID, targetID], commitSequence: 2,
                commitDigest: String(repeating: "b", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: [ownBundle, peerBundleB]
            )
        }
        let mismatchedEpochTrust = try await coordinator.refreshDeviceTrust()
        XCTAssertEqual(mismatchedEpochTrust.verificationLevel, .unverified, "Epoch-mismatched discovery must never classify .verified")
        do {
            _ = try await coordinator.pinDevice(
                targetDeviceId: targetID,
                expectedMasterKeyBase64: peerMasterB.publicKey.base64EncodedString()
            )
            XCTFail("pinDevice must fail closed with .conflict when discovery epoch differs from local epoch")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .conflict)
        }

        // Trust store read failure MUST propagate .storage (NEVER silently downgrade .keyChanged).
        await trustStore.setFailureInjection(read: true)
        do {
            _ = try await coordinator.refreshDeviceTrust()
            XCTFail("Trust store read error must propagate .storage")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .storage)
        }
        await trustStore.setFailureInjection(read: false)
    }

    func testHttp401MapsToUnauthorised() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
        await engine.setEpoch(1)
        await relay.setListHandler { [roomID] _ in
            ConfidentialEnvelopePage(roomId: roomID, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1, devices: [ownEntry], envelopes: [])
        }
        await relay.setRevokeHandler { _, _ throws(ConfidentialRelayError) in
            throw ConfidentialRelayError.httpStatus(status: 401, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
        }
        do {
            _ = try await coordinator.revokeDevice(targetDeviceId: targetID)
            XCTFail("Expected .unauthorised on HTTP 401")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .unauthorised)
        }
    }

    func testDiscoveryNeverClearsExistingRekeyRequiredFlag() async throws {
        let (coordinator, relay, engine, _, signer) = makeFixture()
        let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
        await engine.setEpoch(2)
        // Server feed sets rekeyRequired = true (without local retireParticipant call).
        await relay.setListHandler { [roomID] _ in
            ConfidentialEnvelopePage(
                roomId: roomID, epoch: 2, rekeyRequired: true,
                hasMore: false, nextAfter: 5, devices: [ownEntry], envelopes: []
            )
        }
        _ = try await coordinator.sync()
        var snap = await coordinator.snapshot
        XCTAssertTrue(snap.rekeyRequired)

        // Discovery returns rekeyRequired = false -> MUST NOT clear existing rekeyRequired!
        await relay.setDiscoverHandler { [roomID, channelID, deviceID] in
            ConfidentialRoomDiscovery(
                roomId: roomID, channelId: channelID, epoch: 2, algorithm: .openMLS,
                rekeyRequired: false, deviceIds: [deviceID], commitSequence: 5,
                commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                verificationBundles: []
            )
        }
        let refreshed = try await coordinator.refreshDeviceTrust()
        XCTAssertTrue(refreshed.rekeyRequired, "Discovery must never clear an existing rekeyRequired flag")
        snap = await coordinator.snapshot
        XCTAssertTrue(snap.rekeyRequired, "Coordinator rekeyRequired must remain true after discovery")
    }

    func testRekeyRoomRejectsMismatchedDiscoveryEpochBeforeStaging() async throws {
        for badDiscoveryEpoch in [UInt64(1), UInt64(3)] {
            let (coordinator, relay, engine, _, signer) = makeFixture()
            let ownEntry = rosterEntry(deviceID, key: signer.publicKey)
            await engine.setEpoch(2)
            await engine.setGroupDeviceIds([deviceID])
            await relay.setListHandler { [roomID] _ in
                ConfidentialEnvelopePage(
                    roomId: roomID, epoch: 2, rekeyRequired: true,
                    hasMore: false, nextAfter: 5, devices: [ownEntry], envelopes: []
                )
            }
            await relay.setDiscoverHandler { [roomID, channelID, deviceID] in
                ConfidentialRoomDiscovery(
                    roomId: roomID, channelId: channelID, epoch: badDiscoveryEpoch, algorithm: .openMLS,
                    rekeyRequired: true, deviceIds: [deviceID], commitSequence: 5,
                    commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
                    verificationBundles: []
                )
            }
            do {
                try await coordinator.rekeyRoom()
                XCTFail("rekeyRoom must reject discovery.epoch (\(badDiscoveryEpoch)) != head (2) with .conflict")
            } catch let error as ConfidentialCoordinatorError {
                XCTAssertEqual(error, .conflict)
            }
            let removes = await engine.removeTargets
            let rotates = await engine.rotateCount
            XCTAssertTrue(removes.isEmpty, "Must not stageRemove when discovery.epoch != head")
            XCTAssertEqual(rotates, 0, "Must not stageRotate when discovery.epoch != head")
        }
    }
    #endif
}
