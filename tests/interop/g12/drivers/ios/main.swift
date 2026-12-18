import CommonCrypto
import CryptoKit
import Darwin
import Foundation
import KoderaClient
import KoderaCrypto
import KoderaDomain

// MARK: - Helpers

enum DriverError: Error, CustomStringConvertible {
    case message(String)
    case typed(code: String, message: String)

    var description: String {
        switch self {
        case let .message(msg): return msg
        case let .typed(code, msg): return "\(code): \(msg)"
        }
    }
}

private func sha256Data(_ data: Data) -> Data {
    Data(SHA256.hash(data: data))
}

private func sha256Hex(_ data: Data) -> String {
    sha256Data(data).map { String(format: "%02x", $0) }.joined()
}

private func hexEncode(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

private func hexDecode(_ hex: String) throws -> Data {
    let chars = Array(hex.utf8)
    guard chars.count % 2 == 0 else { throw DriverError.message("invalid hex length") }
    var out = Data(capacity: chars.count / 2)
    for idx in stride(from: 0, to: chars.count, by: 2) {
        guard let hi = hexNibble(chars[idx]), let lo = hexNibble(chars[idx + 1]) else {
            throw DriverError.message("invalid hex digit")
        }
        out.append((hi << 4) | lo)
    }
    return out
}

private func hexNibble(_ c: UInt8) -> UInt8? {
    switch c {
    case 48...57: return c - 48
    case 97...102: return c - 87
    case 65...70: return c - 55
    default: return nil
    }
}

private func randomBytes(_ count: Int) -> Data {
    var bytes = [UInt8](repeating: 0, count: count)
    arc4random_buf(&bytes, count)
    return Data(bytes)
}

private func canonicalUUID() -> String {
    UUID().uuidString.lowercased()
}

/// Exact Apple CommonCrypto PBKDF2-HMAC-SHA-512 matching `ConfidentialPbkdf2.swift`.
private func pbkdf2Sha512(passphrase: String, salt: Data, iterations: Int) throws -> Data {
    let passwordData = try Kvkb1.validatePassphrase(passphrase)
    var password = Array(passwordData)
    defer {
        password.withUnsafeMutableBytes { raw in
            if let base = raw.baseAddress { _ = memset_s(base, raw.count, 0, raw.count) }
        }
    }
    var derived = [UInt8](repeating: 0, count: 32)
    let status = password.withUnsafeBufferPointer { passBuf in
        passBuf.withMemoryRebound(to: Int8.self) { pass in
            salt.withUnsafeBytes { saltBytes in
                CCKeyDerivationPBKDF(
                    CCPBKDFAlgorithm(kCCPBKDF2),
                    pass.baseAddress,
                    pass.count,
                    saltBytes.bindMemory(to: UInt8.self).baseAddress,
                    saltBytes.count,
                    CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA512),
                    UInt32(iterations),
                    &derived,
                    derived.count
                )
            }
        }
    }
    guard status == kCCSuccess else {
        throw DriverError.message("CCKeyDerivationPBKDF failed with status \(status)")
    }
    return Data(derived)
}

/// Builds an exact `KDH1` DeviceHttpRecord matching `packages/kodera-rs/src/device_http_record.rs`.
private func buildKdh1(
    recordId: String,
    accountId: String,
    organisationId: String,
    membershipId: String,
    publicKeyHex: String,
    nativeGeneration: UInt64,
    sealedDevice: Data,
    admissionOpId: String,
    admissionBodySha256: String,
    deviceId: String,
    admissionResponseSha256: String
) -> Data {
    let sealedSha = sha256Hex(sealedDevice)
    let json = "{\"version\":1,\"recordId\":\"\(recordId)\",\"scope\":[\"\(accountId)\",\"\(organisationId)\",\"\(membershipId)\",\"\(publicKeyHex)\"],\"nativeGeneration\":\(nativeGeneration),\"sealedSha256\":\"\(sealedSha)\",\"admission\":{\"operationId\":\"\(admissionOpId)\",\"bodySha256\":\"\(admissionBodySha256)\",\"deviceId\":\"\(deviceId)\",\"responseSha256\":\"\(admissionResponseSha256)\"},\"pending\":null,\"publication\":null}"
    let jsonBytes = Data(json.utf8)
    var out = Data(capacity: 8 + jsonBytes.count)
    out.append(contentsOf: "KDH1".utf8)
    var lenBE = UInt32(jsonBytes.count).bigEndian
    withUnsafeBytes(of: &lenBE) { out.append(contentsOf: $0) }
    out.append(jsonBytes)
    return out
}

// MARK: - Static Bearer Token Provider

private final class StaticTokenProvider: AccessTokenProvider, @unchecked Sendable {
    private let token: String

    init(_ token: String) {
        self.token = token
    }

    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        _ = forceRefresh
        return AccessToken(value: token, session: 1)
    }

    func signOut() async throws(SessionNotWiped) {}

    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        _ = session
    }
}

// MARK: - Disk-Backed HostVaultCallback

struct PersistedVaultMeta: Codable {
    var vaultId: String
    var accountId: String
    var orgId: String
    var membershipId: String
    var deviceId: String
    var publicKeyHex: String
    var nativeGeneration: UInt64
    var hostGeneration: UInt64
    var recordId: String
    var admissionOpId: String
    var admissionBodySha256: String
    var admissionResponseSha256: String
    var roomId: String?
    var roomEpoch: UInt64
    var roomGeneration: UInt64
    var marksGeneration: UInt64
    var roomCursor: UInt64
    var pendingSends: [PersistedPendingSend]
}

struct PersistedPendingSend: Codable {
    var id: String
    var ciphertextB64: String
}

final class DiskRoomHost: HostVaultCallback, @unchecked Sendable {
    private let lock = NSLock()
    let vaultDir: URL
    var meta: PersistedVaultMeta
    var roster: [FfiRosterEntry] = []
    var feedEnvelopes: [FfiFeedEnvelope] = []
    var feedHead: UInt64 = 0
    var feedAtHead: Bool = true
    var feedPageId: String = canonicalUUID()
    var lastPin: FfiHistoryPin? = nil

    init(vaultDir: URL, meta: PersistedVaultMeta) {
        self.vaultDir = vaultDir
        self.meta = meta
    }

    func updateFeed(roster: [FfiRosterEntry], envelopes: [FfiFeedEnvelope], head: UInt64, atHead: Bool) {
        lock.lock()
        defer { lock.unlock() }
        self.roster = roster
        self.feedEnvelopes = envelopes
        self.feedHead = head
        self.feedAtHead = atHead
        self.feedPageId = canonicalUUID()
    }

    func persistMeta() throws {
        let data = try JSONEncoder().encode(meta)
        try writeAtomic(data, to: vaultDir.appendingPathComponent("meta.json"))
    }

    private func writeAtomic(_ data: Data, to url: URL) throws {
        try data.write(to: url, options: .atomic)
    }

    func checkCurrent() throws -> Bool {
        true
    }

    func fetchRoster() throws -> [FfiRosterEntry] {
        lock.lock()
        defer { lock.unlock() }
        return roster
    }

    func fetchFeedPage(afterSequence: UInt64) throws -> FfiFeedPage {
        lock.lock()
        defer { lock.unlock() }
        let filtered = feedEnvelopes.filter { $0.sequence > afterSequence }
        return FfiFeedPage(
            pageId: feedPageId,
            after: afterSequence,
            head: max(feedHead, afterSequence),
            atHead: feedAtHead,
            envelopes: filtered,
            stagedCommit: nil
        )
    }

    func pinHistory(pin: FfiHistoryPin) throws {
        lock.lock()
        defer { lock.unlock() }
        lastPin = pin
        try writeAtomic(pin.sealedHistory, to: vaultDir.appendingPathComponent("room_history.bin"))
    }

    func verifyHistoryPin(pin: FfiHistoryPin, ack: FfiCasAcknowledgement) throws -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return pin.checkpointSha256 == ack.checkpointSha256
    }

    func compareAndSwapInitialRoom(req: FfiInitialRoomCasRequest) throws -> FfiCasOutcome {
        lock.lock()
        defer { lock.unlock() }
        if meta.roomGeneration != req.room.expectedRoomGeneration
            || meta.marksGeneration != req.room.expectedMarksGeneration
        {
            return .conflict
        }
        try writeAtomic(req.sealedDevice, to: vaultDir.appendingPathComponent("kdv1.bin"))
        try writeAtomic(req.deviceHttpRecord, to: vaultDir.appendingPathComponent("kdh1.bin"))
        try writeAtomic(req.room.checkpoint, to: vaultDir.appendingPathComponent("room_checkpoint.bin"))
        try writeAtomic(req.room.marks, to: vaultDir.appendingPathComponent("room_marks.bin"))
        if let pin = req.room.historyPin {
            try writeAtomic(pin.sealedHistory, to: vaultDir.appendingPathComponent("room_history.bin"))
        }
        meta.nativeGeneration = req.deviceNativeGeneration
        meta.hostGeneration = req.deviceHostGeneration
        meta.roomId = req.scope.roomId
        meta.roomEpoch = req.room.epoch
        meta.roomGeneration = req.room.roomGeneration
        meta.marksGeneration = req.room.marksGeneration
        meta.roomCursor = req.room.cursor
        meta.pendingSends = req.room.pendingSends.map {
            PersistedPendingSend(id: $0.id, ciphertextB64: $0.ciphertext.base64EncodedString())
        }
        try persistMeta()

        let ack = FfiCasAcknowledgement(
            roomGeneration: req.room.roomGeneration,
            marksGeneration: req.room.marksGeneration,
            checkpointSha256: sha256Data(req.room.checkpoint),
            marksSha256: sha256Data(req.room.marks),
            pendingSends: req.room.pendingSends.map {
                FfiPendingDigest(id: $0.id, digest: sha256Data($0.ciphertext))
            },
            device: FfiDeviceAcknowledgement(
                hostGeneration: req.deviceHostGeneration,
                nativeGeneration: req.deviceNativeGeneration,
                checkpointSha256: sha256Data(req.sealedDevice),
                httpRecordSha256: sha256Data(req.deviceHttpRecord)
            )
        )
        return .committed(acknowledgement: ack)
    }

    func compareAndSwapRoom(req: FfiRoomCasRequest) throws -> FfiCasOutcome {
        lock.lock()
        defer { lock.unlock() }
        if meta.roomGeneration != req.expectedRoomGeneration
            || meta.marksGeneration != req.expectedMarksGeneration
        {
            return .conflict
        }
        try writeAtomic(req.checkpoint, to: vaultDir.appendingPathComponent("room_checkpoint.bin"))
        try writeAtomic(req.marks, to: vaultDir.appendingPathComponent("room_marks.bin"))
        if let pin = req.historyPin {
            try writeAtomic(pin.sealedHistory, to: vaultDir.appendingPathComponent("room_history.bin"))
        }
        meta.roomEpoch = req.epoch
        meta.roomGeneration = req.roomGeneration
        meta.marksGeneration = req.marksGeneration
        meta.roomCursor = req.cursor
        meta.pendingSends = req.pendingSends.map {
            PersistedPendingSend(id: $0.id, ciphertextB64: $0.ciphertext.base64EncodedString())
        }
        try persistMeta()

        let ack = FfiCasAcknowledgement(
            roomGeneration: req.roomGeneration,
            marksGeneration: req.marksGeneration,
            checkpointSha256: sha256Data(req.checkpoint),
            marksSha256: sha256Data(req.marks),
            pendingSends: req.pendingSends.map {
                FfiPendingDigest(id: $0.id, digest: sha256Data($0.ciphertext))
            },
            device: nil
        )
        return .committed(acknowledgement: ack)
    }
}

// MARK: - Session State

final class IosDriverSession {
    var origin: String = ""
    var organisationId: String = ""
    var accountId: String = ""
    var membershipId: String = ""
    var bearerToken: String = ""
    var vaultDir: URL = URL(fileURLWithPath: "/tmp")
    var client: ConfidentialRelayClient?
    var device: ConfidentialDevice?
    var room: ConfidentialRoomActor?
    var host: DiskRoomHost?
    var masterKey: Data = Data()
    var securityCode: [String] = []

    func makeClient(origin: String, bearerToken: String) throws -> ConfidentialRelayClient {
        let requester = try CoreRequester(
            coreApiOrigin: origin,
            loopback: .admitForDevelopment,
            tokens: StaticTokenProvider(bearerToken)
        )
        let gate = ConfidentialRelayFeatureGate(
            buildChannel: .debug,
            environment: { $0 == ConfidentialRelayFeatureGate.environmentVariable ? "true" : nil }
        )
        return ConfidentialRelayClient(requester: requester, featureGate: gate)
    }

    func initDevice(_ req: [String: Any]) async throws -> [String: Any] {
        guard let origin = req["origin"] as? String,
              let orgId = req["organisationId"] as? String,
              let accountId = req["accountId"] as? String,
              let membershipId = req["membershipId"] as? String,
              let bearerToken = req["bearerToken"] as? String,
              let vaultDirPath = req["vaultDir"] as? String
        else {
            throw DriverError.message("missing init_device fields")
        }
        let displayName = (req["displayName"] as? String) ?? "ios-device"
        let dirURL = URL(fileURLWithPath: vaultDirPath, isDirectory: true)
        try FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)

        self.origin = origin
        self.organisationId = orgId
        self.accountId = accountId
        self.membershipId = membershipId
        self.bearerToken = bearerToken
        self.vaultDir = dirURL

        let relay = try makeClient(origin: origin, bearerToken: bearerToken)
        self.client = relay

        let vaultId = canonicalUUID()
        let hostSecret = randomBytes(32)
        try hostSecret.write(to: dirURL.appendingPathComponent("host_secret.bin"), options: .atomic)

        let scope = FfiVaultScope(
            vaultId: vaultId,
            accountId: accountId,
            orgId: orgId,
            membershipId: membershipId,
            deviceId: nil
        )
        let created = try createVault(
            scope: scope,
            hostSecret: hostSecret,
            publicIdentity: Data(displayName.utf8)
        )
        let dev = created.device
        self.device = dev
        try created.kmve1Envelope.write(to: dirURL.appendingPathComponent("kmve1.bin"), options: .atomic)

        let regBody = try dev.signRegisterDevice()
        let regOpId = canonicalUUID()
        let registered = try await relay.registerDevice(
            organisationId: orgId,
            signedBody: regBody,
            idempotencyKey: regOpId
        )
        let deviceId = registered.deviceId

        let admitted = try dev.admitDevice(deviceId: deviceId, expectedGeneration: created.nativeGeneration)
        let prepared = try dev.prepareKeyPackage(expectedGeneration: admitted.nativeGeneration)
        let publishBody = try dev.signPublishKeyPackage(packageId: prepared.packageId)
        _ = try await relay.publishKeyPackage(
            organisationId: orgId,
            signedBody: publishBody,
            idempotencyKey: canonicalUUID()
        )

        let pubKeyHex = hexEncode(created.devicePublicKey)
        let recordId = canonicalUUID()
        let regBodySha = sha256Hex(regBody)
        let regRespSha = sha256Hex(Data("{\"deviceId\":\"\(deviceId)\",\"signingKey\":\"\(registered.signingKeyBase64)\"}".utf8))
        let hostGen = prepared.nativeGeneration + 1
        let kdh1 = buildKdh1(
            recordId: recordId,
            accountId: accountId,
            organisationId: orgId,
            membershipId: membershipId,
            publicKeyHex: pubKeyHex,
            nativeGeneration: prepared.nativeGeneration,
            sealedDevice: prepared.deviceCheckpoint,
            admissionOpId: regOpId,
            admissionBodySha256: regBodySha,
            deviceId: deviceId,
            admissionResponseSha256: regRespSha
        )
        try dev.attachDeviceRecord(hostGeneration: hostGen, record: kdh1)
        try prepared.deviceCheckpoint.write(to: dirURL.appendingPathComponent("kdv1.bin"), options: .atomic)
        try kdh1.write(to: dirURL.appendingPathComponent("kdh1.bin"), options: .atomic)

        // Publish cross-signing verification bundle (revision 1) via real FFI + real ConfidentialRelayClient.
        let bundle = try dev.crossSigningBundle(revision: 1)
        _ = try await relay.publishVerificationBundle(
            organisationId: orgId,
            signedBody: bundle.requestBody,
            idempotencyKey: canonicalUUID()
        )
        let secCode = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: orgId,
            deviceId: deviceId,
            masterKey: bundle.masterKey
        )
        self.masterKey = bundle.masterKey
        self.securityCode = secCode

        let meta = PersistedVaultMeta(
            vaultId: vaultId,
            accountId: accountId,
            orgId: orgId,
            membershipId: membershipId,
            deviceId: deviceId,
            publicKeyHex: pubKeyHex,
            nativeGeneration: prepared.nativeGeneration,
            hostGeneration: hostGen,
            recordId: recordId,
            admissionOpId: regOpId,
            admissionBodySha256: regBodySha,
            admissionResponseSha256: regRespSha,
            roomId: nil,
            roomEpoch: 0,
            roomGeneration: 0,
            marksGeneration: 0,
            roomCursor: 0,
            pendingSends: []
        )
        let diskHost = DiskRoomHost(vaultDir: dirURL, meta: meta)
        try diskHost.persistMeta()
        self.host = diskHost

        return [
            "deviceId": deviceId,
            "publicKeyHex": pubKeyHex,
            "signingKeyB64": created.devicePublicKey.base64EncodedString(),
            "masterKeyB64": bundle.masterKey.base64EncodedString(),
            "securityCode": secCode,
            "nativeGeneration": Int(prepared.nativeGeneration),
            "hostGeneration": Int(hostGen),
            "vaultId": vaultId,
        ]
    }

    func discoverRoom(_ req: [String: Any]) async throws -> [String: Any] {
        guard let roomId = req["roomId"] as? String,
              let relay = client,
              let diskHost = host
        else {
            throw DriverError.message("discover_room missing state")
        }
        let discovery = try await relay.discoverRoom(
            organisationId: organisationId,
            roomId: roomId,
            deviceId: diskHost.meta.deviceId
        )
        let byDevice = Dictionary(uniqueKeysWithValues: discovery.verificationBundles.map { ($0.deviceId, $0) })
        var devices: [String: Any] = [:]
        for devId in discovery.deviceIds {
            guard let bundle = byDevice[devId] else {
                devices[devId] = ["state": "missing", "revision": NSNull(), "securityCode": NSNull()]
                continue
            }
            guard let masterData = Data(base64Encoded: bundle.masterKeyBase64),
                  let selfData = Data(base64Encoded: bundle.selfSigningKeyBase64),
                  let crossSig = Data(base64Encoded: bundle.crossSigningSignatureBase64),
                  let devSig = Data(base64Encoded: bundle.deviceSignatureBase64)
            else {
                devices[devId] = ["state": "invalid", "revision": Int(bundle.revision), "securityCode": NSNull()]
                continue
            }
            let stmtCross = try ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: organisationId,
                membershipId: bundle.membershipId,
                deviceId: bundle.deviceId,
                revision: bundle.revision,
                masterKeyBase64: bundle.masterKeyBase64,
                selfSigningKeyBase64: bundle.selfSigningKeyBase64,
                signingKeyBase64: bundle.signingKeyBase64,
                purpose: "self-signing-key"
            )
            let stmtDev = try ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: organisationId,
                membershipId: bundle.membershipId,
                deviceId: bundle.deviceId,
                revision: bundle.revision,
                masterKeyBase64: bundle.masterKeyBase64,
                selfSigningKeyBase64: bundle.selfSigningKeyBase64,
                signingKeyBase64: bundle.signingKeyBase64,
                purpose: "device-verification"
            )
            let valid = bundle.masterKeyBase64 != bundle.selfSigningKeyBase64
                && CryptoKitEd25519RelaySigner.verify(signature: crossSig, preimage: stmtCross, publicKey: masterData)
                && CryptoKitEd25519RelaySigner.verify(signature: devSig, preimage: stmtDev, publicKey: selfData)
            let code: Any = valid
                ? try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
                    organisationId: organisationId,
                    deviceId: devId,
                    masterKey: masterData
                )
                : NSNull()
            devices[devId] = [
                "state": valid ? "signed" : "invalid",
                "revision": Int(bundle.revision),
                "signingKeyB64": bundle.signingKeyBase64,
                "masterKeyB64": bundle.masterKeyBase64,
                "securityCode": code,
            ]
        }
        return [
            "epoch": Int(discovery.epoch),
            "rekeyRequired": discovery.rekeyRequired,
            "deviceIds": discovery.deviceIds,
            "devices": devices,
        ]
    }

    private func mapEnvelope(_ env: ConfidentialRelayEnvelope) -> FfiFeedEnvelope {
        let kind: FfiEnvelopeKind
        switch env.kind {
        case .application: kind = .application
        case .commit: kind = .commit
        case .welcome: kind = .welcome
        }
        return FfiFeedEnvelope(
            id: env.id,
            kind: kind,
            epoch: env.epoch,
            sequence: env.sequence,
            senderDeviceId: env.senderDeviceId,
            ciphertext: env.ciphertext
        )
    }

    private func mapRoster(_ entries: [ConfidentialRosterEntry]) -> [FfiRosterEntry] {
        entries.map { FfiRosterEntry(deviceId: $0.deviceId, publicKey: $0.publicKey) }
    }

    private func parseRequestedRoster(_ raw: Any?) throws -> [FfiRosterEntry]? {
        guard let list = raw as? [[String: Any]] else { return nil }
        return try list.map { entry in
            guard let devId = entry["deviceId"] as? String,
                  let hex = entry["publicKeyHex"] as? String
            else {
                throw DriverError.message("invalid roster entry")
            }
            return FfiRosterEntry(deviceId: devId, publicKey: try hexDecode(hex))
        }
    }

    func joinRoom(_ req: [String: Any]) async throws -> [String: Any] {
        guard let roomId = req["roomId"] as? String,
              let relay = client,
              let dev = device,
              let diskHost = host
        else {
            throw DriverError.message("join_room missing state")
        }
        let page = try await relay.listEnvelopes(
            organisationId: organisationId,
            roomId: roomId,
            deviceId: diskHost.meta.deviceId,
            after: 0
        )
        guard let welcomeEnv = page.envelopes.first(where: { $0.kind == .welcome }) else {
            throw DriverError.message("no welcome envelope found for iOS device")
        }
        let ffiEnvelopes = page.envelopes.map(mapEnvelope)
        let pageRoster = try parseRequestedRoster(req["roster"]) ?? mapRoster(page.devices)
        let welcomeRoster = welcomeEnv.roster.map(mapRoster) ?? pageRoster
        let headSeq = page.envelopes.map(\.sequence).max() ?? welcomeEnv.sequence
        diskHost.updateFeed(roster: welcomeRoster, envelopes: ffiEnvelopes, head: headSeq, atHead: !page.hasMore)

        let kdv1 = try Data(contentsOf: vaultDir.appendingPathComponent("kdv1.bin"))
        let kdh1 = try Data(contentsOf: vaultDir.appendingPathComponent("kdh1.bin"))
        let snapshot = FfiRoomDeviceSnapshot(
            deviceCheckpoint: kdv1,
            nativeGeneration: diskHost.meta.nativeGeneration,
            hostGeneration: diskHost.meta.hostGeneration,
            deviceHttpRecord: kdh1,
            marksGeneration: 0
        )

        let actor = try dev.openRoomActor(roomId: roomId, host: diskHost)
        self.room = actor
        try actor.joinRoom(snapshot: snapshot, welcome: mapEnvelope(welcomeEnv))

        // Catch up any commits that arrived after the Welcome!
        var commitsApplied = 0
        for env in page.envelopes where env.sequence > welcomeEnv.sequence {
            if env.kind == .commit {
                let commitRoster = env.roster.map(mapRoster) ?? pageRoster
                diskHost.updateFeed(roster: commitRoster, envelopes: ffiEnvelopes, head: headSeq, atHead: !page.hasMore)
                _ = try actor.applyCommit()
                commitsApplied += 1
            }
        }
        return [
            "epoch": Int(diskHost.meta.roomEpoch),
            "cursor": Int(diskHost.meta.roomCursor),
            "joinedAtSequence": Int(welcomeEnv.sequence),
            "commitsApplied": commitsApplied,
        ]
    }

    func sendMessage(_ req: [String: Any]) async throws -> [String: Any] {
        guard let roomId = req["roomId"] as? String,
              let text = req["text"] as? String,
              let relay = client,
              let actor = room
        else {
            throw DriverError.message("send_message missing state")
        }
        let textJsonArray = try JSONSerialization.data(withJSONObject: [text], options: [])
        let textJsonStr = String(data: textJsonArray, encoding: .utf8)!
        let quotedText = String(textJsonStr.dropFirst().dropLast())
        let payloadData = Data("{\"v\":1,\"text\":\(quotedText),\"attachments\":[]}".utf8)
        let sealed = try actor.sealApplicationMessage(payload: payloadData)
        let accepted = try await relay.sendApplication(
            organisationId: organisationId,
            roomId: roomId,
            signedBody: sealed.sendRequestBody,
            idempotencyKey: canonicalUUID()
        )
        return [
            "envelopeId": accepted.envelopeId,
            "sequence": Int(accepted.sequence),
            "epoch": Int(accepted.epoch),
            "ciphertextB64": sealed.ciphertext.base64EncodedString(),
        ]
    }

    func sync(_ req: [String: Any]) async throws -> [String: Any] {
        guard let roomId = req["roomId"] as? String,
              let relay = client,
              let actor = room,
              let diskHost = host
        else {
            throw DriverError.message("sync missing state")
        }
        let explicitRoster = try parseRequestedRoster(req["roster"])
        var messages: [[String: Any]] = []
        var commitsApplied = 0
        var safety = 0

        while safety < 64 {
            safety += 1
            let after = diskHost.meta.roomCursor
            let page = try await relay.listEnvelopes(
                organisationId: organisationId,
                roomId: roomId,
                deviceId: diskHost.meta.deviceId,
                after: after
            )
            let ffiEnvelopes = page.envelopes.map(mapEnvelope)
            let pageRoster = explicitRoster ?? mapRoster(page.devices)
            let headSeq = page.envelopes.map(\.sequence).max() ?? after
            diskHost.updateFeed(roster: pageRoster, envelopes: ffiEnvelopes, head: headSeq, atHead: !page.hasMore)

            if page.envelopes.isEmpty {
                break
            }
            for env in page.envelopes where env.sequence > diskHost.meta.roomCursor {
                switch env.kind {
                case .welcome:
                    continue
                case .commit:
                    let commitRoster = env.roster.map(mapRoster) ?? pageRoster
                    diskHost.updateFeed(roster: commitRoster, envelopes: ffiEnvelopes, head: headSeq, atHead: !page.hasMore)
                    _ = try actor.applyCommit()
                    commitsApplied += 1
                case .application:
                    let opened = try actor.openApplicationMessage()
                    _ = try actor.acknowledgeDelivery(sequence: opened.sequence)
                    if opened.senderDeviceId != diskHost.meta.deviceId {
                        let parsed = try JSONSerialization.jsonObject(with: opened.message) as? [String: Any]
                        let text = parsed?["text"] as? String ?? ""
                        messages.append([
                            "sequence": Int(opened.sequence),
                            "epoch": Int(env.epoch),
                            "senderDeviceId": opened.senderDeviceId,
                            "text": text,
                        ])
                    }
                }
            }
            if !page.hasMore {
                break
            }
        }
        return [
            "epoch": Int(diskHost.meta.roomEpoch),
            "cursor": Int(diskHost.meta.roomCursor),
            "messages": messages,
            "commitsApplied": commitsApplied,
        ]
    }

    func coldRestore(_ req: [String: Any]) async throws -> [String: Any] {
        guard let origin = req["origin"] as? String,
              let bearerToken = req["bearerToken"] as? String,
              let vaultDirPath = req["vaultDir"] as? String,
              let roomId = req["roomId"] as? String
        else {
            throw DriverError.message("cold_restore missing fields")
        }
        let dirURL = URL(fileURLWithPath: vaultDirPath, isDirectory: true)
        let metaData = try Data(contentsOf: dirURL.appendingPathComponent("meta.json"))
        let meta = try JSONDecoder().decode(PersistedVaultMeta.self, from: metaData)
        let hostSecret = try Data(contentsOf: dirURL.appendingPathComponent("host_secret.bin"))
        let kmve1 = try Data(contentsOf: dirURL.appendingPathComponent("kmve1.bin"))
        let kdv1 = try Data(contentsOf: dirURL.appendingPathComponent("kdv1.bin"))
        let kdh1 = try Data(contentsOf: dirURL.appendingPathComponent("kdh1.bin"))
        let roomCheckpoint = try Data(contentsOf: dirURL.appendingPathComponent("room_checkpoint.bin"))
        let roomMarks = try Data(contentsOf: dirURL.appendingPathComponent("room_marks.bin"))
        let historyURL = dirURL.appendingPathComponent("room_history.bin")
        let sealedHistory = FileManager.default.fileExists(atPath: historyURL.path)
            ? try Data(contentsOf: historyURL)
            : nil

        self.origin = origin
        self.organisationId = meta.orgId
        self.accountId = meta.accountId
        self.membershipId = meta.membershipId
        self.bearerToken = bearerToken
        self.vaultDir = dirURL
        self.client = try makeClient(origin: origin, bearerToken: bearerToken)

        let scope = FfiVaultScope(
            vaultId: meta.vaultId,
            accountId: meta.accountId,
            orgId: meta.orgId,
            membershipId: meta.membershipId,
            deviceId: meta.deviceId
        )
        let expectedKey = try hexDecode(meta.publicKeyHex)
        let unlocked = try ConfidentialDevice.unlockVault(
            scope: scope,
            kmve1Envelope: kmve1,
            hostSecret: hostSecret,
            deviceCheckpoint: kdv1,
            expectedDeviceKey: expectedKey,
            expectedGeneration: meta.nativeGeneration
        )
        try unlocked.attachDeviceRecord(hostGeneration: meta.hostGeneration, record: kdh1)
        self.device = unlocked

        let diskHost = DiskRoomHost(vaultDir: dirURL, meta: meta)
        if let roster = try parseRequestedRoster(req["roster"]) {
            diskHost.roster = roster
        }
        self.host = diskHost

        let actor = try unlocked.openRoomActor(roomId: roomId, host: diskHost)
        let pendingSends = try meta.pendingSends.map { item -> FfiPendingSend in
            guard let ct = Data(base64Encoded: item.ciphertextB64) else {
                throw DriverError.message("corrupt pendingSend base64")
            }
            return FfiPendingSend(id: item.id, ciphertext: ct)
        }
        try actor.restoreRoom(
            checkpoint: roomCheckpoint,
            marks: roomMarks,
            expectedEpoch: meta.roomEpoch,
            expectedGeneration: meta.roomGeneration,
            marksGeneration: meta.marksGeneration,
            sealedHistory: sealedHistory,
            pendingSends: pendingSends
        )
        self.room = actor

        let history = try actor.readHistory()
        let historyTexts = history.map { String(data: $0.text, encoding: .utf8) ?? "" }

        // Also re-derive cross-signing master key from restored seed to confirm identity continuity.
        let bundle = try unlocked.crossSigningBundle(revision: 2)
        self.masterKey = bundle.masterKey
        self.securityCode = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: meta.orgId,
            deviceId: meta.deviceId,
            masterKey: bundle.masterKey
        )

        return [
            "deviceId": meta.deviceId,
            "epoch": Int(meta.roomEpoch),
            "cursor": Int(meta.roomCursor),
            "historyCount": history.count,
            "historyTexts": historyTexts,
            "securityCode": self.securityCode,
        ]
    }

    func publishKeyBackup(_ req: [String: Any]) async throws -> [String: Any] {
        guard let backupEpochNum = req["backupEpoch"] as? Int,
              let mode = req["mode"] as? String,
              let relay = client,
              let dev = device,
              let diskHost = host
        else {
            throw DriverError.message("publish_key_backup missing state")
        }
        let backupEpoch = UInt64(backupEpochNum)
        let kdv1 = try Data(contentsOf: vaultDir.appendingPathComponent("kdv1.bin"))
        let kdh1 = try Data(contentsOf: vaultDir.appendingPathComponent("kdh1.bin"))
        try dev.attachDeviceRecord(hostGeneration: diskHost.meta.hostGeneration, record: kdh1)

        let capsule: Data
        var recoveryKeyStr: String? = nil
        if mode == "passphrase" {
            guard let passphrase = req["passphrase"] as? String else {
                throw DriverError.message("missing passphrase")
            }
            let iterations = (req["iterations"] as? Int) ?? 600_000
            let salt = randomBytes(16)
            let derived = try pbkdf2Sha512(passphrase: passphrase, salt: salt, iterations: iterations)
            capsule = try dev.sealMobileBackup(
                deviceCheckpoint: kdv1,
                backupEpoch: backupEpoch,
                kdfKind: .passphrase,
                iterations: UInt32(iterations),
                salt: salt,
                backupSecret: derived
            )
        } else if mode == "recovery-key" {
            let rawKey = randomBytes(32)
            recoveryKeyStr = try Kvkb1.formatRecoveryKey(rawKey)
            capsule = try dev.sealMobileBackup(
                deviceCheckpoint: kdv1,
                backupEpoch: backupEpoch,
                kdfKind: .recoveryKey,
                iterations: 0,
                salt: nil,
                backupSecret: rawKey
            )
        } else {
            throw DriverError.message("unsupported mode \(mode)")
        }

        let signedBody = try dev.signPublishKeyBackup(backupEpoch: backupEpoch, capsule: capsule)
        let published = try await relay.publishKeyBackup(
            organisationId: organisationId,
            signedBody: signedBody,
            idempotencyKey: canonicalUUID()
        )
        var out: [String: Any] = [
            "backupEpoch": Int(published.backupEpoch),
            "kdfKind": published.kdfKind,
            "iterations": Int(published.iterations),
            "capsuleSha256": published.capsuleSha256,
            "expectedDeviceKeyHex": diskHost.meta.publicKeyHex,
            "expectedNativeGeneration": Int(diskHost.meta.nativeGeneration),
            "vaultId": diskHost.meta.vaultId,
            "deviceId": diskHost.meta.deviceId,
            "masterKeyB64": masterKey.base64EncodedString(),
            "securityCode": securityCode,
        ]
        if let rk = recoveryKeyStr {
            out["recoveryKey"] = rk
        }
        return out
    }

    func fenceIncarnation() throws -> [String: Any] {
        room?.close()
        room = nil
        device?.close()
        device = nil
        let secretURL = vaultDir.appendingPathComponent("host_secret.bin")
        if FileManager.default.fileExists(atPath: secretURL.path) {
            if let handle = FileHandle(forWritingAtPath: secretURL.path) {
                defer { try? handle.close() }
                try handle.seek(toOffset: 0)
                try handle.write(contentsOf: Data(repeating: 0, count: 32))
                try handle.synchronize()
            }
            try FileManager.default.removeItem(at: secretURL)
        }
        let markerURL = vaultDir.appendingPathComponent("fenced.json")
        let deviceId = host?.meta.deviceId ?? ""
        let orgId = host?.meta.orgId ?? ""
        let markerPayload: [String: Any] = [
            "fenced": true,
            "deviceId": deviceId,
            "organisationId": orgId,
        ]
        let marker = try JSONSerialization.data(withJSONObject: markerPayload, options: [])
        try marker.write(to: markerURL, options: .atomic)
        return [
            "fenced": true,
            "fencedMarkerPath": markerURL.path,
        ]
    }

    func restoreKeyBackup(_ req: [String: Any]) async throws -> [String: Any] {
        guard let origin = req["origin"] as? String,
              let orgId = req["organisationId"] as? String,
              let accountId = req["accountId"] as? String,
              let membershipId = req["membershipId"] as? String,
              let bearerToken = req["bearerToken"] as? String,
              let expectedEpochNum = req["expectedBackupEpoch"] as? Int,
              let mode = req["mode"] as? String,
              let expectedKeyHex = req["expectedDeviceKeyHex"] as? String,
              let expectedNativeGenNum = req["expectedNativeGeneration"] as? Int,
              let vaultId = req["vaultId"] as? String,
              let deviceId = req["deviceId"] as? String
        else {
            throw DriverError.message("restore_key_backup missing fields")
        }
        let expectedEpoch = UInt64(expectedEpochNum)
        let expectedNativeGen = UInt64(expectedNativeGenNum)
        let relay = try makeClient(origin: origin, bearerToken: bearerToken)
        let fetched = try await relay.getKeyBackup(organisationId: orgId)
        let capsule = fetched.capsule

        // 1. Pre-PBKDF2 header inspection in BOTH KoderaDomain.Kvkb1 AND Rust FFI inspectKvkb1Header!
        let domainHeader = try Kvkb1.inspectKvkb1Header(
            capsule,
            expectedOrganisationId: orgId,
            expectedAccountId: accountId,
            expectedEpoch: expectedEpoch
        )
        let ffiHeader = try KoderaCrypto.inspectKvkb1Header(
            capsule: capsule,
            expectedOrgId: orgId,
            expectedAccountId: accountId,
            expectedEpoch: expectedEpoch
        )
        guard domainHeader.salt == ffiHeader.salt, domainHeader.iterations == ffiHeader.iterations else {
            throw DriverError.message("domain vs FFI KVKB1 header mismatch")
        }

        let backupSecret: Data
        if mode == "passphrase" {
            guard let passphrase = req["passphrase"] as? String else {
                throw DriverError.message("missing passphrase")
            }
            guard ffiHeader.kdfKind == .passphrase else {
                throw DriverError.message("expected passphrase kdfKind")
            }
            backupSecret = try pbkdf2Sha512(
                passphrase: passphrase,
                salt: ffiHeader.salt,
                iterations: Int(ffiHeader.iterations)
            )
        } else if mode == "recovery-key" {
            guard let recoveryKey = req["recoveryKey"] as? String else {
                throw DriverError.message("missing recoveryKey")
            }
            guard ffiHeader.kdfKind == .recoveryKey, ffiHeader.iterations == 0 else {
                throw DriverError.message("expected recovery-key kdfKind with 0 iterations")
            }
            backupSecret = try Kvkb1.parseRecoveryKey(recoveryKey)
        } else {
            throw DriverError.message("unsupported restore mode \(mode)")
        }

        let scope = FfiVaultScope(
            vaultId: vaultId,
            accountId: accountId,
            orgId: orgId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        let expectedKey = try hexDecode(expectedKeyHex)
        let newHostSecret = randomBytes(32)
        guard let fencedMarkerPath = req["fencedIncarnationMarkerPath"] as? String,
              let expectedFencedDeviceId = req["expectedFencedDeviceId"] as? String
        else {
            throw DriverError.message("missing fencedIncarnationMarkerPath or expectedFencedDeviceId")
        }
        guard FileManager.default.fileExists(atPath: fencedMarkerPath),
              let markerData = try? Data(contentsOf: URL(fileURLWithPath: fencedMarkerPath)),
              let markerObj = (try? JSONSerialization.jsonObject(with: markerData)) as? [String: Any],
              (markerObj["fenced"] as? Bool) == true,
              (markerObj["deviceId"] as? String) == expectedFencedDeviceId,
              (markerObj["organisationId"] as? String) == orgId
        else {
            throw DriverError.message("refusing restore: prior incarnation tombstone missing or identity mismatch at \(fencedMarkerPath)")
        }
        let priorIncarnationActuallyFenced = true

        var negativeUnfencedError: String? = nil
        if (req["testNegativeUnfenced"] as? Bool) == true {
            do {
                _ = try restoreMobileBackup(
                    scope: scope,
                    capsule: capsule,
                    expectedEpoch: expectedEpoch,
                    backupSecret: backupSecret,
                    newHostSecret: newHostSecret,
                    priorIncarnationFenced: false,
                    expectedDeviceKey: expectedKey,
                    expectedGeneration: expectedNativeGen
                )
                throw DriverError.message("unfenced restore unexpectedly succeeded")
            } catch ConfidentialFfiError.RestoreRequired {
                negativeUnfencedError = "RestoreRequired"
            }
        }

        var negativeWrongSecretError: String? = nil
        if (req["testNegativeWrongSecret"] as? Bool) == true {
            var wrongSecret = backupSecret
            wrongSecret[0] ^= 0xff
            do {
                _ = try restoreMobileBackup(
                    scope: scope,
                    capsule: capsule,
                    expectedEpoch: expectedEpoch,
                    backupSecret: wrongSecret,
                    newHostSecret: newHostSecret,
                    priorIncarnationFenced: priorIncarnationActuallyFenced,
                    expectedDeviceKey: expectedKey,
                    expectedGeneration: expectedNativeGen
                )
                throw DriverError.message("wrong-secret restore unexpectedly succeeded")
            } catch ConfidentialFfiError.InvalidBackupSecret {
                negativeWrongSecretError = "InvalidBackupSecret"
            }
        }

        let restored = try restoreMobileBackup(
            scope: scope,
            capsule: capsule,
            expectedEpoch: expectedEpoch,
            backupSecret: backupSecret,
            newHostSecret: newHostSecret,
            priorIncarnationFenced: priorIncarnationActuallyFenced,
            expectedDeviceKey: expectedKey,
            expectedGeneration: expectedNativeGen
        )
        defer { restored.device.close() }

        let restoredBundle = try restored.device.crossSigningBundle(revision: 2)
        let restoredCode = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: orgId,
            deviceId: deviceId,
            masterKey: restoredBundle.masterKey
        )

        var out: [String: Any] = [
            "restoredPublicKeyHex": hexEncode(restored.devicePublicKey),
            "restoredMasterKeyB64": restoredBundle.masterKey.base64EncodedString(),
            "restoredSecurityCode": restoredCode,
            "headerKdfKind": domainHeader.kdfKind,
            "headerIterations": Int(domainHeader.iterations),
            "restoredNativeGeneration": Int(restored.nativeGeneration),
        ]
        if let err = negativeUnfencedError {
            out["negativeUnfencedError"] = err
        }
        if let err = negativeWrongSecretError {
            out["negativeWrongSecretError"] = err
        }
        return out
    }

    func shutdown() {
        room?.close()
        room = nil
        device?.close()
        device = nil
    }
}

// MARK: - Stdin/Stdout JSON-Lines Loop

private func writeJSON(_ dict: [String: Any]) {
    if let data = try? JSONSerialization.data(withJSONObject: dict, options: []),
       var line = String(data: data, encoding: .utf8)
    {
        line.append("\n")
        FileHandle.standardOutput.write(Data(line.utf8))
    }
}

@main
struct G12IosDriverMain {
    static func main() async {
        setbuf(stdout, nil)
        let session = IosDriverSession()
        while let line = readLine() {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            guard let data = trimmed.data(using: .utf8),
                  let req = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                  let op = req["op"] as? String
            else {
                writeJSON(["ok": false, "error": "invalid JSON request"])
                continue
            }
            do {
                var result: [String: Any]
                switch op {
                case "init_device":
                    result = try await session.initDevice(req)
                case "discover_room":
                    result = try await session.discoverRoom(req)
                case "join_room":
                    result = try await session.joinRoom(req)
                case "send_message":
                    result = try await session.sendMessage(req)
                case "sync":
                    result = try await session.sync(req)
                case "cold_restore":
                    result = try await session.coldRestore(req)
                case "publish_key_backup":
                    result = try await session.publishKeyBackup(req)
                case "fence_incarnation":
                    result = try session.fenceIncarnation()
                case "restore_key_backup":
                    result = try await session.restoreKeyBackup(req)
                case "shutdown":
                    session.shutdown()
                    writeJSON(["ok": true, "bye": true])
                    return
                default:
                    throw DriverError.message("unknown op \(op)")
                }
                result["ok"] = true
                writeJSON(result)
            } catch {
                writeJSON(["ok": false, "error": String(describing: error)])
            }
        }
    }
}
