import CryptoKit
import Foundation
import KoderaDomain

/// Errors raised while canonically encoding or signing a confidential relay statement.
public enum ConfidentialCanonicalJSONError: Error, Equatable, Sendable {
    case invalidInteger
    case invalidUUID
    case invalidInput
    case capacityExceeded
    case invalidSignature
    case nestingTooDeep
}

/// Strictly typed JSON AST for canonical relay transcripts and signed request bodies.
/// Floating-point numbers are unrepresentable by construction; integers are strictly bounded to `0...2^53-1`.
/// Matches Python `json.dumps(..., sort_keys=True, separators=(",", ":"), ensure_ascii=True, allow_nan=False)`
/// byte-for-byte, and matches Rust `serde_json::to_vec` with `BTreeMap` across the closed protocol
/// value domain (ASCII identifiers, canonical UUIDs, standard padded Base64, and safe integers).
public indirect enum ConfidentialJSONValue: Equatable, Sendable {
    case null
    case bool(Bool)
    case uint(UInt64)
    case string(String)
    case array([ConfidentialJSONValue])
    case object([String: ConfidentialJSONValue])
}

public enum ConfidentialCanonicalJSON {
    public static let maxSafeInteger: UInt64 = 9_007_199_254_740_991 // 2^53 - 1
    private static let maxDepth = 16

    public static func encode(_ value: ConfidentialJSONValue) throws(ConfidentialCanonicalJSONError) -> Data {
        var bytes: [UInt8] = []
        bytes.reserveCapacity(256)
        try write(value, depth: 0, into: &bytes)
        return Data(bytes)
    }

    private static func write(
        _ value: ConfidentialJSONValue,
        depth: Int,
        into out: inout [UInt8]
    ) throws(ConfidentialCanonicalJSONError) {
        guard depth <= maxDepth else { throw .nestingTooDeep }
        switch value {
        case .null:
            out.append(contentsOf: "null".utf8)
        case let .bool(flag):
            out.append(contentsOf: (flag ? "true" : "false").utf8)
        case let .uint(number):
            guard number <= maxSafeInteger else { throw .invalidInteger }
            out.append(contentsOf: String(number).utf8)
        case let .string(text):
            writeASCIIEscapedString(text, into: &out)
        case let .array(items):
            out.append(UInt8(ascii: "["))
            for (index, item) in items.enumerated() {
                if index > 0 { out.append(UInt8(ascii: ",")) }
                try write(item, depth: depth + 1, into: &out)
            }
            out.append(UInt8(ascii: "]"))
        case let .object(dict):
            out.append(UInt8(ascii: "{"))
            let sorted = dict.sorted { lhs, rhs in
                lhs.key.unicodeScalars.lexicographicallyPrecedes(rhs.key.unicodeScalars)
            }
            for (index, entry) in sorted.enumerated() {
                if index > 0 { out.append(UInt8(ascii: ",")) }
                writeASCIIEscapedString(entry.key, into: &out)
                out.append(UInt8(ascii: ":"))
                try write(entry.value, depth: depth + 1, into: &out)
            }
            out.append(UInt8(ascii: "}"))
        }
    }

    private static let hexDigits: [UInt8] = Array("0123456789abcdef".utf8)

    private static func appendUnicodeEscape(_ codeUnit: UInt16, into out: inout [UInt8]) {
        out.append(UInt8(ascii: "\\"))
        out.append(UInt8(ascii: "u"))
        out.append(hexDigits[Int((codeUnit >> 12) & 0xF)])
        out.append(hexDigits[Int((codeUnit >> 8) & 0xF)])
        out.append(hexDigits[Int((codeUnit >> 4) & 0xF)])
        out.append(hexDigits[Int(codeUnit & 0xF)])
    }

    /// Matches Python `json.dumps(..., ensure_ascii=True)` byte-for-byte:
    /// `/` is NOT escaped; `0x00...0x1F` use short escapes or `\u00xx`; `0x7F...0xFFFF` use `\uxxxx`;
    /// supplementary scalars use UTF-16 surrogate pairs `\ud8xx\udcxx`.
    private static func writeASCIIEscapedString(_ string: String, into out: inout [UInt8]) {
        out.append(UInt8(ascii: "\""))
        for scalar in string.unicodeScalars {
            let value = scalar.value
            switch value {
            case 0x22: // "
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "\""))
            case 0x5C: // \
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "\\"))
            case 0x08: // \b
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "b"))
            case 0x0C: // \f
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "f"))
            case 0x0A: // \n
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "n"))
            case 0x0D: // \r
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "r"))
            case 0x09: // \t
                out.append(UInt8(ascii: "\\"))
                out.append(UInt8(ascii: "t"))
            case 0x00...0x1F:
                appendUnicodeEscape(UInt16(value), into: &out)
            case 0x20...0x7E:
                // Printable ASCII including '/' (0x2F) emitted verbatim.
                out.append(UInt8(value))
            case 0x7F...0xFFFF:
                appendUnicodeEscape(UInt16(value), into: &out)
            default:
                let adjusted = value - 0x10000
                let high = UInt16(0xD800 + (adjusted >> 10))
                let low = UInt16(0xDC00 + (adjusted & 0x3FF))
                appendUnicodeEscape(high, into: &out)
                appendUnicodeEscape(low, into: &out)
            }
        }
        out.append(UInt8(ascii: "\""))
    }
}

/// Supported room confidentiality algorithms admitted by Core.
public enum ConfidentialRelayAlgorithm: String, Equatable, Sendable {
    case openMLS = "io.kodera.mls.v1"
    case megolm = "m.megolm.v1.aes-sha2"
}

/// Closed set of signed confidential relay operations admitted by Core.
public enum ConfidentialRelayOperation: String, Equatable, Sendable {
    case registerDevice = "register-device"
    case revokeDevice = "revoke-device"
    case publishKeyPackage = "publish-key-package"
    case createRoom = "create-room"
    case claimKeyPackage = "claim-key-package"
    case commitEpoch = "commit-epoch"
    case retireRoomDevice = "retire-room-device"
    case sendApplication = "send-application"
    case publishVerificationBundle = "publish-verification-bundle"
    case publishKeyBackup = "publish-key-backup"
}

/// Typed relay statements mirroring `packages/kodera-rs/src/mls_engine/relay_statement.rs`.
public enum ConfidentialRelayStatement: Equatable, Sendable {
    case registerDevice(signingKey: Data)
    case revokeDevice(deviceId: String, targetDeviceId: String)
    case publishKeyPackage(deviceId: String, keyPackage: Data)
    case createRoom(deviceId: String, channelId: String, algorithm: ConfidentialRelayAlgorithm)
    case claimKeyPackage(roomId: String, deviceId: String, targetDeviceId: String, epoch: UInt64)
    case commitEpoch(roomId: String, deviceId: String, epoch: UInt64, deviceIds: [String], ciphertext: Data, welcome: Data?)
    case retireRoomDevice(roomId: String, deviceId: String, targetDeviceId: String, epoch: UInt64)
    case sendApplication(roomId: String, deviceId: String, epoch: UInt64, ciphertext: Data)
    case publishVerificationBundle(
        deviceId: String,
        revision: UInt64,
        masterKey: Data,
        selfSigningKey: Data,
        crossSigningSignature: Data,
        deviceSignature: Data
    )
    case publishKeyBackup(deviceId: String, backupEpoch: UInt64, capsule: Data)
}

/// Complete verbatim signed UTF-8 JSON body ready for HTTP transmission without re-serialization.
public struct SignedConfidentialRelayRequest: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let operation: ConfidentialRelayOperation
    public let roomId: String?
    /// Exact UTF-8 JSON bytes signed by the device. Must be transmitted verbatim.
    public let body: Data

    public init(operation: ConfidentialRelayOperation, roomId: String?, body: Data) {
        self.operation = operation
        self.roomId = roomId
        self.body = body
    }

    public var description: String { "SignedConfidentialRelayRequest([redacted])" }
    public var debugDescription: String { "SignedConfidentialRelayRequest([redacted])" }
}

/// Abstraction over device Ed25519 signing so CryptoKit tests and future crypto providers plug in cleanly.
public protocol ConfidentialRelaySigner: Sendable {
    /// Raw 32-byte Ed25519 public signing key.
    var publicKey: Data { get }
    /// Produces a raw 64-byte Ed25519 signature over `preimage`.
    func sign(preimage: Data) throws -> Data
}

/// Pure Swift Apple CryptoKit Ed25519 reference signer (REL-10 compliant, zero native FFI).
public struct CryptoKitEd25519RelaySigner: ConfidentialRelaySigner, Sendable {
    private let signingMaterial: Curve25519.Signing.PrivateKey

    public init() {
        self.signingMaterial = Curve25519.Signing.PrivateKey()
    }

    public init(rawRepresentation: Data) throws {
        self.signingMaterial = try Curve25519.Signing.PrivateKey(rawRepresentation: rawRepresentation)
    }

    public var publicKey: Data {
        signingMaterial.publicKey.rawRepresentation
    }

    public func sign(preimage: Data) throws -> Data {
        try signingMaterial.signature(for: preimage)
    }

    public static func verify(signature: Data, preimage: Data, publicKey: Data) -> Bool {
        guard signature.count == 64, publicKey.count == 32,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey) else {
            return false
        }
        return key.isValidSignature(signature, for: preimage)
    }
}

/// Builds and signs canonical `kodera-e2ee-relay-v1\0` transcripts and verbatim JSON request bodies.
public enum ConfidentialRelayStatementBuilder {
    public static let domainPrefix = Data("kodera-e2ee-relay-v1\0".utf8)
    public static let maxApplicationCiphertextBytes = 81_920
    public static let maxHandshakeCiphertextBytes = 262_144
    public static let maxKeyPackageBytes = 16_384
    public static let maxParticipants = 128
    public static let maxCommitBodyBytes = 786_432
    public static let maxSendBodyBytes = 120_000
    public static let maxKeyBackupBodyBytes = 400_000
    public static let maxVerificationBundleBodyBytes = 8_192

    /// Constructs the exact preimage bytes verified by Core (`e2ee/services.py::signed_statement`)
    /// and Rust (`relay_statement.rs`):
    /// `b"kodera-e2ee-relay-v1\0" + canonical_json([operation, orgUuid, membershipUuid, roomUuidOrNull, unsignedBody])`.
    public static func signingPreimage(
        operation: String,
        organisationId: String,
        membershipId: String,
        roomId: String?,
        unsignedBody: [String: ConfidentialJSONValue]
    ) throws(ConfidentialCanonicalJSONError) -> Data {
        guard !operation.isEmpty,
              TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(membershipId) else {
            throw .invalidUUID
        }
        if let roomId, !TrustPolicy.canonicalNonNilUUID(roomId) {
            throw .invalidUUID
        }
        guard unsignedBody["signature"] == nil else {
            throw .invalidInput
        }
        let tuple: ConfidentialJSONValue = .array([
            .string(operation),
            .string(organisationId),
            .string(membershipId),
            roomId.map(ConfidentialJSONValue.string) ?? .null,
            .object(unsignedBody),
        ])
        let encoded = try ConfidentialCanonicalJSON.encode(tuple)
        var preimage = Data(capacity: domainPrefix.count + encoded.count)
        preimage.append(domainPrefix)
        preimage.append(encoded)
        return preimage
    }

    /// Signs a typed relay statement and returns the exact verbatim UTF-8 JSON body to send over HTTP.
    public static func sign(
        statement: ConfidentialRelayStatement,
        organisationId: String,
        membershipId: String,
        signer: any ConfidentialRelaySigner
    ) throws -> SignedConfidentialRelayRequest {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(membershipId) else {
            throw ConfidentialCanonicalJSONError.invalidUUID
        }
        guard signer.publicKey.count == 32 else {
            throw ConfidentialCanonicalJSONError.invalidInput
        }
        let (operation, roomId, unsigned, maxBodyBytes) = try buildUnsignedFields(
            statement,
            organisationId: organisationId,
            membershipId: membershipId,
            deviceSigningKey: signer.publicKey
        )
        let preimage = try signingPreimage(
            operation: operation.rawValue,
            organisationId: organisationId,
            membershipId: membershipId,
            roomId: roomId,
            unsignedBody: unsigned
        )
        let signature = try signer.sign(preimage: preimage)
        guard signature.count == 64 else {
            throw ConfidentialCanonicalJSONError.invalidSignature
        }
        var signedFields = unsigned
        signedFields["signature"] = .string(signature.base64EncodedString())
        let body = try ConfidentialCanonicalJSON.encode(.object(signedFields))
        guard body.count <= maxBodyBytes else {
            throw ConfidentialCanonicalJSONError.capacityExceeded
        }
        return SignedConfidentialRelayRequest(operation: operation, roomId: roomId, body: body)
    }

    /// Endorses `self-signing-key` and `device-verification` statements and signs the complete
    /// `publish-verification-bundle` relay request.
    public static func prepareVerificationBundle(
        deviceId: String,
        revision: UInt64,
        organisationId: String,
        membershipId: String,
        masterSigner: any ConfidentialRelaySigner,
        selfSigningSigner: any ConfidentialRelaySigner,
        deviceSigner: any ConfidentialRelaySigner
    ) throws -> SignedConfidentialRelayRequest {
        let masterKey = masterSigner.publicKey
        let selfSigningKey = selfSigningSigner.publicKey
        let deviceSigningKey = deviceSigner.publicKey
        guard masterKey.count == 32, selfSigningKey.count == 32, deviceSigningKey.count == 32,
              masterKey != selfSigningKey, masterKey != deviceSigningKey, selfSigningKey != deviceSigningKey else {
            throw ConfidentialCanonicalJSONError.invalidInput
        }
        let crossStatement = try verificationStatement(
            organisationId: organisationId,
            membershipId: membershipId,
            deviceId: deviceId,
            revision: revision,
            masterKeyBase64: masterKey.base64EncodedString(),
            selfSigningKeyBase64: selfSigningKey.base64EncodedString(),
            signingKeyBase64: deviceSigningKey.base64EncodedString(),
            purpose: "self-signing-key"
        )
        let deviceStatement = try verificationStatement(
            organisationId: organisationId,
            membershipId: membershipId,
            deviceId: deviceId,
            revision: revision,
            masterKeyBase64: masterKey.base64EncodedString(),
            selfSigningKeyBase64: selfSigningKey.base64EncodedString(),
            signingKeyBase64: deviceSigningKey.base64EncodedString(),
            purpose: "device-verification"
        )
        let crossSig = try masterSigner.sign(preimage: crossStatement)
        let deviceSig = try selfSigningSigner.sign(preimage: deviceStatement)
        return try sign(
            statement: .publishVerificationBundle(
                deviceId: deviceId,
                revision: revision,
                masterKey: masterKey,
                selfSigningKey: selfSigningKey,
                crossSigningSignature: crossSig,
                deviceSignature: deviceSig
            ),
            organisationId: organisationId,
            membershipId: membershipId,
            signer: deviceSigner
        )
    }

    /// Builds the exact domain-separated cross-signing JSON statement verified by
    /// `apps/server/apps/confidential/services.py::verification_statement`.
    public static func verificationStatement(
        organisationId: String,
        membershipId: String,
        deviceId: String,
        revision: UInt64,
        masterKeyBase64: String,
        selfSigningKeyBase64: String,
        signingKeyBase64: String,
        purpose: String
    ) throws(ConfidentialCanonicalJSONError) -> Data {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(membershipId),
              TrustPolicy.canonicalNonNilUUID(deviceId) else {
            throw .invalidUUID
        }
        guard (1...ConfidentialCanonicalJSON.maxSafeInteger).contains(revision),
              purpose == "self-signing-key" || purpose == "device-verification" else {
            throw .invalidInput
        }
        return try ConfidentialCanonicalJSON.encode(.object([
            "deviceId": .string(deviceId),
            "masterKey": .string(masterKeyBase64),
            "membershipId": .string(membershipId),
            "organisationId": .string(organisationId),
            "purpose": .string(purpose),
            "revision": .uint(revision),
            "selfSigningKey": .string(selfSigningKeyBase64),
            "signingKey": .string(signingKeyBase64),
        ]))
    }

    /// Eight 4-digit groups over a domain-separated SHA-256 of the device's public master key.
    public static func crossSigningSecurityCode(
        organisationId: String,
        deviceId: String,
        masterKey: Data
    ) throws(ConfidentialCanonicalJSONError) -> [String] {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(deviceId) else {
            throw .invalidUUID
        }
        guard masterKey.count == 32 else { throw .invalidInput }
        var input = Data("kodera-cross-signing-code-v1\0\(organisationId)\0\(deviceId)\0".utf8)
        input.append(masterKey)
        let digest = Array(SHA256.hash(data: input))
        var groups: [String] = []
        groups.reserveCapacity(8)
        for index in 0..<8 {
            let offset = index * 4
            let word = (UInt32(digest[offset]) << 24)
                | (UInt32(digest[offset + 1]) << 16)
                | (UInt32(digest[offset + 2]) << 8)
                | UInt32(digest[offset + 3])
            groups.append(String(format: "%04u", word % 10_000))
        }
        return groups
    }

    private static func buildUnsignedFields(
        _ statement: ConfidentialRelayStatement,
        organisationId: String,
        membershipId: String,
        deviceSigningKey: Data
    ) throws(ConfidentialCanonicalJSONError) -> (ConfidentialRelayOperation, String?, [String: ConfidentialJSONValue], Int) {
        switch statement {
        case let .registerDevice(signingKey):
            guard signingKey.count == 32 else { throw .invalidInput }
            return (.registerDevice, nil, ["signingKey": .string(signingKey.base64EncodedString())], 4_096)

        case let .revokeDevice(deviceId, targetDeviceId):
            guard TrustPolicy.canonicalNonNilUUID(deviceId),
                  TrustPolicy.canonicalNonNilUUID(targetDeviceId) else { throw .invalidUUID }
            return (.revokeDevice, nil, [
                "deviceId": .string(deviceId),
                "targetDeviceId": .string(targetDeviceId),
            ], 4_096)

        case let .publishKeyPackage(deviceId, keyPackage):
            guard TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidUUID }
            guard (1...maxKeyPackageBytes).contains(keyPackage.count) else { throw .invalidInput }
            return (.publishKeyPackage, nil, [
                "deviceId": .string(deviceId),
                "keyPackage": .string(keyPackage.base64EncodedString()),
            ], 32_768)

        case let .createRoom(deviceId, channelId, algorithm):
            guard TrustPolicy.canonicalNonNilUUID(deviceId),
                  TrustPolicy.canonicalNonNilUUID(channelId) else { throw .invalidUUID }
            return (.createRoom, nil, [
                "algorithm": .string(algorithm.rawValue),
                "channelId": .string(channelId),
                "deviceId": .string(deviceId),
            ], 4_096)

        case let .claimKeyPackage(roomId, deviceId, targetDeviceId, epoch):
            guard TrustPolicy.canonicalNonNilUUID(roomId),
                  TrustPolicy.canonicalNonNilUUID(deviceId),
                  TrustPolicy.canonicalNonNilUUID(targetDeviceId) else { throw .invalidUUID }
            guard epoch <= ConfidentialCanonicalJSON.maxSafeInteger else { throw .invalidInteger }
            return (.claimKeyPackage, roomId, [
                "deviceId": .string(deviceId),
                "epoch": .uint(epoch),
                "targetDeviceId": .string(targetDeviceId),
            ], 4_096)

        case let .commitEpoch(roomId, deviceId, epoch, deviceIds, ciphertext, welcome):
            guard TrustPolicy.canonicalNonNilUUID(roomId),
                  TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidUUID }
            guard epoch <= ConfidentialCanonicalJSON.maxSafeInteger else { throw .invalidInteger }
            guard (1...maxParticipants).contains(deviceIds.count),
                  deviceIds.allSatisfy(TrustPolicy.canonicalNonNilUUID),
                  Set(deviceIds).count == deviceIds.count,
                  deviceIds.contains(deviceId) else { throw .invalidInput }
            guard (16...maxHandshakeCiphertextBytes).contains(ciphertext.count) else { throw .invalidInput }
            var fields: [String: ConfidentialJSONValue] = [
                "ciphertext": .string(ciphertext.base64EncodedString()),
                "deviceId": .string(deviceId),
                "deviceIds": .array(deviceIds.map(ConfidentialJSONValue.string)),
                "epoch": .uint(epoch),
            ]
            if let welcome {
                guard (16...maxHandshakeCiphertextBytes).contains(welcome.count) else { throw .invalidInput }
                fields["welcome"] = .string(welcome.base64EncodedString())
            }
            return (.commitEpoch, roomId, fields, maxCommitBodyBytes)

        case let .retireRoomDevice(roomId, deviceId, targetDeviceId, epoch):
            guard TrustPolicy.canonicalNonNilUUID(roomId),
                  TrustPolicy.canonicalNonNilUUID(deviceId),
                  TrustPolicy.canonicalNonNilUUID(targetDeviceId) else { throw .invalidUUID }
            guard epoch <= ConfidentialCanonicalJSON.maxSafeInteger else { throw .invalidInteger }
            return (.retireRoomDevice, roomId, [
                "deviceId": .string(deviceId),
                "epoch": .uint(epoch),
                "targetDeviceId": .string(targetDeviceId),
            ], 4_096)

        case let .sendApplication(roomId, deviceId, epoch, ciphertext):
            guard TrustPolicy.canonicalNonNilUUID(roomId),
                  TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidUUID }
            guard epoch <= ConfidentialCanonicalJSON.maxSafeInteger else { throw .invalidInteger }
            guard (16...maxApplicationCiphertextBytes).contains(ciphertext.count) else { throw .invalidInput }
            return (.sendApplication, roomId, [
                "ciphertext": .string(ciphertext.base64EncodedString()),
                "deviceId": .string(deviceId),
                "epoch": .uint(epoch),
            ], maxSendBodyBytes)

        case let .publishVerificationBundle(deviceId, revision, masterKey, selfSigningKey, crossSigningSignature, deviceSignature):
            guard TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidUUID }
            guard (1...ConfidentialCanonicalJSON.maxSafeInteger).contains(revision),
                  masterKey.count == 32,
                  selfSigningKey.count == 32,
                  masterKey != selfSigningKey,
                  masterKey != deviceSigningKey,
                  selfSigningKey != deviceSigningKey,
                  crossSigningSignature.count == 64,
                  deviceSignature.count == 64 else { throw .invalidInput }
            let masterB64 = masterKey.base64EncodedString()
            let selfSigningB64 = selfSigningKey.base64EncodedString()
            let deviceKeyB64 = deviceSigningKey.base64EncodedString()
            let crossStmt = try verificationStatement(
                organisationId: organisationId,
                membershipId: membershipId,
                deviceId: deviceId,
                revision: revision,
                masterKeyBase64: masterB64,
                selfSigningKeyBase64: selfSigningB64,
                signingKeyBase64: deviceKeyB64,
                purpose: "self-signing-key"
            )
            let deviceStmt = try verificationStatement(
                organisationId: organisationId,
                membershipId: membershipId,
                deviceId: deviceId,
                revision: revision,
                masterKeyBase64: masterB64,
                selfSigningKeyBase64: selfSigningB64,
                signingKeyBase64: deviceKeyB64,
                purpose: "device-verification"
            )
            guard CryptoKitEd25519RelaySigner.verify(signature: crossSigningSignature, preimage: crossStmt, publicKey: masterKey),
                  CryptoKitEd25519RelaySigner.verify(signature: deviceSignature, preimage: deviceStmt, publicKey: selfSigningKey) else {
                throw .invalidSignature
            }
            return (.publishVerificationBundle, nil, [
                "crossSigningSignature": .string(crossSigningSignature.base64EncodedString()),
                "deviceId": .string(deviceId),
                "deviceSignature": .string(deviceSignature.base64EncodedString()),
                "masterKey": .string(masterB64),
                "revision": .uint(revision),
                "selfSigningKey": .string(selfSigningB64),
            ], maxVerificationBundleBodyBytes)

        case let .publishKeyBackup(deviceId, backupEpoch, capsule):
            guard TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidUUID }
            guard (1...ConfidentialCanonicalJSON.maxSafeInteger).contains(backupEpoch),
                  (42...Kvkb1.maxRelayCapsuleBytes).contains(capsule.count) else { throw .invalidInput }
            return (.publishKeyBackup, nil, [
                "backupEpoch": .uint(backupEpoch),
                "capsule": .string(capsule.base64EncodedString()),
                "deviceId": .string(deviceId),
            ], maxKeyBackupBodyBytes)
        }
    }
}
