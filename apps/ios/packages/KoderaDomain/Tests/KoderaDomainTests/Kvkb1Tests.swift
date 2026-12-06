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
}
