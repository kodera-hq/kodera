import CryptoKit
import Foundation
import KoderaDomain
import XCTest
@testable import KoderaClient

final class ConfidentialRelayCanonicalJSONTests: XCTestCase {
    private let orgID = "01950000-0000-7000-8000-0000000000a1"
    private let memberID = "01950000-0000-7000-8000-0000000000a2"
    private let roomID = "01950000-0000-7000-8000-0000000000a3"
    private let deviceID = "01950000-0000-7000-8000-0000000000a4"
    private let targetID = "01950000-0000-7000-8000-0000000000a5"
    private let channelID = "01950000-0000-7000-8000-0000000000a6"

    func testSendApplicationMatchesRustAndPythonServerFixedSerializationVector() throws {
        let signer = CryptoKitEd25519RelaySigner()
        let ciphertext = Data(repeating: 0xFF, count: 16)
        let request = try ConfidentialRelayStatementBuilder.sign(
            statement: .sendApplication(roomId: roomID, deviceId: deviceID, epoch: 7, ciphertext: ciphertext),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        )
        XCTAssertEqual(request.operation, .sendApplication)
        XCTAssertEqual(request.roomId, roomID)
        XCTAssertEqual(request.description, "SignedConfidentialRelayRequest([redacted])")
        XCTAssertEqual(request.debugDescription, "SignedConfidentialRelayRequest([redacted])")

        // Exact vector from packages/kodera-rs/src/mls_engine/relay_statement.rs lines 125-132
        let expectedPreimage =
            "kodera-e2ee-relay-v1\0[\"send-application\","
            + "\"01950000-0000-7000-8000-0000000000a1\","
            + "\"01950000-0000-7000-8000-0000000000a2\","
            + "\"01950000-0000-7000-8000-0000000000a3\","
            + "{\"ciphertext\":\"/////////////////////w==\","
            + "\"deviceId\":\"01950000-0000-7000-8000-0000000000a4\",\"epoch\":7}]"

        let parsed = try XCTUnwrap(StrictJSON.parse(request.body).object)
        XCTAssertEqual(parsed["ciphertext"]?.string, "/////////////////////w==")
        XCTAssertEqual(parsed["deviceId"]?.string, deviceID)
        XCTAssertEqual(parsed["epoch"]?.integer, 7)

        let signatureB64 = try XCTUnwrap(parsed["signature"]?.string)
        let signature = try XCTUnwrap(Data(base64Encoded: signatureB64))
        XCTAssertEqual(signature.count, 64)
        XCTAssertEqual(signature.base64EncodedString(), signatureB64)
        XCTAssertTrue(
            CryptoKitEd25519RelaySigner.verify(
                signature: signature,
                preimage: Data(expectedPreimage.utf8),
                publicKey: signer.publicKey
            )
        )
        XCTAssertTrue(request.body.allSatisfy { $0 < 0x80 })
    }

    func testCanonicalJSONEscapingMatchesPythonEnsureAsciiAndUnescapedSlash() throws {
        let value: ConfidentialJSONValue = .object([
            "z": .string("a/b/c\"\\"),
            "a": .string("\u{0000}\u{0008}\u{0009}\u{000A}\u{000C}\u{000D}\u{001F}"),
            "m": .string("\u{007F}\u{0080}é€😀"),
            "n": .uint(ConfidentialCanonicalJSON.maxSafeInteger),
            "b": .bool(true),
            "nil": .null,
            "arr": .array([.string("second"), .string("first")]),
        ])
        let encoded = try ConfidentialCanonicalJSON.encode(value)
        let text = try XCTUnwrap(String(data: encoded, encoding: .utf8))
        let expected =
            "{\"a\":\"\\u0000\\b\\t\\n\\f\\r\\u001f\","
            + "\"arr\":[\"second\",\"first\"],"
            + "\"b\":true,"
            + "\"m\":\"\\u007f\\u0080\\u00e9\\u20ac\\ud83d\\ude00\","
            + "\"n\":9007199254740991,"
            + "\"nil\":null,"
            + "\"z\":\"a/b/c\\\"\\\\\"}"
        XCTAssertEqual(text, expected)
    }

    func testCanonicalJSONIntegerBoundaries() throws {
        XCTAssertEqual(try ConfidentialCanonicalJSON.encode(.uint(0)), Data("0".utf8))
        XCTAssertEqual(try ConfidentialCanonicalJSON.encode(.uint(42)), Data("42".utf8))
        XCTAssertEqual(
            try ConfidentialCanonicalJSON.encode(.uint(ConfidentialCanonicalJSON.maxSafeInteger)),
            Data("9007199254740991".utf8)
        )
        XCTAssertThrowsError(try ConfidentialCanonicalJSON.encode(.uint(ConfidentialCanonicalJSON.maxSafeInteger + 1))) { error in
            XCTAssertEqual(error as? ConfidentialCanonicalJSONError, .invalidInteger)
        }
    }

    func testAllTenClosedRelayOperationsSignAndVerifyWithExactKeysAndArrayOrder() throws {
        let signer = CryptoKitEd25519RelaySigner()
        let masterSigner = CryptoKitEd25519RelaySigner()
        let selfSigningSigner = CryptoKitEd25519RelaySigner()
        let crossStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
            organisationId: orgID,
            membershipId: memberID,
            deviceId: deviceID,
            revision: 1,
            masterKeyBase64: masterSigner.publicKey.base64EncodedString(),
            selfSigningKeyBase64: selfSigningSigner.publicKey.base64EncodedString(),
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            purpose: "self-signing-key"
        )
        let deviceStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
            organisationId: orgID,
            membershipId: memberID,
            deviceId: deviceID,
            revision: 1,
            masterKeyBase64: masterSigner.publicKey.base64EncodedString(),
            selfSigningKeyBase64: selfSigningSigner.publicKey.base64EncodedString(),
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            purpose: "device-verification"
        )
        let crossSig = try masterSigner.sign(preimage: crossStmt)
        let deviceSig = try selfSigningSigner.sign(preimage: deviceStmt)
        let capsule = Data(repeating: 0xAA, count: 64)
        let roster = [targetID, deviceID] // non-sorted order must be preserved verbatim

        let cases: [(ConfidentialRelayStatement, ConfidentialRelayOperation, String?, [String])] = [
            (.registerDevice(signingKey: signer.publicKey), .registerDevice, nil, ["signingKey"]),
            (.revokeDevice(deviceId: deviceID, targetDeviceId: targetID), .revokeDevice, nil, ["deviceId", "targetDeviceId"]),
            (.publishKeyPackage(deviceId: deviceID, keyPackage: Data([1, 2, 3, 4])), .publishKeyPackage, nil, ["deviceId", "keyPackage"]),
            (.createRoom(deviceId: deviceID, channelId: channelID, algorithm: .openMLS), .createRoom, nil, ["algorithm", "channelId", "deviceId"]),
            (.createRoom(deviceId: deviceID, channelId: channelID, algorithm: .megolm), .createRoom, nil, ["algorithm", "channelId", "deviceId"]),
            (.claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: targetID, epoch: 7), .claimKeyPackage, roomID, ["deviceId", "epoch", "targetDeviceId"]),
            (.commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 7, deviceIds: roster, ciphertext: Data(repeating: 0x55, count: 16), welcome: Data(repeating: 0x66, count: 16)),
             .commitEpoch, roomID, ["ciphertext", "deviceId", "deviceIds", "epoch", "welcome"]),
            (.commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 7, deviceIds: roster, ciphertext: Data(repeating: 0x55, count: 16), welcome: nil),
             .commitEpoch, roomID, ["ciphertext", "deviceId", "deviceIds", "epoch"]),
            (.retireRoomDevice(roomId: roomID, deviceId: deviceID, targetDeviceId: targetID, epoch: 7), .retireRoomDevice, roomID, ["deviceId", "epoch", "targetDeviceId"]),
            (.sendApplication(roomId: roomID, deviceId: deviceID, epoch: ConfidentialCanonicalJSON.maxSafeInteger, ciphertext: Data(repeating: 0x77, count: 16)),
             .sendApplication, roomID, ["ciphertext", "deviceId", "epoch"]),
            (.publishVerificationBundle(
                deviceId: deviceID,
                revision: 1,
                masterKey: masterSigner.publicKey,
                selfSigningKey: selfSigningSigner.publicKey,
                crossSigningSignature: crossSig,
                deviceSignature: deviceSig
            ),
             .publishVerificationBundle, nil, ["crossSigningSignature", "deviceId", "deviceSignature", "masterKey", "revision", "selfSigningKey"]),
            (.publishKeyBackup(deviceId: deviceID, backupEpoch: 1, capsule: capsule), .publishKeyBackup, nil, ["backupEpoch", "capsule", "deviceId"]),
        ]

        for (statement, expectedOp, expectedRoom, expectedUnsignedKeys) in cases {
            let signed = try ConfidentialRelayStatementBuilder.sign(
                statement: statement,
                organisationId: orgID,
                membershipId: memberID,
                signer: signer
            )
            XCTAssertEqual(signed.operation, expectedOp)
            XCTAssertEqual(signed.roomId, expectedRoom)

            let parsed = try XCTUnwrap(StrictJSON.parse(signed.body).object)
            let signatureB64 = try XCTUnwrap(parsed["signature"]?.string)
            let signature = try XCTUnwrap(Data(base64Encoded: signatureB64))
            XCTAssertEqual(signature.count, 64)

            var unsigned: [String: ConfidentialJSONValue] = [:]
            for (key, value) in parsed where key != "signature" {
                switch value {
                case let .string(text): unsigned[key] = .string(text)
                case let .number(raw): unsigned[key] = .uint(try XCTUnwrap(UInt64(raw)))
                case let .array(items):
                    unsigned[key] = .array(try items.map { .string(try XCTUnwrap($0.string)) })
                default:
                    XCTFail("Unexpected field type for \(key)")
                }
            }
            XCTAssertEqual(unsigned.keys.sorted(), expectedUnsignedKeys)

            if expectedOp == .commitEpoch {
                XCTAssertEqual(parsed["deviceIds"]?.array?.compactMap(\.string), roster)
            }

            let preimage = try ConfidentialRelayStatementBuilder.signingPreimage(
                operation: expectedOp.rawValue,
                organisationId: orgID,
                membershipId: memberID,
                roomId: expectedRoom,
                unsignedBody: unsigned
            )
            XCTAssertTrue(CryptoKitEd25519RelaySigner.verify(signature: signature, preimage: preimage, publicKey: signer.publicKey))
        }
    }

    func testVerificationBundleRejectsKeyReuseAndTamperedCrossSignaturesBeforeSigning() throws {
        let device = CryptoKitEd25519RelaySigner()
        let master = CryptoKitEd25519RelaySigner()
        let selfKey = CryptoKitEd25519RelaySigner()

        // Valid bundle succeeds via helper
        let valid = try ConfidentialRelayStatementBuilder.prepareVerificationBundle(
            deviceId: deviceID,
            revision: 1,
            organisationId: orgID,
            membershipId: memberID,
            masterSigner: master,
            selfSigningSigner: selfKey,
            deviceSigner: device
        )
        XCTAssertEqual(valid.operation, .publishVerificationBundle)

        // Key reuse: master == device, self == device, master == self
        for (m, s) in [(device, selfKey), (master, device), (master, master)] {
            XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.prepareVerificationBundle(
                deviceId: deviceID,
                revision: 1,
                organisationId: orgID,
                membershipId: memberID,
                masterSigner: m,
                selfSigningSigner: s,
                deviceSigner: device
            )) { error in
                XCTAssertEqual(error as? ConfidentialCanonicalJSONError, .invalidInput)
            }
        }

        // Tampered cross-signature fails before signing relay transcript
        let parsed = try XCTUnwrap(StrictJSON.parse(valid.body).object)
        var badDeviceSig = try XCTUnwrap(Data(base64Encoded: try XCTUnwrap(parsed["deviceSignature"]?.string)))
        badDeviceSig[0] ^= 0xFF
        let goodCrossSig = try XCTUnwrap(Data(base64Encoded: try XCTUnwrap(parsed["crossSigningSignature"]?.string)))

        XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.sign(
            statement: .publishVerificationBundle(
                deviceId: deviceID,
                revision: 1,
                masterKey: master.publicKey,
                selfSigningKey: selfKey.publicKey,
                crossSigningSignature: goodCrossSig,
                deviceSignature: badDeviceSig
            ),
            organisationId: orgID,
            membershipId: memberID,
            signer: device
        )) { error in
            XCTAssertEqual(error as? ConfidentialCanonicalJSONError, .invalidSignature)
        }
    }

    func testStrictUUIDAndBoundsRejection() {
        let signer = CryptoKitEd25519RelaySigner()
        let invalidUUIDs = [
            "00000000-0000-0000-0000-000000000000",
            "01950000-0000-7000-8000-0000000000A1",
            " 01950000-0000-7000-8000-0000000000a1",
            "019500000000700080000000000000a1",
        ]
        for bad in invalidUUIDs {
            XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.signingPreimage(
                operation: "register-device",
                organisationId: bad,
                membershipId: memberID,
                roomId: nil,
                unsignedBody: [:]
            ))
            XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.signingPreimage(
                operation: "send-application",
                organisationId: orgID,
                membershipId: memberID,
                roomId: bad,
                unsignedBody: [:]
            ))
        }
        XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.signingPreimage(
            operation: "register-device",
            organisationId: orgID,
            membershipId: memberID,
            roomId: nil,
            unsignedBody: ["signature": .string("abc")]
        ))
        XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 1, deviceIds: [targetID], ciphertext: Data(repeating: 1, count: 16), welcome: nil),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        ))
        XCTAssertThrowsError(try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 1, deviceIds: [deviceID, deviceID], ciphertext: Data(repeating: 1, count: 16), welcome: nil),
            organisationId: orgID,
            membershipId: memberID,
            signer: signer
        ))
    }

    func testVerificationStatementAndSecurityCodeGeneration() throws {
        let master = Data(repeating: 0x11, count: 32)
        let selfKey = Data(repeating: 0x22, count: 32)
        let signingKey = Data(repeating: 0x33, count: 32)
        let stmt = try ConfidentialRelayStatementBuilder.verificationStatement(
            organisationId: orgID,
            membershipId: memberID,
            deviceId: deviceID,
            revision: 1,
            masterKeyBase64: master.base64EncodedString(),
            selfSigningKeyBase64: selfKey.base64EncodedString(),
            signingKeyBase64: signingKey.base64EncodedString(),
            purpose: "self-signing-key"
        )
        let text = try XCTUnwrap(String(data: stmt, encoding: .utf8))
        XCTAssertTrue(text.hasPrefix("{\"deviceId\":\"\(deviceID)\",\"masterKey\":"))
        XCTAssertTrue(text.contains("\"purpose\":\"self-signing-key\",\"revision\":1"))

        let code = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: orgID,
            deviceId: deviceID,
            masterKey: master
        )
        XCTAssertEqual(code.count, 8)
        XCTAssertTrue(code.allSatisfy { $0.count == 4 && $0.allSatisfy(\.isNumber) })
    }
}
