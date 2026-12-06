import CommonCrypto
import CryptoKit
import Foundation

public enum Kvkb1Error: Error, Equatable {
    case capsuleBounds, invalidMagic, invalidHeader, invalidPrincipal, invalidEpoch
    case invalidKdfParameters, invalidEncoding, ciphertextTooShort
    case organisationMismatch, accountMismatch, epochMismatch, authenticationFailed
}

public struct Kvkb1Context: Sendable {
    public let organisationId: String
    public let accountId: String
    public let backupEpoch: UInt64

    public init(organisationId: String, accountId: String, backupEpoch: UInt64) {
        self.organisationId = organisationId
        self.accountId = accountId
        self.backupEpoch = backupEpoch
    }
}

public struct ParsedKvkb1Header: Sendable {
    public let context: Kvkb1Context
    public let kdfKind: String
    public let iterations: UInt32
    public let salt: Data
    public let iv: Data
    public let aadBytes: Data
    public let ciphertextOffset: Int
    public let ciphertextLength: Int
}

/// Byte grammar shared with the Rust relay; the GCM AAD excludes salt and IV.
public enum Kvkb1 {
    public static let maxRelayCapsuleBytes = 262_144
    public static let maxPlaintextBytes = 20 * 1024 * 1024
    public static let maxEpoch: UInt64 = 9_007_199_254_740_991

    public static func parseKvkb1Capsule(
        _ capsule: Data, maxCapsuleBytes: Int = maxRelayCapsuleBytes
    ) throws -> ParsedKvkb1Header {
        // Normalize indices so Data slices are accepted as input too.
        guard capsule.count >= 42, capsule.count <= maxCapsuleBytes else { throw Kvkb1Error.capsuleBounds }
        let bytes = [UInt8](capsule)
        guard bytes.prefix(5) == Array("KVKB1".utf8)[...] else { throw Kvkb1Error.invalidMagic }
        let length = bytes[5..<9].reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        guard (1...2048).contains(length), bytes.count >= 9 + Int(length) else { throw Kvkb1Error.invalidHeader }
        let offset = 9 + Int(length)
        guard bytes.count - offset >= 17 else { throw Kvkb1Error.ciphertextTooShort }
        guard bytes[9] == UInt8(ascii: "["),
              let header = String(bytes: bytes[9..<offset], encoding: .utf8),
              Data(header.utf8) == Data(bytes[9..<offset]) else { throw Kvkb1Error.invalidHeader }
        // No whitespace, escapes, exponent notation, leading zeros or extra fields.
        let pattern = #"\A\["kodera-zk-key-backup",1,"([^"\\\x00-\x1f]*)","([^"\\\x00-\x1f]*)",(0|[1-9][0-9]*),"([^"\\\x00-\x1f]*)",(0|[1-9][0-9]*),"([^"\\\x00-\x1f]*)","([^"\\\x00-\x1f]*)"\]\z"#
        let regex = try NSRegularExpression(pattern: pattern)
        guard let match = regex.firstMatch(in: header, range: NSRange(header.startIndex..., in: header)) else {
            throw Kvkb1Error.invalidHeader
        }
        func field(_ index: Int) -> String { String(header[Range(match.range(at: index), in: header)!]) }
        let org = field(1), account = field(2), kind = field(4)
        guard validPrincipal(org), validPrincipal(account) else { throw Kvkb1Error.invalidPrincipal }
        guard let epoch = UInt64(field(3)) else { throw Kvkb1Error.invalidHeader }
        guard (1...maxEpoch).contains(epoch) else { throw Kvkb1Error.invalidEpoch }
        guard let count64 = UInt64(field(5)) else { throw Kvkb1Error.invalidHeader }
        guard let count = UInt32(exactly: count64), validKdf(kind, count) else { throw Kvkb1Error.invalidKdfParameters }
        let salt = try decodeBase64(field(6), count: 16), iv = try decodeBase64(field(7), count: 12)
        let context = Kvkb1Context(organisationId: org, accountId: account, backupEpoch: epoch)
        return ParsedKvkb1Header(context: context, kdfKind: kind, iterations: count, salt: salt, iv: iv,
                                 aadBytes: aad(context, kind, count), ciphertextOffset: offset, ciphertextLength: bytes.count - offset)
    }

    public static func validateRelayKvkb1Capsule(_ capsule: Data, context: Kvkb1Context) throws -> ParsedKvkb1Header {
        try validateContext(context, relay: true)
        let parsed = try parseKvkb1Capsule(capsule)
        try validateContext(parsed.context, relay: true)
        return try bound(parsed, context)
    }

    public static func sealKvkb1WithRecoveryKey(_ plaintext: Data, context: Kvkb1Context, recoveryKey: Data) throws -> Data {
        try seal(plaintext, context: context, secret: recoveryKey, kind: "recovery-key", iterations: 0,
                 salt: random(16), iv: random(12))
    }

    public static func sealKvkb1WithPassphrase(_ plaintext: Data, context: Kvkb1Context, passphrase: String, iterations: UInt32 = 600_000) throws -> Data {
        var secret = try passphraseBytes(passphrase)
        defer { secret.resetBytes(in: 0..<secret.count) }
        return try seal(plaintext, context: context, secret: secret, kind: "passphrase", iterations: iterations,
                        salt: random(16), iv: random(12))
    }

    public static func openKvkb1WithRecoveryKey(_ capsule: Data, context: Kvkb1Context, recoveryKey: Data, expectedCapsuleSha256: String? = nil) throws -> Data {
        try open(capsule, context: context, secret: recoveryKey, kind: "recovery-key", digest: expectedCapsuleSha256)
    }

    public static func openKvkb1WithPassphrase(_ capsule: Data, context: Kvkb1Context, passphrase: String, expectedCapsuleSha256: String? = nil) throws -> Data {
        var secret = try passphraseBytes(passphrase)
        defer { secret.resetBytes(in: 0..<secret.count) }
        return try open(capsule, context: context, secret: secret, kind: "passphrase", digest: expectedCapsuleSha256)
    }

    /// Relay metadata hashes the complete opaque capsule, not the plaintext.
    public static func capsuleSha256(_ capsule: Data) -> String {
        SHA256.hash(data: capsule).map { String(format: "%02x", $0) }.joined()
    }

    public static func formatRecoveryKey(_ key: Data) throws -> String {
        guard key.count == 32 else { throw Kvkb1Error.invalidEncoding }
        let hex = (key + Data(SHA256.hash(data: key).prefix(2))).map { String(format: "%02x", $0) }.joined()
        return stride(from: 0, to: 68, by: 4).map { start in
            String(hex[hex.index(hex.startIndex, offsetBy: start)..<hex.index(hex.startIndex, offsetBy: start + 4)])
        }.joined(separator: "-")
    }

    public static func parseRecoveryKey(_ value: String) throws -> Data {
        guard value.range(of: #"\A[0-9a-fA-F]{4}(?:-[0-9a-fA-F]{4}){16}\z"#, options: .regularExpression) != nil else { throw Kvkb1Error.invalidEncoding }
        let hex = Array(value.replacingOccurrences(of: "-", with: "").utf8)
        var key = Data()
        for i in stride(from: 0, to: 64, by: 2) { key.append(UInt8(String(bytes: hex[i..<i+2], encoding: .utf8)!, radix: 16)!) }
        guard try formatRecoveryKey(key) == value.lowercased() else {
            key.resetBytes(in: 0..<key.count)
            throw Kvkb1Error.invalidEncoding
        }
        return key
    }

    // Internal deterministic seam for cross-client vectors; production always supplies fresh randomness.
    static func seal(_ plaintext: Data, context: Kvkb1Context, secret: Data, kind: String,
                     iterations: UInt32, salt: Data, iv: Data) throws -> Data {
        try validateContext(context)
        guard !plaintext.isEmpty, plaintext.count <= maxPlaintextBytes else { throw Kvkb1Error.capsuleBounds }
        guard validKdf(kind, iterations) else { throw Kvkb1Error.invalidKdfParameters }
        guard salt.count == 16, iv.count == 12 else { throw Kvkb1Error.invalidEncoding }
        let aadBytes = aad(context, kind, iterations)
        var key = try derive(secret, salt, aadBytes, kind, iterations)
        defer { key.resetBytes(in: 0..<key.count) }
        let sealed = try AES.GCM.seal(plaintext, using: SymmetricKey(data: key), nonce: AES.GCM.Nonce(data: iv), authenticating: aadBytes)
        let prefix = String(decoding: aadBytes.dropLast(), as: UTF8.self)
        let header = Data("\(prefix),\"\(salt.base64EncodedString())\",\"\(iv.base64EncodedString())\"]".utf8)
        var length = UInt32(header.count).bigEndian
        return Data("KVKB1".utf8) + withUnsafeBytes(of: &length) { Data($0) } + header + sealed.ciphertext + sealed.tag
    }

    private static func open(_ input: Data, context: Kvkb1Context, secret: Data, kind: String, digest: String?) throws -> Data {
        try validateContext(context)
        guard input.count >= 42, input.count <= maxPlaintextBytes + 4096 else { throw Kvkb1Error.capsuleBounds }
        let capsule = Data([UInt8](input))
        let h = try bound(parseKvkb1Capsule(capsule, maxCapsuleBytes: maxPlaintextBytes + 4096), context)
        guard h.kdfKind == kind else { throw Kvkb1Error.invalidKdfParameters }
        if let digest, digest != capsuleSha256(capsule) { throw Kvkb1Error.authenticationFailed }
        var key = try derive(secret, h.salt, h.aadBytes, kind, h.iterations)
        defer { key.resetBytes(in: 0..<key.count) }
        var plaintext: Data
        do {
            let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: h.iv), ciphertext: capsule[h.ciphertextOffset..<capsule.count-16], tag: capsule.suffix(16))
            plaintext = try AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: h.aadBytes)
        } catch { throw Kvkb1Error.authenticationFailed }
        guard !plaintext.isEmpty, plaintext.count <= maxPlaintextBytes else {
            plaintext.resetBytes(in: 0..<plaintext.count)
            throw Kvkb1Error.capsuleBounds
        }
        return plaintext
    }

    private static func derive(_ secret: Data, _ salt: Data, _ info: Data, _ kind: String, _ iterations: UInt32) throws -> Data {
        guard kind != "recovery-key" || secret.count == 32 else { throw Kvkb1Error.invalidEncoding }
        var hardened = Data(count: 32)
        defer { hardened.resetBytes(in: 0..<hardened.count) }
        if kind == "passphrase" {
            let status = hardened.withUnsafeMutableBytes { output in
                secret.withUnsafeBytes { password in
                    salt.withUnsafeBytes { saltBytes in
                        CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), password.baseAddress!.assumingMemoryBound(to: Int8.self), secret.count,
                                           saltBytes.baseAddress!.assumingMemoryBound(to: UInt8.self), salt.count,
                                           CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA512), iterations,
                                           output.baseAddress!.assumingMemoryBound(to: UInt8.self), 32)
                    }
                }
            }
            guard status == kCCSuccess else { throw Kvkb1Error.authenticationFailed }
        } else { hardened = Data([UInt8](secret)) }
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: hardened), salt: salt, info: info, outputByteCount: 32)
        return key.withUnsafeBytes { Data($0) }
    }

    private static func passphraseBytes(_ value: String) throws -> Data {
        guard (12...1024).contains(value.utf16.count) else { throw Kvkb1Error.invalidEncoding }
        return Data(value.utf8)
    }
    private static func random(_ count: Int) -> Data {
        var rng = SystemRandomNumberGenerator()
        return Data((0..<count).map { _ in UInt8.random(in: .min ... .max, using: &rng) })
    }
    private static func validPrincipal(_ value: String) -> Bool {
        !value.isEmpty && value.utf8.count <= 256 && value.utf8.allSatisfy { (0x21...0x7e).contains($0) && $0 != 34 && $0 != 92 }
    }
    private static func validKdf(_ kind: String, _ count: UInt32) -> Bool {
        (kind == "recovery-key" && count == 0) || (kind == "passphrase" && (600_000...2_000_000).contains(count))
    }
    private static func decodeBase64(_ value: String, count: Int) throws -> Data {
        guard let bytes = Data(base64Encoded: value), bytes.count == count, bytes.base64EncodedString() == value else { throw Kvkb1Error.invalidEncoding }
        return bytes
    }
    private static func validateContext(_ c: Kvkb1Context, relay: Bool = false) throws {
        guard validPrincipal(c.organisationId), validPrincipal(c.accountId),
              !relay || (TrustPolicy.canonicalNonNilUUID(c.organisationId) && TrustPolicy.canonicalNonNilUUID(c.accountId)) else { throw Kvkb1Error.invalidPrincipal }
        guard (1...maxEpoch).contains(c.backupEpoch) else { throw Kvkb1Error.invalidEpoch }
    }
    private static func bound(_ h: ParsedKvkb1Header, _ c: Kvkb1Context) throws -> ParsedKvkb1Header {
        guard h.context.organisationId == c.organisationId else { throw Kvkb1Error.organisationMismatch }
        guard h.context.accountId == c.accountId else { throw Kvkb1Error.accountMismatch }
        guard h.context.backupEpoch == c.backupEpoch else { throw Kvkb1Error.epochMismatch }
        return h
    }
    private static func aad(_ c: Kvkb1Context, _ kind: String, _ count: UInt32) -> Data {
        Data("[\"kodera-zk-key-backup\",1,\"\(c.organisationId)\",\"\(c.accountId)\",\(c.backupEpoch),\"\(kind)\",\(count)]".utf8)
    }
}
