import CryptoKit
import Foundation
import XCTest
@testable import KoderaDomain

final class Kvkb1Tests: XCTestCase {
    private var root: URL {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<7 { url.deleteLastPathComponent() }
        return url
    }
    private let org = "01950000-0000-7000-8000-0000000000a1"
    private let account = "01950000-0000-7000-8000-0000000000b1"
    private func context(_ epoch: UInt64 = 1) -> Kvkb1Context {
        Kvkb1Context(organisationId: org, accountId: account, backupEpoch: epoch)
    }
    private func hex(_ value: String) throws -> Data { try KoderaMobileFfiBridge.decodeHex(value) }
    private func fixtures() throws -> [[String]] {
        try String(contentsOf: root.appendingPathComponent("apps/ios/fixtures/kvkb1-web-v1.tsv"), encoding: .utf8)
            .split(separator: "\n").filter { !$0.hasPrefix("#") }.map { $0.components(separatedBy: "\t") }
    }
    private func frame(_ header: Data, _ ciphertext: Data = Data(repeating: 0xaa, count: 17)) -> Data {
        var size = UInt32(header.count).bigEndian
        return Data("KVKB1".utf8) + withUnsafeBytes(of: &size) { Data($0) } + header + ciphertext
    }
    private func rewrite(_ capsule: Data, _ transform: (String) -> String) throws -> Data {
        let h = try Kvkb1.parseKvkb1Capsule(capsule)
        let header = String(decoding: capsule[9..<h.ciphertextOffset], as: UTF8.self)
        return frame(Data(transform(header).utf8), capsule.suffix(h.ciphertextLength))
    }

    func testEveryAuthoritativeRelayVector() throws {
        let data = try Data(contentsOf: root.appendingPathComponent("packages/kodera-rs/vectors/kvkb1-v1.json"))
        let corpus = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        for category in ["valid", "invalid"] {
            let vectors = try XCTUnwrap(corpus[category] as? [[String: Any]])
            XCTAssertEqual(vectors.count, category == "valid" ? 2 : 9)
            for v in vectors {
                let name = try XCTUnwrap(v["name"] as? String)
                let capsule = try XCTUnwrap(Data(base64Encoded: XCTUnwrap(v["capsuleBase64"] as? String)))
                let c = Kvkb1Context(organisationId: try XCTUnwrap(v["organisationId"] as? String), accountId: try XCTUnwrap(v["accountId"] as? String), backupEpoch: try XCTUnwrap(v["backupEpoch"] as? NSNumber).uint64Value)
                if category == "valid" {
                    let h = try Kvkb1.validateRelayKvkb1Capsule(capsule, context: c)
                    XCTAssertEqual(String(decoding: h.aadBytes, as: UTF8.self), v["aadJson"] as? String, name)
                    XCTAssertEqual(h.kdfKind, v["kdfKind"] as? String, name)
                    XCTAssertEqual(h.iterations, (v["iterations"] as? NSNumber)?.uint32Value, name)
                    XCTAssertEqual(Kvkb1.capsuleSha256(capsule), v["capsuleSha256"] as? String, name)
                } else { XCTAssertThrowsError(try Kvkb1.validateRelayKvkb1Capsule(capsule, context: c), name) }
            }
        }
    }

    func testWebCryptoGoldenVectorsOpenAndSealByteForByte() throws {
        for f in try fixtures() {
            let secret = try hex(f[4]), plaintext = try hex(f[5]), capsule = try XCTUnwrap(Data(base64Encoded: f[6]))
            let c = context(try XCTUnwrap(UInt64(f[3])))
            let count = try XCTUnwrap(UInt32(f[2]))
            XCTAssertEqual(try Kvkb1.seal(plaintext, context: c, secret: secret, kind: f[1], iterations: count,
                                         salt: Data(0..<16), iv: Data(16..<28)), capsule, f[0])
            XCTAssertEqual(Kvkb1.capsuleSha256(capsule), f[7])
            let opened: Data
            if f[1] == "recovery-key" {
                XCTAssertEqual(try Kvkb1.formatRecoveryKey(secret), f[8])
                XCTAssertEqual(try Kvkb1.parseRecoveryKey(f[8].uppercased()), secret)
                XCTAssertThrowsError(try Kvkb1.parseRecoveryKey(String(f[8].dropLast()) + "0"))
                opened = try Kvkb1.openKvkb1WithRecoveryKey(capsule, context: c, recoveryKey: secret, expectedCapsuleSha256: f[7])
            } else {
                opened = try Kvkb1.openKvkb1WithPassphrase(capsule, context: c, passphrase: String(decoding: secret, as: UTF8.self), expectedCapsuleSha256: f[7])
            }
            XCTAssertEqual(opened, plaintext, f[0])
        }
    }

    func testWrongCredentialsBindingsDigestAndEveryRecoveryFrameByteFailClosed() throws {
        let f = try XCTUnwrap(fixtures().first), capsule = try XCTUnwrap(Data(base64Encoded: f[6])), secret = try hex(f[4])
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(capsule, context: context(), recoveryKey: Data(repeating: 0xff, count: 32)))
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(capsule, context: context(), recoveryKey: secret, expectedCapsuleSha256: String(repeating: "0", count: 64)))
        for c in [Kvkb1Context(organisationId: account, accountId: account, backupEpoch: 1), Kvkb1Context(organisationId: org, accountId: org, backupEpoch: 1), context(2)] {
            XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(capsule, context: c, recoveryKey: secret))
        }
        for index in 0..<capsule.count {
            var mutated = capsule; mutated[index] ^= 1
            XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(mutated, context: context(), recoveryKey: secret), "byte \(index)")
        }
        // Supply matching new context: the authenticated header still must refuse.
        let tampered = try rewrite(capsule) { $0.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",2,\"recovery-key") }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(tampered, context: context(2), recoveryKey: secret))
        let pass = try XCTUnwrap(fixtures().first { $0[0] == "passphrase" })
        let passCapsule = try XCTUnwrap(Data(base64Encoded: pass[6]))
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithPassphrase(passCapsule, context: context(2), passphrase: "Wrong public passphrase"))
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(passCapsule, context: context(2), recoveryKey: secret))
    }

    func testStructuralBoundsAndCanonicalRefusals() throws {
        let f = try XCTUnwrap(fixtures().first), capsule = try XCTUnwrap(Data(base64Encoded: f[6]))
        let h = try Kvkb1.parseKvkb1Capsule(capsule)
        let header = String(decoding: capsule[9..<h.ciphertextOffset], as: UTF8.self)
        let maximumEpoch = try rewrite(capsule) {
            $0.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",9007199254740991,\"recovery-key")
        }
        XCTAssertEqual(try Kvkb1.validateRelayKvkb1Capsule(maximumEpoch, context: context(Kvkb1.maxEpoch)).context.backupEpoch, Kvkb1.maxEpoch)
        let malformed = [
            header.replacingOccurrences(of: "[\"", with: "[ \""),
            header.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",01,\"recovery-key"),
            header.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",1.0,\"recovery-key"),
            header.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",0,\"recovery-key"),
            header.replacingOccurrences(of: "\",1,\"recovery-key", with: "\",9007199254740992,\"recovery-key"),
            header.replacingOccurrences(of: "recovery-key\",0", with: "passphrase\",599999"),
            header.replacingOccurrences(of: "recovery-key\",0", with: "passphrase\",2000001"),
            header.replacingOccurrences(of: "recovery-key", with: "unknown"),
            header.replacingOccurrences(of: org, with: "\\u0030" + org.dropFirst()),
            header.replacingOccurrences(of: org, with: " " + org),
            header.replacingOccurrences(of: org, with: String(repeating: "a", count: 257)),
            header.replacingOccurrences(of: "AAECAwQFBgcICQoLDA0ODw==", with: "AAECAwQFBgcICQoLDA0ODx=="),
            header.replacingOccurrences(of: "EBESExQVFhcYGRob", with: "EBESExQVFhcYGRo="),
            header + "\n", String(header.dropLast()) + ",null]",
        ]
        for value in malformed { XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(frame(Data(value.utf8))), value) }
        for size in [0, 1, 41, h.ciphertextOffset - 1, h.ciphertextOffset, h.ciphertextOffset + 16] {
            XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(Data(capsule.prefix(size))))
        }
        for size: UInt32 in [0, 2049, .max] {
            var mutated = capsule
            for i in 0..<4 { mutated[5+i] = UInt8(truncatingIfNeeded: size >> (24 - i * 8)) }
            XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(mutated))
        }
        XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(capsule, maxCapsuleBytes: capsule.count - 1))
        XCTAssertThrowsError(try Kvkb1.validateRelayKvkb1Capsule(Data(repeating: 0, count: 262_145), context: context()))
        for id in ["", org.uppercased(), "00000000-0000-0000-0000-000000000000", "not-a-uuid"] {
            XCTAssertThrowsError(try Kvkb1.validateRelayKvkb1Capsule(capsule, context: Kvkb1Context(organisationId: id, accountId: account, backupEpoch: 1)))
        }
        var invalidUtf8 = Data(header.utf8); invalidUtf8[2] = 0xff
        XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(frame(invalidUtf8)))
        let bomHeader = Data([0xef, 0xbb, 0xbf]) + Data(header.utf8)
        XCTAssertThrowsError(try Kvkb1.parseKvkb1Capsule(frame(bomHeader))) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidHeader)
        }
        // Structural parser admits printable non-UUID principals; relay requires canonical UUIDs.
        let generic = try rewrite(capsule) { $0.replacingOccurrences(of: org, with: "tenant,example") }
        XCTAssertEqual(try Kvkb1.parseKvkb1Capsule(generic).context.organisationId, "tenant,example")
        XCTAssertThrowsError(try Kvkb1.validateRelayKvkb1Capsule(generic, context: context()))
    }

    func testAuthenticatedOversizedPlaintextThrowsCapsuleBounds() throws {
        let f = try XCTUnwrap(fixtures().first { $0[1] == "recovery-key" })
        let capsule = try XCTUnwrap(Data(base64Encoded: f[6])), secret = try hex(f[4])
        let h = try Kvkb1.parseKvkb1Capsule(capsule)
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret), salt: h.salt,
                                         info: h.aadBytes, outputByteCount: 32)
        let sealed = try AES.GCM.seal(Data(repeating: 0, count: Kvkb1.maxPlaintextBytes + 1), using: key,
                                      nonce: AES.GCM.Nonce(data: h.iv), authenticating: h.aadBytes)
        let oversized = frame(Data(capsule[9..<h.ciphertextOffset]), sealed.ciphertext + sealed.tag)
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithRecoveryKey(oversized, context: context(), recoveryKey: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .capsuleBounds)
        }
    }

    func testProductionRandomnessRoundTripsAndInputBounds() throws {
        let secret = Data(0..<32), plaintext = Data("public vault bytes".utf8)
        let a = try Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context: context(), recoveryKey: secret)
        let b = try Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context: context(), recoveryKey: secret)
        XCTAssertNotEqual(a, b)
        XCTAssertEqual(try Kvkb1.openKvkb1WithRecoveryKey(a, context: context(), recoveryKey: secret), plaintext)
        let passphrase = "Public roundtrip passphrase"
        let p = try Kvkb1.sealKvkb1WithPassphrase(plaintext, context: context(), passphrase: passphrase)
        XCTAssertEqual(try Kvkb1.openKvkb1WithPassphrase(p, context: context(), passphrase: passphrase), plaintext)
        XCTAssertEqual(secret, Data(0..<32))
        for value in [Data(), Data(repeating: 0, count: Kvkb1.maxPlaintextBytes + 1)] {
            XCTAssertThrowsError(try Kvkb1.sealKvkb1WithRecoveryKey(value, context: context(), recoveryKey: secret))
        }
        XCTAssertThrowsError(try Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context: context(), recoveryKey: Data(count: 31)))
        for count: UInt32 in [0, 599_999, 2_000_001] {
            XCTAssertThrowsError(try Kvkb1.sealKvkb1WithPassphrase(plaintext, context: context(), passphrase: passphrase, iterations: count))
        }
        for value in ["short", String(repeating: "x", count: 1025)] {
            XCTAssertThrowsError(try Kvkb1.sealKvkb1WithPassphrase(plaintext, context: context(), passphrase: value))
        }
    }

    func testMobileBackupEpochCapAllowsUInt32MaxAndRejectsOverflow() throws {
        let secret = Data(0..<32)
        let salt = Data(16..<32)
        let plaintext = Data("mobile sealed payload".utf8)

        XCTAssertEqual(Kvkb1.maxMobileBackupEpoch, UInt64(UInt32.max))

        let maxCtx = context(Kvkb1.maxMobileBackupEpoch)
        let sealedRecovery = try Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context: maxCtx, recoveryKey: secret)
        XCTAssertEqual(try Kvkb1.openKvkb1WithRecoveryKey(sealedRecovery, context: maxCtx, recoveryKey: secret), plaintext)

        let sealedMobile = try Kvkb1.sealMobileKvkb1WithSecret(
            plaintext,
            context: maxCtx,
            kdfKind: "passphrase",
            iterations: 600_000,
            secret32: secret,
            explicitSalt: salt
        )
        XCTAssertEqual(try Kvkb1.openKvkb1WithSecret(sealedMobile, context: maxCtx, secret32: secret), plaintext)

        let overflowCtx = context(Kvkb1.maxMobileBackupEpoch + 1)
        let zeroCtx = context(0)
        for badCtx in [overflowCtx, zeroCtx] {
            XCTAssertThrowsError(try Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context: badCtx, recoveryKey: secret)) {
                XCTAssertEqual($0 as? Kvkb1Error, .invalidEpoch)
            }
            XCTAssertThrowsError(try Kvkb1.sealKvkb1WithPassphrase(plaintext, context: badCtx, passphrase: "ValidPassphrase12")) {
                XCTAssertEqual($0 as? Kvkb1Error, .invalidEpoch)
            }
            XCTAssertThrowsError(try Kvkb1.sealMobileKvkb1WithSecret(
                plaintext,
                context: badCtx,
                kdfKind: "recovery-key",
                iterations: 0,
                secret32: secret
            )) {
                XCTAssertEqual($0 as? Kvkb1Error, .invalidEpoch)
            }
        }
    }

    func testPassphraseUtf16BoundsAndLoneSurrogateRejection() throws {
        // Exactly 12 and 1024 UTF-16 code units pass.
        XCTAssertEqual(try Kvkb1.validatePassphrase(String(repeating: "a", count: 12)).count, 12)
        XCTAssertEqual(try Kvkb1.validatePassphrase(String(repeating: "a", count: 1024)).count, 1024)
        // 6 astral emoji = 12 UTF-16 code units -> accepted.
        let sixEmoji = String(repeating: "\u{1F512}", count: 6)
        XCTAssertEqual(sixEmoji.utf16.count, 12)
        XCTAssertEqual(try Kvkb1.validatePassphrase(sixEmoji).count, 24)
        // 11 and 1025 UTF-16 code units fail.
        for bad in [String(repeating: "a", count: 11), String(repeating: "a", count: 1025), String(repeating: "\u{1F512}", count: 513)] {
            XCTAssertThrowsError(try Kvkb1.validatePassphrase(bad)) {
                XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
            }
        }
        // Lone high and lone low UTF-16 surrogates (raw UTF-16 and NSString) must fail before KDF.
        let loneHighUnits: [unichar] = [0xD800] + Array("abcdefghijk".utf16)
        let loneHigh = NSString(characters: loneHighUnits, length: loneHighUnits.count)
        XCTAssertEqual(loneHigh.length, 12)
        XCTAssertThrowsError(try Kvkb1.validatePassphrase(loneHigh)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        XCTAssertThrowsError(try Kvkb1.validatePassphraseUTF16(loneHighUnits)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        let loneLowUnits: [unichar] = Array("abcdefghijk".utf16) + [0xDC00]
        let loneLow = NSString(characters: loneLowUnits, length: loneLowUnits.count)
        XCTAssertEqual(loneLow.length, 12)
        XCTAssertThrowsError(try Kvkb1.validatePassphrase(loneLow)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        XCTAssertThrowsError(try Kvkb1.validatePassphraseUTF16(loneLowUnits)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        // Reversed surrogate pair (low followed by high) must also fail.
        let reversedPair: [UInt16] = [0xDC00, 0xD800] + Array("abcdefghij".utf16)
        XCTAssertThrowsError(try Kvkb1.validatePassphraseUTF16(reversedPair)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
    }

    func testRecoveryKeyChecksumRejectionBeforeKdf() throws {
        let key = Data((0..<32).map { UInt8($0 * 7 & 0xff) })
        let formatted = try Kvkb1.formatRecoveryKey(key)
        XCTAssertEqual(formatted.split(separator: "-").count, 17)
        XCTAssertEqual(try Kvkb1.parseRecoveryKey(formatted), key)
        XCTAssertEqual(try Kvkb1.parseRecoveryKey(formatted.uppercased()), key)

        // Flip last hex digit (checksum mismatch).
        let lastChar = formatted.last!
        let flippedChar: Character = (lastChar == "0") ? "1" : "0"
        let badChecksum = String(formatted.dropLast()) + String(flippedChar)
        XCTAssertThrowsError(try Kvkb1.parseRecoveryKey(badChecksum)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        // Flip first hex digit (body mutated against checksum).
        let firstChar = formatted.first!
        let flippedFirst: Character = (firstChar == "0") ? "1" : "0"
        let badBody = String(flippedFirst) + String(formatted.dropFirst())
        XCTAssertThrowsError(try Kvkb1.parseRecoveryKey(badBody)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        // Truncated group count or bad separator.
        XCTAssertThrowsError(try Kvkb1.parseRecoveryKey(String(formatted.dropLast(5)))) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
    }

    func testAuthenticationFailedIsStrictlySeparatedFromStructuralErrors() throws {
        let secret = Data(repeating: 0x22, count: 32)
        let wrongSecret = Data(repeating: 0x33, count: 32)
        let plaintext = Data("confidential vault backup".utf8)
        let ctx = context(3)
        let capsule = try Kvkb1.sealMobileKvkb1WithSecret(
            plaintext,
            context: ctx,
            kdfKind: "recovery-key",
            iterations: 0,
            secret32: secret
        )

        // Wrong secret -> strictly authenticationFailed.
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(capsule, context: ctx, secret32: wrongSecret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .authenticationFailed)
        }
        // Tampered GCM tag byte -> strictly authenticationFailed.
        var tamperedTag = capsule
        tamperedTag[tamperedTag.count - 1] ^= 0x01
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(tamperedTag, context: ctx, secret32: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .authenticationFailed)
        }

        // Every structural error must remain distinct from authenticationFailed.
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(Data(repeating: 0, count: 10), context: ctx, secret32: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .capsuleBounds)
        }
        var badMagic = capsule
        badMagic[0] = UInt8(ascii: "X")
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(badMagic, context: ctx, secret32: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidMagic)
        }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(
            capsule,
            context: Kvkb1Context(organisationId: account, accountId: account, backupEpoch: 3),
            secret32: secret
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .organisationMismatch)
        }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(
            capsule,
            context: Kvkb1Context(organisationId: org, accountId: org, backupEpoch: 3),
            secret32: secret
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .accountMismatch)
        }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(capsule, context: context(4), secret32: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .backupEpochMismatch)
        }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(
            capsule,
            context: ctx,
            secret32: secret,
            expectedCapsuleSha256: String(repeating: "0", count: 64)
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidHeader)
        }
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(capsule, context: ctx, secret32: Data(count: 16))) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
        let truncated = Data(capsule.prefix(try Kvkb1.parseKvkb1Capsule(capsule).ciphertextOffset + 16))
        XCTAssertThrowsError(try Kvkb1.openKvkb1WithSecret(truncated, context: ctx, secret32: secret)) {
            XCTAssertEqual($0 as? Kvkb1Error, .ciphertextTooShort)
        }
    }

    func testSealedBoxConstructionErrorsAreDistinctFromAuthenticationFailed() throws {
        // Empty ciphertext -> ciphertextTooShort (never authenticationFailed)
        XCTAssertThrowsError(try Kvkb1.constructSealedBox(
            iv: Data(repeating: 1, count: 12),
            ciphertext: Data(),
            tag: Data(repeating: 2, count: 16)
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .ciphertextTooShort)
        }
        // Short GCM tag -> ciphertextTooShort (never authenticationFailed)
        XCTAssertThrowsError(try Kvkb1.constructSealedBox(
            iv: Data(repeating: 1, count: 12),
            ciphertext: Data([0xaa]),
            tag: Data(repeating: 2, count: 15)
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .ciphertextTooShort)
        }
        // Invalid nonce length (0 bytes) -> invalidEncoding (never authenticationFailed)
        XCTAssertThrowsError(try Kvkb1.constructSealedBox(
            iv: Data(),
            ciphertext: Data([0xaa]),
            tag: Data(repeating: 2, count: 16)
        )) {
            XCTAssertEqual($0 as? Kvkb1Error, .invalidEncoding)
        }
    }

    func testWebInteropRestoreAcceptsEpochsAboveUInt32MaxUpToMaxSafeInteger() throws {
        let secret = Data(repeating: 0x42, count: 32)
        let plaintext = Data("web-sealed archive above uint32".utf8)
        let webEpochs: [UInt64] = [Kvkb1.maxMobileBackupEpoch + 1, Kvkb1.maxEpoch]
        for epoch in webEpochs {
            let ctx = context(epoch)
            // Mobile sealing refuses > UInt32.max
            XCTAssertThrowsError(try Kvkb1.sealMobileKvkb1WithSecret(
                plaintext,
                context: ctx,
                kdfKind: "recovery-key",
                iterations: 0,
                secret32: secret
            )) {
                XCTAssertEqual($0 as? Kvkb1Error, .invalidEpoch)
            }
            // Web-sealed capsule (via internal seal supporting up to maxEpoch) inspects & opens cleanly!
            let webCapsule = try Kvkb1.seal(
                plaintext,
                context: ctx,
                secret: secret,
                kind: "recovery-key",
                iterations: 0,
                salt: Data(0..<16),
                iv: Data(16..<28)
            )
            let header = try Kvkb1.inspectKvkb1Header(
                webCapsule,
                expectedOrganisationId: org,
                expectedAccountId: account,
                expectedEpoch: epoch
            )
            XCTAssertEqual(header.context.backupEpoch, epoch)
            let opened = try Kvkb1.openKvkb1WithSecret(webCapsule, context: ctx, secret32: secret)
            XCTAssertEqual(opened, plaintext)
        }
    }
}
