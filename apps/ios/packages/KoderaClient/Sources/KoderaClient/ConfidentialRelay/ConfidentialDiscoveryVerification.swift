import CryptoKit
import Foundation
import KoderaDomain

/// Constant-time byte comparison helpers for public keys and pinned digests.
public enum ConfidentialConstantTime {
    public static func equals(_ lhs: Data, _ rhs: Data) -> Bool {
        guard lhs.count == rhs.count else { return false }
        var diff: UInt8 = 0
        lhs.withUnsafeBytes { leftRaw in
            rhs.withUnsafeBytes { rightRaw in
                let left = leftRaw.bindMemory(to: UInt8.self)
                let right = rightRaw.bindMemory(to: UInt8.self)
                for index in 0..<left.count {
                    diff |= left[index] ^ right[index]
                }
            }
        }
        return diff == 0
    }
}

/// Cryptographic status of one discovered device's verification bundle after local Ed25519 checks.
public enum ConfidentialDiscoveredDeviceStatus: Equatable, Sendable {
    /// Both Ed25519 signatures verified locally and `bundle.signingKey` matched the room roster.
    /// Carries the 8×4 decimal security code derived from the verified `masterKey`.
    case signed(securityCode: [String])
    /// Bundle was present but failed structural, key-binding, or Ed25519 signature verification.
    case invalid
    /// No verification bundle was published for this device.
    case missing
}

/// Output of client-side Ed25519 verification for one device in a room discovery response.
public struct ConfidentialVerifiedDiscoveredDevice: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let deviceId: String
    public let status: ConfidentialDiscoveredDeviceStatus
    public let revision: UInt64?
    /// Standard padded Base64 32-byte `masterKey`; strictly `nil` unless `status` is `.signed`.
    public let masterKeyBase64: String?
    /// Standard padded Base64 32-byte `signingKey`; strictly `nil` unless `status` is `.signed`.
    public let signingKeyBase64: String?

    public init(
        deviceId: String,
        status: ConfidentialDiscoveredDeviceStatus,
        revision: UInt64?,
        masterKeyBase64: String?,
        signingKeyBase64: String?
    ) {
        self.deviceId = deviceId
        self.status = status
        self.revision = revision
        if case .signed = status {
            self.masterKeyBase64 = masterKeyBase64
            self.signingKeyBase64 = signingKeyBase64
        } else {
            self.masterKeyBase64 = nil
            self.signingKeyBase64 = nil
        }
    }

    public var securityCode: [String]? {
        if case let .signed(code) = status {
            return code
        }
        return nil
    }

    public var verificationRecord: ConfidentialDeviceVerificationRecord {
        let state: ConfidentialDeviceVerificationState
        switch status {
        case .signed: state = .signed
        case .invalid: state = .invalid
        case .missing: state = .missing
        }
        return ConfidentialDeviceVerificationRecord(
            deviceId: deviceId,
            state: state,
            signingKeyBase64: signingKeyBase64,
            masterKeyBase64: masterKeyBase64
        )
    }

    public var description: String {
        "ConfidentialVerifiedDiscoveredDevice(deviceId: \(deviceId), state: \(verificationRecord.state), code: [redacted])"
    }

    public var debugDescription: String { description }
}

/// Trust classification combining local Ed25519 verification with local master-key / trust-store pins.
public enum ConfidentialDeviceTrustStatus: Equatable, Sendable {
    /// Own device matches locally held `ownCrossSigningMasterKeyBase64`, or peer matches pinned master key.
    case verified
    /// Bundle is cryptographically `.signed`, but peer is not yet pinned (or local own master key unavailable).
    case unverifiedSigned
    /// Peer's live signed master key differs from pinned master key, OR server returned a different master key for own device.
    case keyChanged
    /// Bundle failed local Ed25519, structural, duplicate, or roster `signingKey` binding checks.
    case invalid
    /// No verification bundle was published for this device.
    case missing
}

/// Evaluated trust entry for one device in a confidential room.
/// Never logs or exposes security codes in `description` / `debugDescription`.
public struct ConfidentialRoomDeviceTrust: Equatable, Identifiable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public var id: String { deviceId }
    public let deviceId: String
    public let isOwnDevice: Bool
    public let status: ConfidentialDeviceTrustStatus
    /// For `isOwnDevice`, computed EXCLUSIVELY from the locally held `ownCrossSigningMasterKeyBase64`
    /// (NEVER from server discovery). For peers, derived from the locally verified `.signed` bundle.
    public let securityCode: [String]?
    /// Live verified 32-byte `masterKey` Base64 for pinning (`expectedMasterKeyBase64` TOCTOU guard).
    /// Strictly `nil` unless the live bundle verified as `.signed` and `!isOwnDevice`.
    public let masterKeyBase64: String?
    public let revision: UInt64?

    public init(
        deviceId: String,
        isOwnDevice: Bool,
        status: ConfidentialDeviceTrustStatus,
        securityCode: [String]?,
        masterKeyBase64: String?,
        revision: UInt64?
    ) {
        self.deviceId = deviceId
        self.isOwnDevice = isOwnDevice
        self.status = status
        self.securityCode = securityCode
        self.masterKeyBase64 = isOwnDevice ? nil : masterKeyBase64
        self.revision = revision
    }

    public var description: String {
        "ConfidentialRoomDeviceTrust(deviceId: \(deviceId), isOwn: \(isOwnDevice), status: \(status), code: [redacted])"
    }

    public var debugDescription: String { description }
}

/// Complete trust evaluation snapshot for a confidential room.
public struct ConfidentialRoomTrustSnapshot: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let epoch: UInt64
    public let rekeyRequired: Bool
    public let ownDeviceId: String
    /// Own 8×4 security code computed EXCLUSIVELY from local `ownCrossSigningMasterKeyBase64`, or `nil` if unavailable.
    public let ownSecurityCode: [String]?
    public let devices: [ConfidentialRoomDeviceTrust]
    public let verificationLevel: ConfidentialVerificationLevel
    /// `true` when any device in the room has `.keyChanged` or `.invalid` status.
    public let hasTrustWarning: Bool

    public init(
        epoch: UInt64,
        rekeyRequired: Bool,
        ownDeviceId: String,
        ownSecurityCode: [String]?,
        devices: [ConfidentialRoomDeviceTrust],
        verificationLevel: ConfidentialVerificationLevel,
        hasTrustWarning: Bool
    ) {
        self.epoch = epoch
        self.rekeyRequired = rekeyRequired
        self.ownDeviceId = ownDeviceId
        self.ownSecurityCode = ownSecurityCode
        self.devices = devices
        self.verificationLevel = verificationLevel
        self.hasTrustWarning = hasTrustWarning
    }

    public var description: String {
        "ConfidentialRoomTrustSnapshot(epoch: \(epoch), rekeyRequired: \(rekeyRequired), devices: \(devices.count), level: \(verificationLevel), warning: \(hasTrustWarning), ownCode: [redacted])"
    }

    public var debugDescription: String { description }
}

/// Pure Swift client-side Ed25519 discovery verifier (`CryptoKit`, REL-10 compliant).
///
/// The server is never trusted to have checked cross-signing signatures, key separation,
/// or roster signing-key binding.
public enum ConfidentialDiscoveryVerifier {
    /// Strictly decodes standard padded Base64 of exact byte length `exactBytes`.
    public static func decodeCanonicalBase64(_ text: String, exactBytes: Int) -> Data? {
        guard exactBytes > 0 else { return nil }
        let expectedChars = 4 * ((exactBytes + 2) / 3)
        guard text.utf8.count == expectedChars,
              let decoded = Data(base64Encoded: text),
              decoded.count == exactBytes,
              decoded.base64EncodedString() == text else {
            return nil
        }
        return decoded
    }

    /// Computes this device's own 8×4 security code EXCLUSIVELY from its locally held
    /// 32-byte cross-signing master public key. Never reads server discovery.
    public static func ownSecurityCode(
        organisationId: String,
        ownDeviceId: String,
        localMasterKeyBase64: String?
    ) -> [String]? {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(ownDeviceId),
              let localMasterKeyBase64,
              let rawMasterKey = decodeCanonicalBase64(localMasterKeyBase64, exactBytes: 32) else {
            return nil
        }
        return try? ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: organisationId,
            deviceId: ownDeviceId,
            masterKey: rawMasterKey
        )
    }

    /// Verifies every discovered device bundle locally using `CryptoKit.Curve25519.Signing.PublicKey`.
    ///
    /// Enforces:
    /// - Canonical UUIDs and canonical Base64 with exact lengths (32 B keys, 64 B signatures).
    /// - `masterKey != selfSigningKey` (constant-time comparison).
    /// - `bundle.signingKey == rosterDevice.signingKey` (constant-time byte comparison against room roster).
    /// - Both Ed25519 signatures over sorted compact JSON (`"self-signing-key"` by `masterKey`,
    ///   `"device-verification"` by `selfSigningKey`).
    /// - Duplicate `deviceId` bundles or duplicate roster entries fail closed to `.invalid`.
    public static func verifyDiscoveredDevices(
        organisationId: String,
        discovery: ConfidentialRoomDiscovery,
        roster: [ConfidentialRosterEntry]
    ) -> [ConfidentialVerifiedDiscoveredDevice] {
        let validOrg = TrustPolicy.canonicalNonNilUUID(organisationId)
        let allowedDeviceIds = Set(discovery.deviceIds)

        // Detect duplicate or foreign bundles defensively even when constructed in memory.
        // Any foreign bundle (deviceId not in discovery.deviceIds) fails closed across the entire discovery.
        var bundlesByDeviceId: [String: ConfidentialDiscoveredVerificationBundle] = [:]
        var duplicateBundleDeviceIds = Set<String>()
        var hasForeignBundle = false
        for bundle in discovery.verificationBundles {
            guard allowedDeviceIds.contains(bundle.deviceId) else {
                hasForeignBundle = true
                continue
            }
            if bundlesByDeviceId.updateValue(bundle, forKey: bundle.deviceId) != nil {
                duplicateBundleDeviceIds.insert(bundle.deviceId)
            }
        }

        // Index roster entries and detect duplicates (fail closed if duplicated).
        var rosterByDeviceId: [String: ConfidentialRosterEntry] = [:]
        var duplicateRosterDeviceIds = Set<String>()
        for entry in roster {
            if rosterByDeviceId.updateValue(entry, forKey: entry.deviceId) != nil {
                duplicateRosterDeviceIds.insert(entry.deviceId)
            }
        }

        var seenOutputDeviceIds = Set<String>()
        var results: [ConfidentialVerifiedDiscoveredDevice] = []
        results.reserveCapacity(discovery.deviceIds.count)

        for deviceId in discovery.deviceIds {
            guard seenOutputDeviceIds.insert(deviceId).inserted else {
                continue
            }

            if hasForeignBundle {
                results.append(ConfidentialVerifiedDiscoveredDevice(
                    deviceId: deviceId,
                    status: .invalid,
                    revision: bundlesByDeviceId[deviceId]?.revision,
                    masterKeyBase64: nil,
                    signingKeyBase64: nil
                ))
                continue
            }

            if duplicateBundleDeviceIds.contains(deviceId) {
                results.append(ConfidentialVerifiedDiscoveredDevice(
                    deviceId: deviceId,
                    status: .invalid,
                    revision: bundlesByDeviceId[deviceId]?.revision,
                    masterKeyBase64: nil,
                    signingKeyBase64: nil
                ))
                continue
            }

            guard let bundle = bundlesByDeviceId[deviceId] else {
                results.append(ConfidentialVerifiedDiscoveredDevice(
                    deviceId: deviceId,
                    status: .missing,
                    revision: nil,
                    masterKeyBase64: nil,
                    signingKeyBase64: nil
                ))
                continue
            }

            guard validOrg,
                  !duplicateRosterDeviceIds.contains(deviceId),
                  let rosterEntry = rosterByDeviceId[deviceId],
                  let securityCode = verifySingleBundle(
                    organisationId: organisationId,
                    expectedDeviceId: deviceId,
                    bundle: bundle,
                    rosterEntry: rosterEntry
                  ) else {
                results.append(ConfidentialVerifiedDiscoveredDevice(
                    deviceId: deviceId,
                    status: .invalid,
                    revision: bundle.revision,
                    masterKeyBase64: nil,
                    signingKeyBase64: nil
                ))
                continue
            }

            results.append(ConfidentialVerifiedDiscoveredDevice(
                deviceId: deviceId,
                status: .signed(securityCode: securityCode),
                revision: bundle.revision,
                masterKeyBase64: bundle.masterKeyBase64,
                signingKeyBase64: bundle.signingKeyBase64
            ))
        }

        return results
    }

    /// Evaluates room-wide trust combining local Ed25519 verification, local own master key comparison,
    /// and durable pinned peer master keys.
    public static func evaluateRoomTrust(
        organisationId: String,
        discovery: ConfidentialRoomDiscovery,
        roster: [ConfidentialRosterEntry],
        ownDeviceId: String,
        ownSigningKeyBase64: String,
        ownLocalMasterKeyBase64: String?,
        pinnedMasterKeys: [String: String],
        effectiveRekeyRequired: Bool,
        sessionReady: Bool = true
    ) -> ConfidentialRoomTrustSnapshot {
        let verified = verifyDiscoveredDevices(
            organisationId: organisationId,
            discovery: discovery,
            roster: roster
        )
        let localOwnMasterRaw = ownLocalMasterKeyBase64.flatMap { decodeCanonicalBase64($0, exactBytes: 32) }
        let ownCode = ownSecurityCode(
            organisationId: organisationId,
            ownDeviceId: ownDeviceId,
            localMasterKeyBase64: ownLocalMasterKeyBase64
        )
        let ownSigningRaw = decodeCanonicalBase64(ownSigningKeyBase64, exactBytes: 32)

        var trustDevices: [ConfidentialRoomDeviceTrust] = []
        trustDevices.reserveCapacity(verified.count)

        for entry in verified {
            if entry.deviceId == ownDeviceId {
                let status: ConfidentialDeviceTrustStatus
                switch entry.status {
                case .signed:
                    if let localOwnMasterRaw,
                       let liveMasterRaw = entry.masterKeyBase64.flatMap({ decodeCanonicalBase64($0, exactBytes: 32) }) {
                        status = ConfidentialConstantTime.equals(liveMasterRaw, localOwnMasterRaw)
                            ? .verified
                            : .keyChanged
                    } else {
                        // Local master key unavailable: NEVER mark own device verified and NEVER derive own code from server.
                        status = .unverifiedSigned
                    }
                case .invalid:
                    status = .invalid
                case .missing:
                    status = .missing
                }
                trustDevices.append(ConfidentialRoomDeviceTrust(
                    deviceId: entry.deviceId,
                    isOwnDevice: true,
                    status: status,
                    securityCode: ownCode,
                    masterKeyBase64: nil,
                    revision: entry.revision
                ))
            } else {
                let status: ConfidentialDeviceTrustStatus
                let displayedCode: [String]?
                let liveMasterB64: String?
                switch entry.status {
                case let .signed(code):
                    displayedCode = code
                    liveMasterB64 = entry.masterKeyBase64
                    if let pinnedB64 = pinnedMasterKeys[entry.deviceId] {
                        if let pinnedRaw = decodeCanonicalBase64(pinnedB64, exactBytes: 32),
                           let liveRaw = entry.masterKeyBase64.flatMap({ decodeCanonicalBase64($0, exactBytes: 32) }),
                           ConfidentialConstantTime.equals(liveRaw, pinnedRaw) {
                            status = .verified
                        } else {
                            status = .keyChanged
                        }
                    } else {
                        status = .unverifiedSigned
                    }
                case .invalid:
                    status = .invalid
                    displayedCode = nil
                    liveMasterB64 = nil
                case .missing:
                    status = .missing
                    displayedCode = nil
                    liveMasterB64 = nil
                }
                trustDevices.append(ConfidentialRoomDeviceTrust(
                    deviceId: entry.deviceId,
                    isOwnDevice: false,
                    status: status,
                    securityCode: displayedCode,
                    masterKeyBase64: liveMasterB64,
                    revision: entry.revision
                ))
            }
        }

        let hasTrustWarning = trustDevices.contains { $0.status == .keyChanged || $0.status == .invalid }

        let rosterDeviceIds = Set(roster.map(\.deviceId))
        let discoveredDeviceIds = Set(trustDevices.map(\.deviceId))
        let ownRosterMatches: Bool = {
            guard let ownSigningRaw,
                  let ownRoster = roster.first(where: { $0.deviceId == ownDeviceId }),
                  let ownRosterKey = decodeCanonicalBase64(ownRoster.signingKeyBase64, exactBytes: 32) else {
                return false
            }
            return ConfidentialConstantTime.equals(ownRoster.publicKey, ownRosterKey)
                && ConfidentialConstantTime.equals(ownRoster.publicKey, ownSigningRaw)
        }()

        let allDevicesVerified = sessionReady
            && !effectiveRekeyRequired
            && !roster.isEmpty
            && rosterDeviceIds.count == roster.count
            && rosterDeviceIds == discoveredDeviceIds
            && ownRosterMatches
            && trustDevices.contains(where: { $0.isOwnDevice && $0.status == .verified })
            && trustDevices.allSatisfy { $0.status == .verified }

        return ConfidentialRoomTrustSnapshot(
            epoch: discovery.epoch,
            rekeyRequired: effectiveRekeyRequired,
            ownDeviceId: ownDeviceId,
            ownSecurityCode: ownCode,
            devices: trustDevices,
            verificationLevel: allDevicesVerified ? .verified : .unverified,
            hasTrustWarning: hasTrustWarning
        )
    }

    private static func verifySingleBundle(
        organisationId: String,
        expectedDeviceId: String,
        bundle: ConfidentialDiscoveredVerificationBundle,
        rosterEntry: ConfidentialRosterEntry
    ) -> [String]? {
        guard bundle.deviceId == expectedDeviceId,
              TrustPolicy.canonicalNonNilUUID(bundle.deviceId),
              TrustPolicy.canonicalNonNilUUID(bundle.membershipId),
              (1...ConfidentialCanonicalJSON.maxSafeInteger).contains(bundle.revision) else {
            return nil
        }

        guard let masterKey = decodeCanonicalBase64(bundle.masterKeyBase64, exactBytes: 32),
              let selfSigningKey = decodeCanonicalBase64(bundle.selfSigningKeyBase64, exactBytes: 32),
              let signingKey = decodeCanonicalBase64(bundle.signingKeyBase64, exactBytes: 32),
              let crossSigningSignature = decodeCanonicalBase64(bundle.crossSigningSignatureBase64, exactBytes: 64),
              let deviceSignature = decodeCanonicalBase64(bundle.deviceSignatureBase64, exactBytes: 64) else {
            return nil
        }

        // Key separation invariant (matching Web parity).
        guard !ConfidentialConstantTime.equals(masterKey, selfSigningKey) else {
            return nil
        }

        // Strict roster signing-key binding (constant-time byte comparison).
        guard let rosterSigningKey = decodeCanonicalBase64(rosterEntry.signingKeyBase64, exactBytes: 32),
              rosterEntry.publicKey.count == 32,
              ConfidentialConstantTime.equals(rosterEntry.publicKey, rosterSigningKey),
              ConfidentialConstantTime.equals(signingKey, rosterEntry.publicKey) else {
            return nil
        }

        guard let selfSigningStmt = try? ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: organisationId,
                membershipId: bundle.membershipId,
                deviceId: bundle.deviceId,
                revision: bundle.revision,
                masterKeyBase64: bundle.masterKeyBase64,
                selfSigningKeyBase64: bundle.selfSigningKeyBase64,
                signingKeyBase64: bundle.signingKeyBase64,
                purpose: "self-signing-key"
              ),
              let deviceStmt = try? ConfidentialRelayStatementBuilder.verificationStatement(
                organisationId: organisationId,
                membershipId: bundle.membershipId,
                deviceId: bundle.deviceId,
                revision: bundle.revision,
                masterKeyBase64: bundle.masterKeyBase64,
                selfSigningKeyBase64: bundle.selfSigningKeyBase64,
                signingKeyBase64: bundle.signingKeyBase64,
                purpose: "device-verification"
              ) else {
            return nil
        }

        guard let masterPublicKey = try? Curve25519.Signing.PublicKey(rawRepresentation: masterKey),
              let selfSigningPublicKey = try? Curve25519.Signing.PublicKey(rawRepresentation: selfSigningKey),
              masterPublicKey.isValidSignature(crossSigningSignature, for: selfSigningStmt),
              selfSigningPublicKey.isValidSignature(deviceSignature, for: deviceStmt) else {
            return nil
        }

        return try? ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: organisationId,
            deviceId: bundle.deviceId,
            masterKey: masterKey
        )
    }
}
