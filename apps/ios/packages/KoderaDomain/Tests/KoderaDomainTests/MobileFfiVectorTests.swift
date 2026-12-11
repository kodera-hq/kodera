import Foundation
import XCTest
@testable import KoderaDomain

/// Verifies byte-level parity between `KoderaDomain` mobile FFI models/codecs and `packages/kodera-rs/vectors/mobile-ffi-v1.txt`.
final class MobileFfiVectorTests: XCTestCase {
    private func sharedVectors(_ filename: String = "mobile-ffi-v1") throws -> [String: String] {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<7 { url.deleteLastPathComponent() }
        let contents = try String(
            contentsOf: url.appendingPathComponent("packages/kodera-rs/vectors/\(filename).txt"),
            encoding: .utf8
        )
        var pairs: [String: String] = [:]
        for line in contents.split(separator: "\n") where !line.hasPrefix("#") {
            let parts = line.split(separator: "=", maxSplits: 1).map(String.init)
            XCTAssertEqual(parts.count, 2)
            pairs[parts[0]] = parts[1]
        }
        return pairs
    }

    func testVoiceNoteMimeTypesRemainTypedAttachmentReferences() throws {
        for wire in ["audio/ogg", "audio/webm", "audio/mp4"] {
            let mime = try XCTUnwrap(AttachmentMimeType(rawValue: wire))
            XCTAssertTrue(mime.isAudio)
            let reference = try AttachmentMetadataRef(id: "01935800-0000-7000-8000-000000000077", filename: "voice", contentType: mime, sizeBytes: 32)
            XCTAssertEqual(reference.contentType.rawValue, wire)
        }
        XCTAssertFalse(AttachmentMimeType.plainText.isAudio)
        XCTAssertNil(AttachmentMimeType(rawValue: "audio/unknown"))
    }

    func testUuidV7MatchesRustGoldenVectorAndRejectsInvalidForms() throws {
        let values = try sharedVectors()
        let unixTsMs = try XCTUnwrap(UInt64(try XCTUnwrap(values["unix_ts_ms"])))
        let randBytes = Array(try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["uuid_rand_hex"])))
        let expected = try XCTUnwrap(values["expected_uuid_v7"])

        let deterministic = try UuidV7Identifier(unixTimestampMs: unixTsMs, randomBytes: randBytes)
        XCTAssertEqual(deterministic.description, expected)
        XCTAssertEqual(deterministic.timestampMs, unixTsMs)
        XCTAssertEqual(try UuidV7Identifier(parsing: expected), deterministic)

        let minted = try UuidV7Identifier.mint(nowMs: unixTsMs)
        XCTAssertEqual(minted.timestampMs, unixTsMs)

        // Reject UUIDv4 (version nibble 4 instead of 7) and uppercase hex.
        XCTAssertThrowsError(try UuidV7Identifier(parsing: "00000000-0000-4000-8000-000000000001")) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .invalidInput)
        }
        XCTAssertThrowsError(try UuidV7Identifier(parsing: expected.uppercased())) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .invalidInput)
        }
    }

    func testKdv1SessionVaultMatchesRustGoldenVectorAndRefusesTamperingOrCrossOrg() throws {
        let values = try sharedVectors()
        let orgId = try XCTUnwrap(values["organisation"])
        let deviceId = try XCTUnwrap(values["device_id"])
        let keyData = try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["public_fixture_vault_material"]))
        let nonceData = try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["public_fixture_vault_nonce"]))
        let plaintext = try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["vault_plaintext_hex"]))
        let expectedAad = try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["vault_aad_hex"]))
        let expectedSealed = try KoderaMobileFfiBridge.decodeHex(try XCTUnwrap(values["vault_sealed_kdv1_hex"]))

        let aad = try Kdv1SessionVaultCodec.aad(organisationId: orgId, deviceId: deviceId)
        XCTAssertEqual(aad, expectedAad)

        let sealed = try Kdv1SessionVaultCodec.seal(
            organisationId: orgId,
            deviceId: deviceId,
            keyData: keyData,
            nonceData: nonceData,
            plaintext: plaintext
        )
        XCTAssertEqual(sealed, expectedSealed)

        let opened = try Kdv1SessionVaultCodec.open(
            organisationId: orgId,
            deviceId: deviceId,
            keyData: keyData,
            sealed: sealed
        )
        XCTAssertEqual(opened, plaintext)

        // Cross-organisation and cross-device AAD binding must fail closed.
        XCTAssertThrowsError(
            try Kdv1SessionVaultCodec.open(
                organisationId: "00000000-0000-4000-8000-000000000002",
                deviceId: deviceId,
                keyData: keyData,
                sealed: sealed
            )
        ) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .authenticationFailed)
        }
        XCTAssertThrowsError(
            try Kdv1SessionVaultCodec.open(
                organisationId: orgId,
                deviceId: "01935800-0000-7000-8000-000000000099",
                keyData: keyData,
                sealed: sealed
            )
        ) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .authenticationFailed)
        }

        // Flipping every byte of the KDV1 wire frame must refuse.
        for byteIndex in 0..<sealed.count {
            var mutated = Array(sealed)
            mutated[byteIndex] ^= 0x01
            let expectedError: KoderaMobileFfiError = byteIndex < 4 ? .invalidInput : .authenticationFailed
            XCTAssertThrowsError(
                try Kdv1SessionVaultCodec.open(
                    organisationId: orgId,
                    deviceId: deviceId,
                    keyData: keyData,
                    sealed: Data(mutated)
                )
            ) {
                XCTAssertEqual($0 as? KoderaMobileFfiError, expectedError)
            }
        }
    }

    func testSessionEnvelopeTrackerReactionValidationAndFfiBridgePacketRoundTrips() throws {
        let values = try sharedVectors()
        let orgId = try XCTUnwrap(values["organisation"])
        let roomId = try UuidV7Identifier(parsing: try XCTUnwrap(values["envelope_room_id"]))
        let msg1 = try UuidV7Identifier(parsing: try XCTUnwrap(values["envelope_msg_1"]))
        let msg2 = try UuidV7Identifier(parsing: try XCTUnwrap(values["envelope_msg_2"]))

        var tracker = try SessionEnvelopeTrackerModel(organisationId: orgId, roomCapacity: 4, replayCapacity: 8)
        let header1 = try SessionEnvelopeHeaderModel(
            organisationId: orgId,
            roomId: roomId,
            messageId: msg1,
            epoch: 2,
            algorithm: .openMlsDraft
        )
        try tracker.verifyAndObserve(header1)

        // Replay of msg1 is refused.
        XCTAssertThrowsError(try tracker.verifyAndObserve(header1)) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .replayDetected)
        }

        // Stale epoch rollback is refused.
        let rollback = try SessionEnvelopeHeaderModel(
            organisationId: orgId,
            roomId: roomId,
            messageId: msg2,
            epoch: 1,
            algorithm: .openMlsDraft
        )
        XCTAssertThrowsError(try tracker.verifyAndObserve(rollback)) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .staleEpoch)
        }

        // Algorithm downgrade is refused.
        let downgrade = try SessionEnvelopeHeaderModel(
            organisationId: orgId,
            roomId: roomId,
            messageId: msg2,
            epoch: 3,
            algorithm: .matrixOlmV1
        )
        XCTAssertThrowsError(try tracker.verifyAndObserve(downgrade)) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .algorithmMismatch)
        }

        // Monotonic forward epoch succeeds.
        let forward = try SessionEnvelopeHeaderModel(
            organisationId: orgId,
            roomId: roomId,
            messageId: msg2,
            epoch: 3,
            algorithm: .openMlsDraft
        )
        try tracker.verifyAndObserve(forward)
        XCTAssertEqual(tracker.roomCount, 1)
        XCTAssertEqual(tracker.replayCount, 2)

        // Reaction key parity with Rust golden vectors.
        for validEmoji in try XCTUnwrap(values["valid_reactions"]).split(separator: ",").map(String.init) {
            XCTAssertTrue(ReactionKeyValidator.isValid(validEmoji), "expected valid reaction: \(validEmoji)")
        }
        for invalid in ["", "hello", "👍👎", " 👍", "👍\u{200D}", "123"] {
            XCTAssertFalse(ReactionKeyValidator.isValid(invalid), "expected invalid reaction: \(invalid)")
        }

        // Unified JSON wire schema golden vectors (identical across Rust, Swift, and Kotlin).
        let bridge = KoderaMobileFfiBridge()
        for (reqKey, respKey) in [
            ("req_uuid_v7_mint_json", "resp_uuid_v7_mint_json"),
            ("req_session_vault_seal_json", "resp_session_vault_seal_json"),
            ("req_session_vault_open_json", "resp_session_vault_open_json"),
            ("req_session_envelope_observe_json", "resp_session_envelope_observe_json"),
            ("req_reaction_validate_json", "resp_reaction_validate_json"),
            ("req_attachment_ogg_json", "resp_attachment_ogg_json"),
            ("req_attachment_webm_json", "resp_attachment_webm_json"),
            ("req_attachment_mp4_json", "resp_attachment_mp4_json"),
            ("req_attachment_html_json", "resp_attachment_html_json"),
            ("req_wakeup_admit_json", "resp_wakeup_admit_json"),
        ] {
            let reqData = Data(try XCTUnwrap(values[reqKey]).utf8)
            let expectedResp = try XCTUnwrap(values[respKey])
            let resp = try bridge.invoke(KoderaFfiPacket(payload: reqData))
            XCTAssertEqual(resp.status, 0, reqKey)
            XCTAssertEqual(String(decoding: resp.payload, as: UTF8.self), expectedResp, reqKey)
        }

        // Replay vector via unified session_envelope_verify_and_observe wire schema.
        let replayReqData = Data(try XCTUnwrap(values["req_session_envelope_replay_json"]).utf8)
        XCTAssertThrowsError(try bridge.invoke(KoderaFfiPacket(payload: replayReqData))) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .replayDetected)
        }

        // Wakeup transport + epoch_ms + nested cleartext & type/range refusals.
        let admittedTransportEpoch = try ZeroPayloadWakeupEnvelope.admit(
            jsonData: Data(try XCTUnwrap(values["valid_wakeup_transport_epoch_json"]).utf8)
        )
        XCTAssertEqual(admittedTransportEpoch.transport, "unifiedpush")
        XCTAssertEqual(admittedTransportEpoch.epochMs, 1_732_320_000_123)

        let nestedLeakHex = KoderaMobileFfiBridge.encodeHex(
            Data(try XCTUnwrap(values["invalid_wakeup_nested_transport_json"]).utf8)
        )
        let nestedLeakReq = Data("{\"op\":\"wakeup_envelope_admit\",\"payload_hex\":\"\(nestedLeakHex)\"}".utf8)
        XCTAssertThrowsError(try bridge.invoke(KoderaFfiPacket(payload: nestedLeakReq))) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .cleartextForbidden(field: "transport.body"))
        }

        for dupJson in [
            try XCTUnwrap(values["invalid_wakeup_duplicate_key_json"]),
            "{\"wakeup_id\":\"01935800-0000-7000-8000-000000000301\",\"organisation_id\":\"00000000-0000-4000-8000-000000000001\",\"sync_hint\":\"sync_1\",\"transport\":\"apns\",\"trans\\u0070ort\":{\"body\":\"secret\"}}",
            "{\"wakeup_id\":\"01935800-0000-7000-8000-000000000301\",\"organisation_id\":\"00000000-0000-4000-8000-000000000001\",\"sync_hint\":\"sync_1\",\"aps\":{\"content-available\":1,\"content-available\":1}}",
        ] {
            XCTAssertThrowsError(try ZeroPayloadWakeupEnvelope.admit(jsonData: Data(dupJson.utf8))) {
                XCTAssertEqual($0 as? KoderaMobileFfiError, .invalidJSON)
            }
            let dupHex = KoderaMobileFfiBridge.encodeHex(Data(dupJson.utf8))
            let dupReq = Data("{\"op\":\"wakeup_envelope_admit\",\"payload_hex\":\"\(dupHex)\"}".utf8)
            XCTAssertThrowsError(try bridge.invoke(KoderaFfiPacket(payload: dupReq))) {
                XCTAssertEqual($0 as? KoderaMobileFfiError, .invalidJSON)
            }
        }

        for invalidWakeupKey in [
            "invalid_wakeup_nonstring_transport_json",
            "invalid_wakeup_unknown_transport_json",
            "invalid_wakeup_bad_epoch_json",
        ] {
            let badHex = KoderaMobileFfiBridge.encodeHex(
                Data(try XCTUnwrap(values[invalidWakeupKey]).utf8)
            )
            let badReq = Data("{\"op\":\"wakeup_envelope_admit\",\"payload_hex\":\"\(badHex)\"}".utf8)
            XCTAssertThrowsError(try bridge.invoke(KoderaFfiPacket(payload: badReq)), invalidWakeupKey) {
                XCTAssertEqual($0 as? KoderaMobileFfiError, .invalidInput)
            }
        }

        // Exercise injectable PacketDispatcher seam + error forwarding.
        struct StubPacketDispatcher: PacketDispatcher {
            func dispatch(_ request: KoderaFfiPacket) throws -> KoderaFfiPacket {
                let inputStr = String(decoding: request.payload, as: UTF8.self)
                if inputStr.contains("replay") {
                    throw KoderaMobileFfiError.replayDetected
                }
                return try KoderaFfiPacket(payload: Data("{\"ok\":true,\"valid\":true}".utf8), status: 0)
            }
        }
        let customBridge = KoderaMobileFfiBridge(dispatcher: StubPacketDispatcher())
        let cOk = try customBridge.invoke(KoderaFfiPacket(payload: Data("{\"op\":\"reaction_validate\",\"key\":\"👍\"}".utf8)))
        XCTAssertEqual(String(decoding: cOk.payload, as: UTF8.self), "{\"ok\":true,\"valid\":true}")
        XCTAssertThrowsError(try customBridge.invoke(KoderaFfiPacket(payload: Data("{\"op\":\"replay\"}".utf8)))) {
            XCTAssertEqual($0 as? KoderaMobileFfiError, .replayDetected)
        }
    }
}

extension MobileFfiVectorTests {
    func testEveryVaultV2Vector() throws {
        let vectors = try sharedVectors("mobile-vault-v2")
        var covered = Set<String>()
        func value(_ key: String) throws -> String {
            covered.insert(key)
            return try XCTUnwrap(vectors[key], key)
        }
        func hex(_ key: String) throws -> Data { try KoderaMobileFfiBridge.decodeHex(value(key)) }
        func json(_ key: String) throws -> Data { try Data(value(key).utf8) }

        let issuer = try value("issuer"), installation = try value("installation_id")
        let alice = try VaultAccount(serverName: value("server_name"), userId: value("user_id"))
        let bob = try VaultAccount(serverName: value("server_name_2"), userId: value("user_id_2"))
        let key = try hex("public_fixture_vault_v2_material")
        var entry = try IssuerVaultEntry(issuer: issuer, installationId: installation)
        var withoutId = try IssuerVaultEntry(issuer: issuer, installationId: nil)
        for (account, suffix, recordName, sealedName) in [
            (alice, "", "session_record_json", "vault_sealed_kdv2_hex"),
            (bob, "_2", "session_record_notifications_json", "vault_sealed_notifications_kdv2_hex")
        ] {
            let plain = try MatrixSessionRecord.decode(json(recordName)).encoded()
            let nonce = try hex("public_fixture_vault_v2_nonce" + suffix)
            XCTAssertEqual(try Kdv2SessionVaultCodec.aad(issuer: issuer, account: account), try hex("vault_v2_aad" + suffix + "_hex"))
            let sealed = try Kdv2SessionVaultCodec.seal(plain, issuer: issuer, account: account, key: key, nonce: nonce)
            XCTAssertEqual(sealed, try hex(sealedName))
            XCTAssertEqual(try Kdv2SessionVaultCodec.open(sealed, issuer: issuer, account: account, key: key), plain)
            try entry.insert(sealed, for: account)
            if account == alice {
                try withoutId.insert(sealed, for: account)
                XCTAssertEqual(plain, try hex("vault_v2_plaintext_hex"))
            }
        }
        for (actual, name) in [(entry, "issuer_entry_json"), (withoutId, "issuer_entry_without_installation_id_json")] {
            let expected = try json(name)
            XCTAssertEqual(try actual.encoded(), expected)
            XCTAssertEqual(try IssuerVaultEntry.decode(expected).sessions, actual.sessions)
        }

        let org = try value("migration_kdv1_organisation"), device = try value("migration_kdv1_device_id")
        let oldKey = try hex("migration_kdv1_material"), newKey = try hex("migration_kdv2_material")
        let migrated = try Kdv2SessionVaultCodec.migrate(hex("migration_kdv1_sealed_hex"), organisationId: org, deviceId: device,
            legacyKey: oldKey, issuer: issuer, account: alice, key: newKey, nonce: hex("migration_kdv2_nonce"))
        XCTAssertEqual(migrated, try hex("migration_expected_kdv2_hex"))
        XCTAssertEqual(try Kdv2SessionVaultCodec.open(migrated, issuer: issuer, account: alice, key: newKey), try hex("migration_plaintext_hex"))
        for prefix in ["migration_v1_session_", "migration_escaped_v1_session_"] {
            let plain = try json(prefix + "json")
            let old = try Kdv1SessionVaultCodec.seal(organisationId: org, deviceId: device, keyData: oldKey,
                nonceData: hex(prefix + "kdv1_nonce"), plaintext: plain)
            XCTAssertEqual(old, try hex(prefix + "kdv1_sealed_hex"))
            let timestamp = try XCTUnwrap(UInt64(value(prefix + "issued_at_ms")))
            let sealed = try Kdv2SessionVaultCodec.migrate(old, organisationId: org, deviceId: device, legacyKey: oldKey,
                issuer: issuer, account: alice, key: newKey, issuedAtMs: timestamp, nonce: hex(prefix + "kdv2_nonce"))
            XCTAssertEqual(sealed, try hex(prefix + "expected_kdv2_hex"))
            let opened = try Kdv2SessionVaultCodec.open(sealed, issuer: issuer, account: alice, key: newKey)
            XCTAssertEqual(opened, try json(prefix + "expected_record_json"))
            if prefix.contains("escaped") {
                let record = try MatrixSessionRecord.decode(opened)
                XCTAssertEqual(record.accessToken, try value("migration_escaped_v1_access_token"))
                XCTAssertEqual(record.refreshToken, try value("migration_escaped_v1_refresh_token"))
            }
        }
        for name in ["refused_kdv0_hex", "refused_kdv3_hex", "refused_truncated_hex", "migration_kdv1_sealed_hex"] {
            let bad = try hex(name)
            XCTAssertThrowsError(try Kdv2SessionVaultCodec.open(bad, issuer: issuer, account: alice, key: key))
        }
        for name in ["no_host", "userinfo", "uppercase_host", "http_non_loopback"] {
            let bad = try value("refused_issuer_" + name)
            XCTAssertThrowsError(try IssuerVaultEntry(issuer: bad, installationId: nil))
        }
        let badId = try value("refused_noncanonical_installation_id"), badHost = try value("refused_server_name_bad_ipv6")
        XCTAssertThrowsError(try IssuerVaultEntry(issuer: issuer, installationId: badId))
        XCTAssertThrowsError(try VaultAccount(serverName: badHost, userId: "@a:" + badHost))
        XCTAssertNoThrow(try IssuerVaultEntry(issuer: value("admitted_dev_loopback_issuer"), installationId: nil))
        let sealed = try XCTUnwrap(entry.sessions[alice])
        let otherUser = try VaultAccount(serverName: alice.serverName, userId: "@other:" + alice.serverName)
        for (iss, acct) in [(issuer + "/other", alice), (issuer, bob), (issuer, otherUser)] {
            XCTAssertThrowsError(try Kdv2SessionVaultCodec.open(sealed, issuer: iss, account: acct, key: key))
        }
        for i in [4, 16, sealed.count - 1] {
            var tampered = sealed
            tampered[i] ^= 1
            XCTAssertThrowsError(try Kdv2SessionVaultCodec.open(tampered, issuer: issuer, account: alice, key: key))
        }
        XCTAssertEqual(covered.count, 52)
        XCTAssertEqual(covered, Set(vectors.keys))
    }

    func testVaultJSONAdmission() throws {
        let fixture = try sharedVectors("mobile-vault-v2")
        for server in ["[1:00000::2]", "[::ffff:192.168.01.1]", "[::1]:00080"] {
            XCTAssertThrowsError(try VaultAccount(serverName: server, userId: "@a:" + server))
        }
        for server in ["[::1]:65535", "[::ffff:192.168.0.1]"] {
            XCTAssertNoThrow(try VaultAccount(serverName: server, userId: "@a:" + server))
        }
        let record = try XCTUnwrap(fixture["session_record_json"])
        for bad in [" " + record, record.replacingOccurrences(of: "https://", with: "http://"),
                    record.replacingOccurrences(of: "fixture-pusher-a", with: "fixture-pusher-b"),
                    record.replacingOccurrences(of: "app", with: "admin"),
                    record.replacingOccurrences(of: "app", with: #"\u0061pp"#)] {
            XCTAssertThrowsError(try MatrixSessionRecord.decode(Data(bad.utf8)))
        }
        let account = try VaultAccount(serverName: XCTUnwrap(fixture["server_name"]), userId: XCTUnwrap(fixture["user_id"]))
        let old = try XCTUnwrap(fixture["migration_v1_session_json"])
        func parse(_ json: String) throws -> MatrixSessionRecord {
            try MatrixSessionRecord.fromPersistedSession(Data(json.utf8), account: account, issuedAtMs: 1)
        }
        XCTAssertNoThrow(try parse(" " + old.replacingOccurrences(of: "https", with: #"\u0068ttps"#)))
        for replacement in [#""version":1,"\u0076ersion":1"#, #""version":1,"x":"\u06q8""#] {
            XCTAssertThrowsError(try parse(old.replacingOccurrences(of: #""version":1"#, with: replacement)))
        }
    }
}

extension MobileFfiVectorTests {
    func testVaultEntryLimitsRejectReplacementWithoutChangingTheEntry() throws {
        let issuer = "https://id.test"
        func account(_ n: Int) throws -> VaultAccount { try VaultAccount(serverName: "a.test", userId: "@u\(n):a.test") }
        let smallest = Data("KDV2".utf8) + Data(repeating: 0, count: 29)
        let largest = smallest + Data(repeating: 0, count: Kdv1SessionVaultCodec.maxPlaintextByteCount - 1)
        var entry = try IssuerVaultEntry(issuer: issuer, installationId: nil)
        for i in 0..<64 { try entry.insert(smallest, for: account(i)) }
        XCTAssertThrowsError(try entry.insert(smallest, for: account(64)))
        for i in 0..<7 { try entry.insert(largest, for: account(i)) }
        let length = try entry.encoded().count
        let extra = (4 * 1024 * 1024 - length) / 2
        let last = smallest + Data(repeating: 0, count: extra)
        try entry.insert(last, for: account(7))
        let encoded = try entry.encoded()
        XCTAssertTrue((4 * 1024 * 1024 - 1...4 * 1024 * 1024).contains(encoded.count))
        XCTAssertThrowsError(try entry.insert(last + Data([0]), for: account(7)))
        XCTAssertThrowsError(try entry.withInstallationId("AAECAwQFBgcICQoLDA0ODw"))
        XCTAssertEqual(try entry.encoded(), encoded)
    }
}
