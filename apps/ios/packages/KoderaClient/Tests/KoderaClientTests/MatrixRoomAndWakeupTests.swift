import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import KoderaDomain
import XCTest
@testable import KoderaClient

@MainActor
final class MatrixRoomAndWakeupTests: XCTestCase {
    private static let orgId = "00000000-0000-4000-8000-000000000001"
    private static let channelId = "00000000-0000-4000-8000-000000000010"
    private static let deviceId = "01935800-0000-7000-8000-000000000042"
    private static let attachmentId = "01935800-0000-7000-8000-000000000077"
    private static let txn1 = "01935651-787b-7102-8304-05060708090a"
    private static let txn2 = "01935651-787b-7102-8304-05060708090b"
    private static let roomId = "!roomAlpha:atelier.matrix.kodera.io"
    private static let jsonHeaders = ["Content-Type": "application/json", "Cache-Control": "no-store"]

    private func makeRequester(_ tokens: FakeTokens = FakeTokens()) throws -> CoreRequester {
        try CoreRequester(
            coreApiOrigin: "https://core.test",
            loopback: .refuse,
            tokens: tokens,
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )
    }

    private func roomIdFixtures() throws -> [(valid: Bool, raw: String)] {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        return try String(contentsOf: root.appendingPathComponent("fixtures/matrix-room-ids.tsv"), encoding: .utf8)
            .split(separator: "\n").filter { !$0.hasPrefix("# ") }.map {
                let parts = $0.split(separator: "\t", maxSplits: 1, omittingEmptySubsequences: false)
                return (parts[1] == "valid", String(parts[0]).replacingOccurrences(of: "\\u202E", with: "\u{202E}"))
            }
    }

    func testRefusedRefreshCannotReplaceAnExchangedSessionWithADifferentDevice() async throws {
        let server = "atelier.kodera.io", subject = "alice"
        let original = try PersistedMatrixSession(homeserverOrigin: "https://\(server)", serverName: server,
            userId: "@\(subject):\(server)", deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
            accessToken: "fixture-original", refreshToken: "fixture-refresh")
        let replacement = try PersistedMatrixSession(homeserverOrigin: original.homeserverOrigin, serverName: server,
            userId: original.userId, deviceId: "KDRZYXWVUTSRQPONMLKJIHGFEDCBA",
            accessToken: "fixture-replacement", refreshToken: "fixture-replacement-refresh")
        let bytes = VaultBytesBox(), exchanged = CounterBox(), ready = CounterBox()
        let originalBytes = try original.encodeVaultData()
        bytes.save(originalBytes)
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      protocolClass: URLProtocolFixture.self)
        let transport = MatrixChannelConversationTransport(
            roomClient: client, organisationId: Self.orgId, organisationSlug: "atelier", matrixDomain: "kodera.io",
            vaultDeviceId: Self.deviceId, initialExpectedSubject: subject, expectedSubjectProvider: { subject },
            ssoAuthorizer: { _ throws(MatrixClientFailure) -> MatrixSsoTokenGrant in throw .identityUnavailable },
            loadVault: { _, _ in bytes.load() },
            saveVault: { _, _, data, _, _ in bytes.save(data); return true },
            onSessionEstablished: { if $0.deviceId == replacement.deviceId { ready.increment() } },
            sessionExchanger: { request in
                if request.reason == .refreshRefused { exchanged.increment() }
                return .session(replacement)
            },
            interactiveFallbackAvailable: false)
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])

        do {
            _ = try await transport.syncWorkspace()
            XCTFail("the replacement cannot change devices")
        } catch { XCTAssertEqual(error, .protocolViolation) }
        XCTAssertEqual(exchanged.value, 1)
        XCTAssertEqual(ready.value, 0)
        XCTAssertEqual(bytes.load(), originalBytes)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.lastPathComponent }, ["sync", "refresh", "logout"])
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"),
                       "Bearer fixture-replacement")
    }

    func testSharedRoomIdsResolveJoinAndSyncWithoutChangingWireValues() async throws {
        let requester = try makeRequester()
        let client = MatrixRoomClient(coreRequester: requester, loopback: .refuse, protocolClass: URLProtocolFixture.self)
        let origin = "https://atelier.matrix.kodera.io"
        for (valid, raw) in try roomIdFixtures() {
            let response = try JSONSerialization.data(withJSONObject: ["room_id": raw])
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [response]))
            if !valid {
                do {
                    try await client.joinRoom(homeserverOrigin: origin, matrixAccessToken: "token", roomId: raw)
                    XCTFail("Expected invalid input: \(raw)")
                } catch { XCTAssertEqual(error, .invalidInput) }
                do {
                    _ = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: raw)
                    XCTFail("Expected invalid sync input: \(raw)")
                } catch { XCTAssertEqual(error, .invalidInput) }
                XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
                do {
                    _ = try await client.resolveChannelRoomId(homeserverOrigin: origin, matrixAccessToken: "token", channelId: Self.channelId, serverName: "atelier.matrix.kodera.io")
                    XCTFail("Expected invalid directory response: \(raw)")
                } catch { XCTAssertEqual(error, .protocolViolation) }
                XCTAssertEqual(URLProtocolFixture.requests.count, 1)
                continue
            }
            let resolved = try await client.resolveChannelRoomId(homeserverOrigin: origin, matrixAccessToken: "token", channelId: Self.channelId, serverName: "atelier.matrix.kodera.io")
            XCTAssertEqual(resolved.rawValue, raw)
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [response]))
            try await client.joinRoom(homeserverOrigin: origin, matrixAccessToken: "token", roomId: resolved.rawValue)
            XCTAssertEqual(URLProtocolFixture.requests.first?.url?.path, "/_matrix/client/v3/rooms/\(raw)/join")
            let syncBody: [String: Any] = ["next_batch": "next", "rooms": ["join": [raw: ["state": ["events": []], "timeline": ["events": []]]]]]
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: syncBody)]))
            let batch = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: raw)
            XCTAssertNotNil(batch.roomDeltas[raw])
            let request = try XCTUnwrap(URLProtocolFixture.requests.first?.url)
            let filter = try XCTUnwrap(URLComponents(url: request, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "filter" }?.value)
            let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(filter.utf8)) as? [String: Any])
            XCTAssertEqual((json["room"] as? [String: Any])?["rooms"] as? [String], [raw])
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            _ = try await client.resolveChannelRoomId(homeserverOrigin: origin, matrixAccessToken: "token", channelId: Self.channelId, serverName: "localhost")
            XCTFail("Expected invalid alias server")
        } catch { XCTAssertEqual(error, .invalidInput) }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testSyncFilterSerializationRefusesNonJSONValuesWithTypedError() throws {
        for value in [Double.nan, Double.infinity, -Double.infinity, Date()] as [Any] {
            XCTAssertThrowsError(try MatrixRoomClient.serializeSyncFilter(["room": ["timeline": ["limit": value]]])) {
                XCTAssertEqual($0 as? MatrixClientFailure, .invalidInput)
            }
        }
        let valid: [String: Any] = ["z": ["limit": 25], "a": ["rooms": ["!opaque_v12"], "types": []]]
        let expected = try JSONSerialization.data(withJSONObject: valid, options: [.sortedKeys])
        XCTAssertEqual(Data(try MatrixRoomClient.serializeSyncFilter(valid).utf8), expected)
        let golden = #"{"account_data":{"types":[]},"presence":{"types":[]},"room":{"account_data":{"types":[]},"ephemeral":{"types":[]},"rooms":["!opaque_v12"],"state":{"limit":16,"types":["m.room.encryption","io.kodera.room.security","io.kodera.room.confidential"]},"timeline":{"limit":25}}}"#
        XCTAssertEqual(try MatrixRoomClient.boundedSyncFilterJSON(roomId: "!opaque_v12"), golden)
    }

    func testTransportBootstrapUsesInjectedWorkspaceAndPreservesConfidentiality() async throws {
        let cases = [Self.roomId, "!31hneApxJ_1o-63DmFrpeqnkFfWppnzWso1JvH3ogLM"].flatMap { room in
            ([false, true, nil] as [Bool?]).map { (room, $0) }
        }
        for (roomId, confidentiality) in cases {
            let snapshot = WorkspaceSnapshot(
                organisationId: Self.orgId, state: .initialised,
                setup: WorkspaceSetup(state: .ready, reason: nil), canInitialise: false,
                id: "00000000-0000-4000-8000-000000000020", categories: [],
                uncategorisedChannels: [WorkspaceChannel(
                    id: Self.channelId, kind: .text, name: "general", templateKey: nil,
                    topic: "", lifecycle: .active, roomState: .ready, isConfidential: confidentiality
                )]
            )
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
            let transport = MatrixChannelConversationTransport(
                ownUserId: "@member:atelier.matrix.kodera.io", roomClient: client,
                organisationSlug: "atelier", matrixDomain: "matrix.kodera.io",
                matrixServerName: "atelier.matrix.kodera.io", matrixAccessToken: "token",
                fetchWorkspace: { organisationId in
                    XCTAssertEqual(organisationId, snapshot.organisationId)
                    return .loaded(snapshot)
                }
            )
            URLProtocolFixture.install(sequence: [
                .body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{\"room_id\":\"\(roomId)\"}".utf8)]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{\"room_id\":\"\(roomId)\"}".utf8)]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{\"next_batch\":\"s1\",\"rooms\":{\"join\":{\"\(roomId)\":{\"state\":{\"events\":[]},\"timeline\":{\"events\":[]}}}}}".utf8)])
            ])
            let boot = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
            XCTAssertEqual(boot.roomId, roomId)
            XCTAssertEqual(boot.initialBatch.plaintextAllowedRooms.contains(roomId), confidentiality == false)
            XCTAssertEqual(URLProtocolFixture.requests.count, 4)
            XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.host == "core.test" })
        }
    }

    func testInjectedWorkspaceAuthorityFailuresStopBootstrapBeforeHTTP() async throws {
        let archived = WorkspaceChannel(
            id: Self.channelId, kind: .text, name: "general", templateKey: nil,
            topic: "", lifecycle: .archived, roomState: .ready, isConfidential: false
        )
        let snapshot = WorkspaceSnapshot(
            organisationId: Self.orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil), canInitialise: false,
            id: "00000000-0000-4000-8000-000000000020", categories: [], uncategorisedChannels: [archived]
        )
        let cases: [(WorkspaceOutcome, MatrixClientFailure)] = [
            (.signedOut, .signedOut), (.signedOutNotWiped, .signedOutNotWiped),
            (.unavailable(.forbidden), .forbidden), (.unavailable(.notFound), .notFound),
            (.unavailable(.serviceUnavailable), .serviceUnavailable),
            (.unavailable(.identityUnavailable), .identityUnavailable),
            (.unavailable(.protocolViolation), .protocolViolation),
            (.unavailable(.transport(.offline)), .transport(.offline)),
            (.loaded(snapshot), .forbidden)
        ]
        for (outcome, expected) in cases {
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
            let transport = MatrixChannelConversationTransport(
                ownUserId: "@member:atelier.matrix.kodera.io", roomClient: client,
                organisationSlug: "atelier", matrixDomain: "matrix.kodera.io",
                matrixServerName: "atelier.matrix.kodera.io", matrixAccessToken: "token",
                fetchWorkspace: { _ in outcome }
            )
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do {
                _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
                XCTFail("Expected injected authority refusal")
            } catch { XCTAssertEqual(error, expected) }
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        }
    }

    func testPlaintextMutationsEmitNoHTTPForUnknownConfidentialAndEncryptedRooms() async throws {
        let origin = "https://atelier.matrix.kodera.io"
        for boundary in ["unknown", "unknown-core", "missing-state", "malformed-state", "confidential", "m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential"] {
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
            if boundary != "unknown" {
                await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: origin, roomId: Self.roomId, isConfidential: boundary == "unknown-core" ? nil : boundary == "confidential")
                let stateEvents: [[String: Any]] = ["confidential", "unknown-core", "missing-state"].contains(boundary) ? [] : [["type": boundary, "state_key": "", "content": ["algorithm": "m.megolm.v1.aes-sha2"]]]
                var room: [String: Any] = ["timeline": ["events": []]]
                if boundary != "missing-state" { room["state"] = ["events": boundary == "malformed-state" ? [[:]] : stateEvents] }
                let payload: [String: Any] = ["next_batch": "s1", "rooms": ["join": [Self.roomId: room]]]
                URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: payload)]))
                let batch = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId)
                XCTAssertTrue(batch.plaintextAllowedRooms.isEmpty)
            }
            for operation in 0..<4 {
                URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
                do {
                    switch operation {
                    case 0: _ = try await client.sendTextMessage(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, transactionId: Self.txn1, body: "secret")
                    case 1: _ = try await client.editMessage(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, transactionId: Self.txn1, targetEventId: "$event", newBody: "secret")
                    case 2: _ = try await client.sendReaction(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, transactionId: Self.txn1, targetEventId: "$event", emojiKey: "👍")
                    default: _ = try await client.uploadChannelAttachment(organisationId: Self.orgId, channelId: Self.channelId, payload: AttachmentUploadPayload(filename: "secret.txt", contentType: .plainText, data: Data([1])))
                    }
                    XCTFail("Expected plaintext refusal for \(boundary)")
                } catch { XCTAssertEqual(error as? MatrixClientFailure, .plaintextForbidden) }
                XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "No HTTP for \(boundary) operation \(operation)")
            }
        }
    }

    func testSyncExposesRoomAuthorityLossAndRetainsItAfterLeave() async throws {
        let origin = "https://atelier.matrix.kodera.io"
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: origin, roomId: Self.roomId, isConfidential: false)
        func sync(_ rooms: [String: Any], since: String?) async throws -> MatrixSyncBatch {
            let payload: [String: Any] = ["next_batch": "s1", "rooms": rooms]
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: payload)]))
            return try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, since: since)
        }
        let initial = try await sync(["join": [Self.roomId: ["state": ["events": []], "timeline": ["events": []]]]], since: nil)
        XCTAssertTrue(initial.authorityLostRooms.isEmpty)
        let unchanged = try await sync([:], since: "one")
        XCTAssertTrue(unchanged.authorityLostRooms.isEmpty)
        let unrelated = try await sync(["leave": ["!other:example.org": [:]]], since: "two")
        XCTAssertTrue(unrelated.authorityLostRooms.isEmpty)
        let left = try await sync(["leave": [Self.roomId: [:]]], since: "three")
        XCTAssertEqual(left.authorityLostRooms, [Self.roomId]); XCTAssertTrue(left.plaintextAllowedRooms.isEmpty)
        let stillLost = try await sync([:], since: "four")
        XCTAssertEqual(stillLost.authorityLostRooms, [Self.roomId])
        let cleared = try await sync([:], since: nil)
        XCTAssertEqual(cleared.authorityLostRooms, [Self.roomId])
    }

    func testSecurityTransitionsExposeAuthorityLossWithoutMembershipLoss() async throws {
        let origin = "https://atelier.matrix.kodera.io"
        for boundary in ["m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential", "core-confidential", "core-unknown"] {
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
            await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: origin, roomId: Self.roomId, isConfidential: false)
            func sync(events: [[String: Any]], since: String?) async throws -> MatrixSyncBatch {
                let room: [String: Any] = ["state": ["events": []], "timeline": ["events": events]]
                let payload: [String: Any] = ["next_batch": "s", "rooms": ["join": [Self.roomId: room]]]
                URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: payload)]))
                return try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, since: since)
            }
            let initial = try await sync(events: [], since: nil)
            XCTAssertEqual(initial.plaintextAllowedRooms, [Self.roomId]); XCTAssertTrue(initial.authorityLostRooms.isEmpty)
            if boundary.hasPrefix("core-") {
                await client.updateChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, isConfidential: boundary == "core-confidential" ? true : nil)
            }
            let batch = try await sync(events: boundary.hasPrefix("core-") ? [] : [["type": boundary, "state_key": "", "content": [:]]], since: initial.nextBatch)
            XCTAssertTrue(batch.plaintextAllowedRooms.isEmpty); XCTAssertEqual(batch.authorityLostRooms, [Self.roomId])
            let unchanged = try await sync(events: [], since: batch.nextBatch)
            XCTAssertEqual(unchanged.authorityLostRooms, [Self.roomId])
        }
    }

    func testMalformedIncrementalStateRevokesPlaintextWithoutSendHTTP() async throws {
        let origin = "https://atelier.matrix.kodera.io"
        for malformed: Any in [["events": NSNull()], 123, "bad", NSNull(), ["events": [:]]] {
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
            await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: origin, roomId: Self.roomId, isConfidential: false)
            func installState(_ state: Any) throws {
                let payload: [String: Any] = ["next_batch": "s1", "rooms": ["join": [Self.roomId: ["state": state, "timeline": ["events": []]]]]]
                URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: payload)]))
            }
            try installState(["events": []])
            let initial = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId)
            XCTAssertTrue(initial.plaintextAllowedRooms.contains(Self.roomId))
            // Matrix permits an empty state object on incremental sync.
            try installState([String: Any]())
            let empty = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, since: initial.nextBatch)
            XCTAssertTrue(empty.plaintextAllowedRooms.contains(Self.roomId))
            try installState(malformed)
            do {
                _ = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, since: empty.nextBatch)
                XCTFail("Malformed incremental state must fail closed")
            } catch { XCTAssertEqual(error, .protocolViolation) }
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do {
                _ = try await client.sendTextMessage(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, transactionId: Self.txn1, body: "secret")
                XCTFail("Malformed state must revoke plaintext authority")
            } catch { XCTAssertEqual(error, .plaintextForbidden) }
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        }
    }

    func testJoinIsIdempotentEncodedAndAdmissionFailureIsTyped() async throws {
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        for _ in 0..<2 {
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{\"room_id\":\"\(Self.roomId)\"}".utf8)]))
            try await client.joinRoom(homeserverOrigin: "https://atelier.matrix.kodera.io", matrixAccessToken: "token", roomId: Self.roomId)
            XCTAssertEqual(URLProtocolFixture.requests.first?.httpMethod, "POST")
            XCTAssertTrue(URLProtocolFixture.requests.first?.url?.absoluteString.contains("%21roomAlpha%3Aatelier.matrix.kodera.io/join") == true)
        }
        URLProtocolFixture.install(.body(status: 403, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            try await client.joinRoom(homeserverOrigin: "https://atelier.matrix.kodera.io", matrixAccessToken: "token", roomId: Self.roomId)
            XCTFail("Expected admission refusal")
        } catch { XCTAssertEqual(error, .forbidden) }
    }

    func testScopedSyncAdmitsLargeRoomAndRejectsResponseAboveCeiling() async throws {
        let origin = "https://atelier.matrix.kodera.io"
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: origin, roomId: Self.roomId, isConfidential: false)
        let payload: [String: Any] = ["next_batch": "s1", "padding": String(repeating: "x", count: 70_000), "rooms": ["join": [Self.roomId: ["state": ["events": []], "timeline": ["events": []]]]]]
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try JSONSerialization.data(withJSONObject: payload)]))
        let batch = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId)
        XCTAssertTrue(batch.plaintextAllowedRooms.contains(Self.roomId))
        let url = try XCTUnwrap(URLProtocolFixture.requests.first?.url)
        let filterText = try XCTUnwrap(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first(where: { $0.name == "filter" })?.value)
        let filter = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(filterText.utf8)) as? [String: Any])
        let room = try XCTUnwrap(filter["room"] as? [String: Any])
        XCTAssertEqual(room["rooms"] as? [String], [Self.roomId])
        XCTAssertEqual((room["timeline"] as? [String: Int])?["limit"], 25)
        await client.updateChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, isConfidential: true)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            _ = try await client.sendTextMessage(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId, transactionId: Self.txn1, body: "secret")
            XCTFail("Core confidentiality must revoke plaintext authority")
        } catch { XCTAssertEqual(error, .plaintextForbidden) }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(repeating: 32, count: 262_145)]))
        do {
            _ = try await client.sync(homeserverOrigin: origin, matrixAccessToken: "token", roomId: Self.roomId)
            XCTFail("Expected response ceiling")
        } catch { XCTAssertEqual(error, .protocolViolation) }
    }

    func testCoreRoomClassificationMustBeExplicitAndConsistent() throws {
        let fixture = #"{"state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"00000000-0000-4000-8000-000000000020","categories":[],"uncategorised_channels":[{"id":"00000000-0000-4000-8000-000000000010","kind":"text","name":"general","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","isConfidential":false}],"organisation_id":"00000000-0000-4000-8000-000000000001"}"#
        let base = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(fixture.utf8)) as? [String: Any])
        for value: Bool? in [false, true, nil] {
            var root = base
            var channels = try XCTUnwrap(root["uncategorised_channels"] as? [[String: Any]])
            channels[0]["isConfidential"] = value
            root["uncategorised_channels"] = channels
            let snapshot = try CoreWorkspaceClient.decode(JSONSerialization.data(withJSONObject: root), organisationId: Self.orgId)
            XCTAssertEqual(snapshot.uncategorisedChannels.first?.isConfidential, value)
        }
        var root = base
        var channels = try XCTUnwrap(root["uncategorised_channels"] as? [[String: Any]])
        channels[0]["confidential"] = true
        root["uncategorised_channels"] = channels
        XCTAssertThrowsError(try CoreWorkspaceClient.decode(JSONSerialization.data(withJSONObject: root), organisationId: Self.orgId))
    }

    func testCoreRequesterAdmitsValidatedPaginationQueryPutAndDeleteAndRefusesInjection() async throws {
        let pageBody = Data(#"{"data":[],"has_more":false,"next_cursor":null}"#.utf8)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [pageBody]))

        let tokens = FakeTokens()
        let requester = try makeRequester(tokens)
        let okReply = await requester.get(
            path: "/api/v1/notifications",
            query: [("limit", "50"), ("cursor", "sig_v1:1tGabc:token-01")]
        )
        XCTAssertEqual(okReply, .answered(status: 200, body: pageBody))
        XCTAssertEqual(
            URLProtocolFixture.requests.first?.url?.absoluteString,
            "https://core.test/api/v1/notifications?limit=50&cursor=sig_v1%3A1tGabc%3Atoken-01"
        )

        // Invalid query keys, duplicate keys, out-of-range limits, and injection characters refuse before fetching tokens.
        let badQueries: [[(String, String)]] = [
            [("unknown", "1")],
            [("limit", "0")],
            [("limit", "201")],
            [("limit", "05")],
            [("limit", "10"), ("limit", "20")],
            [("cursor", "abc&admin=1")],
            [("cursor", "abc#frag")],
            [("cursor", "")],
        ]
        for badQuery in badQueries {
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [pageBody]))
            let guardedTokens = FakeTokens()
            let guardedRequester = try makeRequester(guardedTokens)
            let refused = await guardedRequester.get(path: "/api/v1/notifications", query: badQuery)
            XCTAssertEqual(refused, .pathRefused)
            let asked = await guardedTokens.requested
            XCTAssertEqual(asked, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        }

        // PUT and DELETE honour bearer auth and status codes.
        URLProtocolFixture.install(.body(status: 204, headers: Self.jsonHeaders, chunks: []))
        let putReply = await requester.put(path: "/api/v1/resource", jsonBody: Data(#"{"ok":true}"#.utf8))
        XCTAssertEqual(putReply, .answered(status: 204, body: Data()))
        XCTAssertEqual(URLProtocolFixture.requests.first?.httpMethod, "PUT")

        URLProtocolFixture.install(.body(status: 204, headers: Self.jsonHeaders, chunks: []))
        let deleteReply = await requester.delete(path: "/api/v1/resource")
        XCTAssertEqual(deleteReply, .answered(status: 204, body: Data()))
        XCTAssertEqual(URLProtocolFixture.requests.first?.httpMethod, "DELETE")
    }

    func testTimelineReducerOptimisticReconciliationRepliesSenderVerifiedEditsReactionsAndRedactions() throws {
        var reducer = MatrixTimelineReducer(ownUserId: "@alice:atelier.matrix.kodera.io")

        // 1. Enqueue optimistic send, mark failed, retry, then reconcile via /sync echo preserving UI key.
        let optimistic = reducer.enqueueOptimisticSend(
            transactionId: Self.txn1,
            body: "Bonjour l'équipe",
            nowMs: 1_700_000_000_000
        )
        XCTAssertEqual(optimistic.key, "txn:\(Self.txn1)")
        XCTAssertEqual(reducer.messages.first?.deliveryStatus, .sending)

        reducer.markOptimisticFailed(transactionId: Self.txn1)
        XCTAssertEqual(reducer.messages.first?.deliveryStatus, .failed)

        reducer.markOptimisticRetrying(transactionId: Self.txn1)
        XCTAssertEqual(reducer.messages.first?.deliveryStatus, .sending)

        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$msg1",
                sender: "@alice:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_100,
                msgtype: "m.text",
                body: "Bonjour l'équipe",
                transactionId: Self.txn1
            ),
            // 2. Reply with Matrix fallback quote stripped.
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$msg2",
                sender: "@bob:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_200,
                msgtype: "m.text",
                body: "> <@alice:atelier.matrix.kodera.io> Bonjour l'équipe\n\nPrêt pour la revue",
                replyToEventId: "$msg1"
            ),
        ])

        XCTAssertEqual(reducer.messages.count, 2)
        XCTAssertEqual(reducer.messages[0].key, "txn:\(Self.txn1)", "Optimistic row key must remain stable on ack")
        XCTAssertEqual(reducer.messages[0].eventId, "$msg1")
        XCTAssertEqual(reducer.messages[0].deliveryStatus, .sent)
        XCTAssertEqual(reducer.messages[1].body, "Prêt pour la revue")
        XCTAssertEqual(reducer.messages[1].replyPreview?.sender, "alice")
        XCTAssertEqual(reducer.messages[1].replyPreview?.bodyExcerpt, "Bonjour l'équipe")

        // 3. Foreign-sender m.replace is ignored; same-sender m.replace updates body and marks edited.
        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$spoofEdit",
                sender: "@mallory:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_300,
                msgtype: "m.text",
                body: "* Spoofed",
                newContentBody: "Spoofed",
                relationType: "m.replace",
                relatesToEventId: "$msg1"
            )
        ])
        XCTAssertEqual(reducer.messages[0].body, "Bonjour l'équipe")
        XCTAssertFalse(reducer.messages[0].isEdited)

        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$realEdit",
                sender: "@alice:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_400,
                msgtype: "m.text",
                body: "* Bonjour l'équipe (mis à jour)",
                newContentBody: "Bonjour l'équipe (mis à jour)",
                relationType: "m.replace",
                relatesToEventId: "$msg1"
            )
        ])
        XCTAssertEqual(reducer.messages[0].body, "Bonjour l'équipe (mis à jour)")
        XCTAssertTrue(reducer.messages[0].isEdited)

        // 4. Reactions: valid single-grapheme counted & own reaction tracked; invalid multi-grapheme ignored; redaction removes reaction.
        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.reaction",
                eventId: "$react1",
                sender: "@alice:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_500,
                relationType: "m.annotation",
                relatesToEventId: "$msg1",
                reactionKey: "🚀"
            ),
            MatrixRawTimelineEvent(
                type: "m.reaction",
                eventId: "$react2",
                sender: "@bob:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_501,
                relationType: "m.annotation",
                relatesToEventId: "$msg1",
                reactionKey: "🚀"
            ),
            MatrixRawTimelineEvent(
                type: "m.reaction",
                eventId: "$reactInvalid",
                sender: "@bob:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_502,
                relationType: "m.annotation",
                relatesToEventId: "$msg1",
                reactionKey: "🚀🔥"
            ),
        ])
        XCTAssertEqual(reducer.messages[0].reactions.count, 1)
        XCTAssertEqual(reducer.messages[0].reactions[0].key, "🚀")
        XCTAssertEqual(reducer.messages[0].reactions[0].count, 2)
        XCTAssertTrue(reducer.messages[0].reactions[0].isSelectedByMe)
        XCTAssertEqual(reducer.messages[0].reactions[0].myReactionEventId, "$react1")

        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.redaction",
                eventId: "$redactReact1",
                sender: "@alice:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_600,
                redactsEventId: "$react1"
            )
        ])
        XCTAssertEqual(reducer.messages[0].reactions[0].count, 1)
        XCTAssertFalse(reducer.messages[0].reactions[0].isSelectedByMe)

        // 5. Redacting message clears body, edited flag, and reactions.
        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.redaction",
                eventId: "$redactMsg1",
                sender: "@alice:atelier.matrix.kodera.io",
                originServerTs: 1_700_000_000_700,
                redactsEventId: "$msg1"
            )
        ])
        XCTAssertTrue(reducer.messages[0].isRedacted)
        XCTAssertEqual(reducer.messages[0].body, "")
        XCTAssertTrue(reducer.messages[0].reactions.isEmpty)
    }

    func testMatrixRoomClientDiscoveryAliasSyncSendAndThreeStepAttachmentUpload() async throws {
        let requester = try makeRequester()
        let client = MatrixRoomClient(
            coreRequester: requester,
            loopback: .refuse,
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )

        // 1. Well-known 200 discovery with trailing slash normalization.
        URLProtocolFixture.install(.body(
            status: 200,
            headers: Self.jsonHeaders,
            chunks: [Data(#"{"m.homeserver":{"base_url":"https://hs.atelier.matrix.kodera.io/"}}"#.utf8)]
        ))
        let discovered = try await client.discoverHomeserverOrigin(
            organisationSlug: "atelier",
            matrixDomain: "matrix.kodera.io"
        )
        XCTAssertEqual(discovered, "https://hs.atelier.matrix.kodera.io")

        // 2. Well-known 404 fallback to https://{slug}.{matrixDomain}.
        URLProtocolFixture.install(.body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let fallback = try await client.discoverHomeserverOrigin(
            organisationSlug: "atelier",
            matrixDomain: "matrix.kodera.io"
        )
        XCTAssertEqual(fallback, "https://atelier.matrix.kodera.io")

        // 3. Canonical alias #kodera-ch-{channelId}:{serverName} resolution.
        URLProtocolFixture.install(.body(
            status: 200,
            headers: Self.jsonHeaders,
            chunks: [Data(#"{"room_id":"!roomAlpha:atelier.matrix.kodera.io"}"#.utf8)]
        ))
        let resolved = try await client.resolveChannelRoomId(
            homeserverOrigin: fallback,
            matrixAccessToken: "mtx_tok_01",
            channelId: Self.channelId,
            serverName: "atelier.matrix.kodera.io"
        )
        XCTAssertEqual(resolved.rawValue, Self.roomId)
        XCTAssertEqual(
            URLProtocolFixture.requests.first?.url?.absoluteString,
            "https://atelier.matrix.kodera.io/_matrix/client/v3/directory/room/%23kodera-ch-\(Self.channelId)%3Aatelier.matrix.kodera.io"
        )

        // 4. Room-scoped /sync with security state and limit 25.
        let syncPayload = Data(#"""
        {
          "next_batch": "s72_99",
          "rooms": {
            "join": {
              "!roomAlpha:atelier.matrix.kodera.io": {
                "state": {"events": []},
                "timeline": {
                  "events": [
                    {
                      "type": "m.room.message",
                      "event_id": "$ev1",
                      "sender": "@alice:atelier.matrix.kodera.io",
                      "origin_server_ts": 1700000000000,
                      "content": { "msgtype": "m.text", "body": "Salut" }
                    }
                  ]
                }
              }
            }
          }
        }
        """#.utf8)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [syncPayload]))
        await client.bindChannelSecurity(organisationId: Self.orgId, channelId: Self.channelId, origin: fallback, roomId: Self.roomId, isConfidential: false)
        let syncBatch = try await client.sync(
            homeserverOrigin: fallback,
            matrixAccessToken: "mtx_tok_01",
            roomId: Self.roomId,
            since: nil
        )
        XCTAssertEqual(syncBatch.nextBatch, "s72_99")
        XCTAssertEqual(syncBatch.roomEvents[Self.roomId]?.count, 1)
        let syncURL = try XCTUnwrap(URLProtocolFixture.requests.first?.url?.absoluteString)
        XCTAssertTrue(syncURL.contains("rooms"))
        XCTAssertTrue(syncURL.contains("25"))

        // 5. 3-step Core scoped attachment upload + Matrix message send with io.kodera.attachments.
        let fileBytes = Data("rapport-kodera".utf8)
        let expectedSha = MatrixRoomClient.sha256LowercaseHex(fileBytes)
        let ticketJSON = Data(#"""
        {
          "attachmentId": "\#(Self.attachmentId)",
          "uploadUrl": "https://storage.kodera.io/put-object-01",
          "method": "PUT",
          "headers": { "Content-Type": "text/plain" },
          "expiresAt": "2026-12-01T00:00:00Z"
        }
        """#.utf8)
        let completedJSON = Data(#"""
        {
          "id": "\#(Self.attachmentId)",
          "filename": "notes.txt",
          "contentType": "text/plain",
          "sizeBytes": \#(fileBytes.count),
          "sha256": "\#(expectedSha)",
          "downloadUrl": "https://storage.kodera.io/get-object-01",
          "expiresAt": "2026-12-01T00:05:00Z",
          "disposition": "attachment"
        }
        """#.utf8)
        URLProtocolFixture.install(sequence: [
            .body(status: 201, headers: Self.jsonHeaders, chunks: [ticketJSON]),
            .body(status: 200, headers: [:], chunks: []),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [completedJSON]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"event_id":"$sentWithAttachment"}"#.utf8)]),
        ])
        let uploadPayload = try AttachmentUploadPayload(
            filename: "notes.txt",
            contentType: .plainText,
            data: fileBytes
        )
        let ref = try await client.uploadChannelAttachment(
            organisationId: Self.orgId,
            channelId: Self.channelId,
            payload: uploadPayload
        )
        XCTAssertEqual(ref.id, Self.attachmentId)
        XCTAssertEqual(ref.filename, "notes.txt")

        let sentEventId = try await client.sendTextMessage(
            homeserverOrigin: fallback,
            matrixAccessToken: "mtx_tok_01",
            roomId: Self.roomId,
            transactionId: Self.txn2,
            body: "",
            attachments: [ref]
        )
        XCTAssertEqual(sentEventId, "$sentWithAttachment")

        let recordedRequests = URLProtocolFixture.requests
        XCTAssertEqual(recordedRequests.count, 4)
        XCTAssertNotNil(recordedRequests[0].value(forHTTPHeaderField: "Authorization"))
        XCTAssertNotNil(recordedRequests[0].value(forHTTPHeaderField: "Idempotency-Key"))
        // Step 2 presigned PUT must NEVER carry Core or Matrix Authorization credentials!
        XCTAssertEqual(recordedRequests[1].httpMethod, "PUT")
        XCTAssertNil(recordedRequests[1].value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(recordedRequests[2].url?.path, "/api/v1/organisations/\(Self.orgId)/workspace/attachments/\(Self.attachmentId)/complete")
    }

    func testPushWakeupCoordinatorRegistersRejectsCleartextCatchesUpAndRevokesOnSignOut() async throws {
        let requester = try makeRequester()
        let coordinator = PushWakeupCoordinator(requester: requester)

        let p256dh = String(repeating: "A", count: 87)
        let auth = String(repeating: "B", count: 22)

        // 1. Register wakeup endpoint sending with an explicit iOS platform.
        URLProtocolFixture.install(.body(status: 204, headers: Self.jsonHeaders, chunks: []))
        try await coordinator.registerDeviceWakeup(
            deviceId: Self.deviceId,
            endpoint: "https://push.kodera.io/w/device-42",
            p256dh: p256dh,
            auth: auth
        )
        let registerReq = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(registerReq.httpMethod, "PUT")
        XCTAssertEqual(registerReq.url?.path, "/api/v1/push/subscriptions/\(Self.deviceId)")
        let registerBody = try XCTUnwrap(
            JSONSerialization.jsonObject(with: try URLProtocolFixture.bodyData(registerReq)) as? [String: String]
        )
        XCTAssertEqual(Set(registerBody.keys), ["endpoint", "p256dh", "auth", "platform"])
        XCTAssertNil(registerBody["surface"])
        XCTAssertEqual(registerBody["platform"], "ios")
        URLProtocolFixture.install(.body(status: 204, headers: Self.jsonHeaders, chunks: []))
        try await coordinator.registerDeviceWakeup(deviceId: Self.deviceId, endpoint: "https://push.kodera.io/device-01", p256dh: p256dh, auth: auth)
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
        let repeated = try XCTUnwrap(URLProtocolFixture.requests.first)
        let repeatedBody = try XCTUnwrap(JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(repeated)) as? [String: String])
        XCTAssertEqual(repeatedBody["platform"], "ios")

        // 2. Cleartext leak (top-level or nested inside transport) is rejected before any network call.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let leakyPayload = Data(#"""
        {
          "wakeup_id": "01935800-0000-7000-8000-000000000301",
          "organisation_id": "\#(Self.orgId)",
          "body": "plaintext leak"
        }
        """#.utf8)
        do {
            _ = try await coordinator.handleIncomingWakeup(rawPayload: leakyPayload, expectedOrganisationId: Self.orgId)
            XCTFail("Expected cleartext rejection")
        } catch {
            XCTAssertEqual(error, .payloadRejected(.cleartextPayloadForbidden(field: "body")))
        }
        let nestedTransportLeak = Data(#"""
        {
          "wakeup_id": "01935800-0000-7000-8000-000000000301",
          "organisation_id": "\#(Self.orgId)",
          "sync_hint": "sync_v1_42",
          "transport": { "body": "secret" }
        }
        """#.utf8)
        do {
            _ = try await coordinator.handleIncomingWakeup(rawPayload: nestedTransportLeak, expectedOrganisationId: Self.orgId)
            XCTFail("Expected nested transport cleartext rejection")
        } catch {
            XCTAssertEqual(error, .payloadRejected(.cleartextPayloadForbidden(field: "transport.body")))
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

        // 3. Admitted payload-free wakeup fetches /api/v1/notifications and runs Matrix catch-up.
        let inboxJSON = Data(#"""
        {
          "data": [
            {
              "id": "01935800-0000-7000-8000-000000000401",
              "kind": "mention",
              "resourceId": "\#(Self.channelId)",
              "createdAt": "2026-11-23T00:00:00Z",
              "readAt": null
            }
          ],
          "has_more": false,
          "next_cursor": null
        }
        """#.utf8)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [inboxJSON]))
        let syncCounter = CounterBox()
        let validWakeup = Data(#"""
        {
          "wakeup_id": "01935800-0000-7000-8000-000000000301",
          "organisation_id": "\#(Self.orgId)",
          "sync_hint": "sync_v1_42"
        }
        """#.utf8)
        let page = try await coordinator.handleIncomingWakeup(
            rawPayload: validWakeup,
            expectedOrganisationId: Self.orgId,
            inboxLimit: 25
        ) {
            syncCounter.increment()
        }
        XCTAssertEqual(page.items.count, 1)
        XCTAssertEqual(page.items.first?.kind, .mention)
        XCTAssertEqual(syncCounter.value, 1)
        XCTAssertEqual(URLProtocolFixture.requests.first?.url?.absoluteString, "https://core.test/api/v1/notifications?limit=25")

        // 4. Sign-out revokes via DELETE.
        URLProtocolFixture.install(.body(status: 204, headers: Self.jsonHeaders, chunks: []))
        try await coordinator.revokeOnSignOut(deviceId: Self.deviceId)
        XCTAssertEqual(URLProtocolFixture.requests.first?.httpMethod, "DELETE")
        XCTAssertEqual(URLProtocolFixture.requests.first?.url?.path, "/api/v1/push/subscriptions/\(Self.deviceId)")
    }

    func testEditRedactionRecomputesPriorBodyPrunesEvictedReactionsHandlesLimitedGapAndFencesOidcLogin() async throws {
        var reducer = MatrixTimelineReducer(ownUserId: "@alice:atelier.kodera.io")

        // 1. Edit chain: original -> edit1 -> edit2; redacting edit2 restores edit1; redacting edit1 restores original!
        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$orig",
                sender: "@alice:atelier.kodera.io",
                originServerTs: 1_000,
                msgtype: "m.text",
                body: "Version originale"
            ),
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$edit1",
                sender: "@alice:atelier.kodera.io",
                originServerTs: 1_100,
                msgtype: "m.text",
                body: "* Version 1",
                newContentBody: "Version 1",
                relationType: "m.replace",
                relatesToEventId: "$orig"
            ),
            MatrixRawTimelineEvent(
                type: "m.room.message",
                eventId: "$edit2",
                sender: "@alice:atelier.kodera.io",
                originServerTs: 1_200,
                msgtype: "m.text",
                body: "* Version 2",
                newContentBody: "Version 2",
                relationType: "m.replace",
                relatesToEventId: "$orig"
            ),
        ])
        XCTAssertEqual(reducer.messages.first?.body, "Version 2")
        XCTAssertTrue(reducer.messages.first?.isEdited == true)

        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.redaction",
                eventId: "$redEdit2",
                sender: "@alice:atelier.kodera.io",
                originServerTs: 1_300,
                redactsEventId: "$edit2"
            ),
        ])
        XCTAssertEqual(reducer.messages.first?.body, "Version 1")
        XCTAssertTrue(reducer.messages.first?.isEdited == true)

        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.room.redaction",
                eventId: "$redEdit1",
                sender: "@alice:atelier.kodera.io",
                originServerTs: 1_400,
                redactsEventId: "$edit1"
            ),
        ])
        XCTAssertEqual(reducer.messages.first?.body, "Version originale")
        XCTAssertEqual(reducer.messages.first?.isEdited, false)

        // 2. Reaction pruning on 250-message eviction + 512 orphan cap.
        reducer.applyEvents([
            MatrixRawTimelineEvent(
                type: "m.reaction",
                eventId: "$reactOrig",
                sender: "@bob:atelier.kodera.io",
                originServerTs: 1_500,
                relationType: "m.annotation",
                relatesToEventId: "$orig",
                reactionKey: "👍"
            ),
        ])
        XCTAssertEqual(reducer.trackedReactionCount, 1)

        var floodMessages: [MatrixRawTimelineEvent] = []
        for idx in 1...255 {
            floodMessages.append(
                MatrixRawTimelineEvent(
                    type: "m.room.message",
                    eventId: "$m\(idx)",
                    sender: "@bob:atelier.kodera.io",
                    originServerTs: Int64(2_000 + idx),
                    msgtype: "m.text",
                    body: "Msg \(idx)"
                )
            )
        }
        reducer.applyEvents(floodMessages)
        XCTAssertEqual(reducer.messages.count, MatrixTimelineReducer.maxTimelineMessages)
        XCTAssertEqual(reducer.trackedReactionCount, 0, "Reactions targeting evicted messages must be pruned")

        var orphanReactions: [MatrixRawTimelineEvent] = []
        for idx in 1...600 {
            orphanReactions.append(
                MatrixRawTimelineEvent(
                    type: "m.reaction",
                    eventId: "$orphan\(idx)",
                    sender: "@bob:atelier.kodera.io",
                    originServerTs: Int64(5_000 + idx),
                    relationType: "m.annotation",
                    relatesToEventId: "$futureEvent",
                    reactionKey: "🎉"
                )
            )
        }
        reducer.applyEvents(orphanReactions)
        XCTAssertEqual(reducer.trackedReactionCount, MatrixTimelineReducer.maxTrackedReactions)

        // 3. Incremental limited == true gap resets stale synced items while preserving local failed optimistic send.
        _ = reducer.enqueueOptimisticSend(transactionId: Self.txn1, body: "Brouillon local", nowMs: 9_000)
        reducer.markOptimisticFailed(transactionId: Self.txn1)
        reducer.applySyncDelta(
            MatrixRoomSyncDelta(
                events: [
                    MatrixRawTimelineEvent(
                        type: "m.room.message",
                        eventId: "$postGap",
                        sender: "@bob:atelier.kodera.io",
                        originServerTs: 9_500,
                        msgtype: "m.text",
                        body: "Après coupure"
                    ),
                ],
                limited: true,
                prevBatch: "p_gap_1"
            ),
            backfilledEvents: [
                MatrixRawTimelineEvent(
                    type: "m.room.message",
                    eventId: "$backfilled1",
                    sender: "@alice:atelier.kodera.io",
                    originServerTs: 9_400,
                    msgtype: "m.text",
                    body: "Historique récupéré"
                ),
            ]
        )
        XCTAssertEqual(reducer.messages.map(\.body), ["Historique récupéré", "Après coupure", "Brouillon local"])
        XCTAssertEqual(reducer.messages.last?.deliveryStatus, .failed)

        // 4. SessionFence + Synapse OIDC SSO (`m.login.token`) + OIDC `sub` != MemberProfile.id + vault seal/restore + logout.
        let fence = SessionFence()
        let requester = try makeRequester()
        let client = MatrixRoomClient(
            coreRequester: requester,
            loopback: .refuse,
            fence: fence,
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )
        XCTAssertEqual(MatrixRoomClient.deriveMatrixDomain(fromCoreApiOrigin: "https://api.kodera.io", loopback: .refuse), "kodera.io")

        // Verify SSO redirect request + immediate `loginToken`/`state` stripping + state mismatch refusal.
        let ssoReq = try MatrixRoomClient.buildSsoRedirectRequest(
            homeserverOrigin: "https://atelier.kodera.io",
            state: "fixed_state_0123456789abcdef",
            loopback: .refuse
        )
        XCTAssertTrue(ssoReq.ssoRedirectURL.absoluteString.hasPrefix("https://atelier.kodera.io/_matrix/client/v3/login/sso/redirect?redirectUrl="))
        let granted = try MatrixRoomClient.consumeSsoCallbackURI(
            "io.kodera.app:/oauth2redirect?state=fixed_state_0123456789abcdef&loginToken=syt_single_use_tok&keep=1",
            expectedState: ssoReq.state
        )
        XCTAssertEqual(granted.loginToken, "syt_single_use_tok")
        XCTAssertEqual(granted.redactedCallbackURI, "io.kodera.app:/oauth2redirect?keep=1")
        XCTAssertFalse(granted.redactedCallbackURI.contains("syt_single_use_tok"))
        XCTAssertFalse(granted.redactedCallbackURI.contains("fixed_state"))

        do {
            _ = try MatrixRoomClient.consumeSsoCallbackURI(
                "io.kodera.app:/oauth2redirect?state=wrong_state_0123456789abcdef&loginToken=syt_single_use_tok",
                expectedState: ssoReq.state
            )
            XCTFail("Expected state mismatch refusal")
        } catch {
            XCTAssertEqual(error, .forbidden)
        }

        // Regression (Items 1 & 2): MemberProfile.id != oidcSubject.
        // If Synapse returns `@<memberProfileId>:atelier.kodera.io` instead of `@<oidcSubject>:atelier.kodera.io`,
        // `authenticateWithSso` MUST immediately call `POST /_matrix/client/v3/logout` before throwing `.forbidden`.
        let memberProfilePersonId = "11111111-2222-4333-8444-555555555555"
        let oidcSubject = "oidc-sub-77777777-8888-4999-8000-aaaaaaaaaaaa"
        XCTAssertNotEqual(memberProfilePersonId, oidcSubject)

        let wrongSubjectLoginJSON = Data("""
        {"user_id":"@\(memberProfilePersonId):atelier.kodera.io","access_token":"mtx_leaked_1","refresh_token":"mtx_ref_bad","device_id":"\(Self.deviceId)"}
        """.utf8)
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [wrongSubjectLoginJSON]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        do {
            _ = try await client.authenticateWithSso(
                homeserverOrigin: "https://atelier.kodera.io",
                serverName: "atelier.kodera.io",
                deviceId: Self.deviceId,
                expectedSubject: oidcSubject,
                ssoAuthorizer: { req throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                    try MatrixRoomClient.consumeSsoCallbackURI(
                        "\(req.callbackURI)&loginToken=sso_tok_mismatch",
                        expectedState: req.state
                    )
                }
            )
            XCTFail("Expected mismatched user_id refusal")
        } catch {
            XCTAssertEqual(error, .forbidden)
        }
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path ?? "" }, [
            "/_matrix/client/v3/login",
            "/_matrix/client/v3/logout",
        ])
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mtx_leaked_1")

        let vaultBox = VaultBytesBox()
        let signInPrompts = CounterBox()
        let transport = MatrixChannelConversationTransport(
            roomClient: client,
            organisationId: Self.orgId,
            organisationSlug: "atelier",
            matrixDomain: "kodera.io",
            vaultDeviceId: Self.deviceId,
            initialExpectedSubject: oidcSubject,
            expectedSubjectProvider: { oidcSubject },
            ssoAuthorizer: { req throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                signInPrompts.increment()
                return try MatrixRoomClient.consumeSsoCallbackURI(
                    "\(req.callbackURI)&loginToken=sso_tok_valid_01",
                    expectedState: req.state
                )
            },
            loadVault: { _, _ in vaultBox.load() },
            saveVault: { _, _, data, _, _ in vaultBox.save(data); return true }
        )

        let loginJSON = Data("""
        {"user_id":"@\(oidcSubject):atelier.kodera.io","access_token":"mtx_live_1","refresh_token":"mtx_ref_1","device_id":"\(Self.deviceId)"}
        """.utf8)
        let dirJSON = Data(#"{"room_id":"!roomAlpha:atelier.kodera.io"}"#.utf8)
        let syncLimitedJSON = Data(#"""
        {
          "next_batch": "s_next_2",
          "rooms": {
            "join": {
              "!roomAlpha:atelier.kodera.io": {
                "timeline": {
                  "limited": true,
                  "prev_batch": "s_prev_1",
                  "events": []
                }
              }
            }
          }
        }
        """#.utf8)
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"00000000-0000-4000-8000-000000000020","categories":[],"uncategorised_channels":[{"id":"00000000-0000-4000-8000-000000000010","kind":"text","name":"general","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","isConfidential":false}],"organisation_id":"00000000-0000-4000-8000-000000000001"}"#.utf8)]),
            .body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [loginJSON]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [dirJSON]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [dirJSON]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [syncLimitedJSON]),
        ])
        let boot = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        let loginRequest = try XCTUnwrap(URLProtocolFixture.requests.dropFirst(2).first)
        let sentLoginBody = String(decoding: try URLProtocolFixture.bodyData(loginRequest), as: UTF8.self)
        XCTAssertTrue(sentLoginBody.contains("\"type\":\"m.login.token\""))
        XCTAssertTrue(sentLoginBody.contains("\"token\":\"sso_tok_valid_01\""))
        XCTAssertTrue(sentLoginBody.contains("\"refresh_token\":true"))
        XCTAssertEqual(boot.roomId, "!roomAlpha:atelier.kodera.io")
        XCTAssertEqual(boot.initialBatch.roomDeltas["!roomAlpha:atelier.kodera.io"]?.limited, true)
        XCTAssertEqual(boot.initialBatch.roomDeltas["!roomAlpha:atelier.kodera.io"]?.prevBatch, "s_prev_1")
        XCTAssertEqual(transport.ownUserId, "@\(oidcSubject):atelier.kodera.io")
        XCTAssertNotNil(vaultBox.load())

        // 401 triggers Matrix /refresh and retries seamlessly.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"access_token":"mtx_live_2","refresh_token":"mtx_ref_2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"chunk":[]}"#.utf8)]),
        ])
        let backfilled = try await transport.backfillRoomMessages(
            roomId: "!roomAlpha:atelier.kodera.io",
            fromToken: "s_prev_1",
            limit: 10
        )
        XCTAssertTrue(backfilled.isEmpty)
        XCTAssertEqual(signInPrompts.value, 1)

        // A background poll whose session cannot be renewed silently fails instead of opening the sign-in sheet.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do {
            _ = try await transport.syncRoom(roomId: "!roomAlpha:atelier.kodera.io", since: "s_next_2", allowsSignInPrompt: false)
            XCTFail("Expected a silent poll to fail without a sign-in prompt")
        } catch {
            XCTAssertEqual(error, .unauthorized)
        }
        XCTAssertEqual(signInPrompts.value, 1)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path ?? "" }, [
            "/_matrix/client/v3/sync",
            "/_matrix/client/v3/refresh",
        ])

        // The same poll filling a gap: its backfill follows the same rule.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do {
            _ = try await transport.backfillRoomMessages(
                roomId: "!roomAlpha:atelier.kodera.io",
                fromToken: "s_prev_1",
                limit: 10,
                allowsSignInPrompt: false
            )
            XCTFail("Expected a silent backfill to fail without a sign-in prompt")
        } catch {
            XCTAssertEqual(error, .unauthorized)
        }
        XCTAssertEqual(signInPrompts.value, 1)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.lastPathComponent ?? "" }, ["messages", "refresh"])

        // Logout revokes the rotated token, and fence invalidation blocks any subsequent call before network I/O.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        await transport.logoutIfAuthenticated()
        XCTAssertEqual(URLProtocolFixture.requests.first?.url?.path, "/_matrix/client/v3/logout")

        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        fence.invalidate()
        do {
            _ = try await client.sync(homeserverOrigin: "https://atelier.kodera.io", matrixAccessToken: "mtx_live_2", roomId: Self.roomId)
            XCTFail("Expected fence refusal")
        } catch {
            XCTAssertEqual(error, .signedOut)
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }
}

private final class VaultBytesBox: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Data?
    func load() -> Data? { lock.withLock { stored } }
    func save(_ data: Data) { lock.withLock { stored = data } }
}

private final class CounterBox: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() { lock.withLock { count += 1 } }
}

extension MatrixRoomAndWakeupTests {
    func testRefusedInteractiveLoginLogsOutOnlyWhileTheOriginIsAuthorized() async throws {
        let server = "atelier.kodera.test"
        let loginPath = "/_matrix/client/v3/login"
        let logoutPath = "/_matrix/client/v3/logout"
        let login = Data("""
        {"user_id":"@alice:\(server)","access_token":"fixture-access","device_id":"\(Self.deviceId)"}
        """.utf8)

        for withdrawOrigin in [false, true] {
            let epoch = CounterBox(), accountGeneration = CounterBox()
            let loginResponse = URLProtocolResponseGate()
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                          protocolClass: URLProtocolFixture.self, timeout: 5)
            let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
                organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
                expectedSubjectProvider: { "alice" },
                ssoAuthorizer: { request throws(MatrixClientFailure) in
                    try MatrixRoomClient.consumeSsoCallbackURI(
                        "\(request.callbackURI)&loginToken=fixture-login", expectedState: request.state)
                },
                loadVault: { _, _ in nil },
                saveVault: { _, _, _, _, _ in XCTFail("the login response has no refresh token"); return false },
                sessionExchanger: { _ in .notOffered },
                admitAccount: { MatrixAccountAdmission(generation: 0, memberTapped: $0) },
                admissionCurrent: { $0.generation == UInt64(accountGeneration.value) },
                authorityEpoch: { UInt64(epoch.value) })
            URLProtocolFixture.install(sequence: [
                .body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
                .gated(status: 200, data: login, gate: loginResponse),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            ])

            let worker = Task {
                try await transport.syncRoom(roomId: "!room:\(server)", since: nil,
                                             allowsSignInPrompt: true, allowsInteractiveFallback: true)
            }
            let deadline = ContinuousClock.now.advanced(by: .seconds(3))
            while URLProtocolFixture.requests.count < 2, ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
            let loginRequest = URLProtocolFixture.requests.last
            XCTAssertEqual(loginRequest?.url?.host, server)
            guard loginRequest?.url?.path == loginPath else {
                worker.cancel()
                _ = await worker.result
                XCTFail("the interactive login request must reach the origin")
                return
            }
            await loginResponse.waitUntilStarted()
            accountGeneration.increment()
            if withdrawOrigin { epoch.increment() }
            loginResponse.release()
            do {
                _ = try await worker.value
                XCTFail("the incomplete login response must be refused")
            } catch {
                XCTAssertEqual(error as? MatrixClientFailure, withdrawOrigin ? .serviceUnavailable : .protocolViolation)
            }
            let paths = URLProtocolFixture.requests.map { $0.url?.path }
            XCTAssertEqual(paths, withdrawOrigin
                ? ["/.well-known/matrix/client", loginPath]
                : ["/.well-known/matrix/client", loginPath, logoutPath])
        }
    }

    func testFailedVaultWriteDoesNotLogOutAfterAuthorityIsWithdrawnWhileWaitingForRoomClient() async throws {
        let server = "atelier.kodera.test"
        let session = try PersistedMatrixSession(homeserverOrigin: "https://\(server)", serverName: server,
            userId: "@alice:\(server)", deviceId: "DEVICE", accessToken: "fixture-access", refreshToken: nil)
        let epoch = CounterBox(), reservations = CounterBox()
        let actorHeld = XCTestExpectation(description: "room client actor held")
        let disposeChecked = XCTestExpectation(description: "detached logout read the authorized epoch")
        let releaseActor = DispatchSemaphore(value: 0)
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      protocolClass: URLProtocolFixture.self)
        let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
            organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
            expectedSubjectProvider: { "alice" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .unauthorized },
            loadVault: { _, _ in nil },
            saveVault: { _, _, _, canSave, _ throws(MatrixClientFailure) in
                XCTAssertTrue(canSave())
                throw .forbidden
            },
            sessionExchanger: { _ in .session(session) },
            beginDeviceLogout: { _, _, _ in
                reservations.increment()
                return MatrixDeviceLogoutLease()
            },
            authorityEpoch: {
                let current = epoch.value
                // After reservation, the detached check is the first read. Keep its snapshot even when
                // the test advances the epoch before that check returns to the detached task.
                if reservations.value > 0, current == 0 { disposeChecked.fulfill() }
                return UInt64(current)
            })
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))

        let holder = Task { await client.holdForLogoutTest(started: actorHeld, release: releaseActor) }
        let held = await XCTWaiter.fulfillment(of: [actorHeld], timeout: 3)
        XCTAssertEqual(held, .completed)
        let worker = Task { try await transport.syncWorkspace() }
        let checked = await XCTWaiter.fulfillment(of: [disposeChecked], timeout: 3)
        XCTAssertEqual(checked, .completed)
        epoch.increment()
        releaseActor.signal()
        await holder.value
        do {
            _ = try await worker.value
            XCTFail("the vault write must fail")
        } catch { XCTAssertEqual(error as? MatrixClientFailure, .forbidden) }
        XCTAssertEqual(reservations.value, 1)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testLogoutConfirmedDoesNotSendWhenAuthorizationIsRefused() async {
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let confirmed = await MatrixRoomClient.logoutConfirmed(
            homeserverOrigin: "https://atelier.kodera.test", matrixAccessToken: "fixture-access",
            loopback: .refuse, protocolClass: URLProtocolFixture.self, shouldLogout: { false })
        XCTAssertFalse(confirmed)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testRecoveryDoesNotSaveOrLogOutAfterAuthorityIsWithdrawn() async throws {
        enum Withdrawal: CaseIterable { case beforeSave, vaultRefuses, vaultThrows }
        let server = "atelier.kodera.test"
        let origin = "https://\(server)"
        let original = try PersistedMatrixSession(homeserverOrigin: origin, serverName: server,
            userId: "@alice:\(server)", deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
            accessToken: "fixture-original", refreshToken: nil)
        let replacement = try PersistedMatrixSession(homeserverOrigin: origin, serverName: server,
            userId: original.userId, deviceId: original.deviceId, accessToken: "fixture-recovered", refreshToken: nil)
        let originalBytes = try original.encodeVaultData()

        for withdrawal in Withdrawal.allCases {
            let epoch = CounterBox(), exchanges = CounterBox(), saves = CounterBox()
            let vault = VaultBytesBox()
            vault.save(originalBytes)
            let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                          protocolClass: URLProtocolFixture.self)
            let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
                organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
                expectedSubjectProvider: { "alice" },
                ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .unauthorized },
                loadVault: { _, _ in vault.load() },
                saveVault: { _, _, bytes, canSave, _ throws(MatrixClientFailure) in
                    saves.increment()
                    XCTAssertTrue(canSave())
                    epoch.increment()
                    if withdrawal == .vaultThrows { throw .forbidden }
                    guard canSave() else { return false }
                    vault.save(bytes)
                    return true
                },
                sessionExchanger: { request in
                    XCTAssertEqual(request.reason, .refreshRefused)
                    exchanges.increment()
                    if withdrawal == .beforeSave { epoch.increment() }
                    return .session(replacement)
                },
                authorityEpoch: { UInt64(epoch.value) })
            URLProtocolFixture.install(sequence: [
                .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            ])

            do {
                _ = try await transport.syncWorkspace()
                XCTFail("recovery must stop when the workspace withdraws the origin")
            } catch {
                XCTAssertEqual(error, .serviceUnavailable, "\(withdrawal)")
            }
            XCTAssertEqual(exchanges.value, 1)
            XCTAssertEqual(saves.value, withdrawal == .beforeSave ? 0 : 1)
            XCTAssertEqual(vault.load(), originalBytes)
            await transport.logoutIfAuthenticated()
            XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.lastPathComponent }, ["sync"],
                           "no logout or bearer retry after \(withdrawal)")
        }
    }

    func testExchangeDoesNotSubmitFreshIDTokenAfterAuthorityIsWithdrawn() async throws {
        let exchangeURL = try XCTUnwrap(URL(string: "https://atelier.kodera.test/_kodera/session/exchange"))
        let epoch = CounterBox(), ended = CounterBox()
        let token = URLProtocolResponseGate()
        let fence = SessionFence()
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      fence: fence, protocolClass: URLProtocolFixture.self)
        let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
            organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
            expectedSubjectProvider: { "alice" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .unauthorized },
            loadVault: { _, _ in nil },
            saveVault: { _, _, _, _, _ in XCTFail("the exchange never issues a session"); return false },
            sessionExchanger: { request throws(MatrixClientFailure) in
                try request.beforeSubmit?()
                let idToken: String = await withCheckedContinuation { continuation in
                    token.start { continuation.resume(returning: "fixture-id-token") }
                }
                XCTAssertFalse(request.shouldLogoutCancelled("DEVICE", "fixture-access"))
                try request.beforeSubmit?()
                let configuration = URLSessionConfiguration.ephemeral
                configuration.protocolClasses = [URLProtocolFixture.self]
                let session = URLSession(configuration: configuration)
                defer { session.invalidateAndCancel() }
                var submission = URLRequest(url: exchangeURL)
                submission.httpMethod = "POST"
                submission.setValue("Bearer \(idToken)", forHTTPHeaderField: "Authorization")
                _ = try? await session.data(for: submission)
                return .unavailable
            },
            interactiveFallbackAvailable: false,
            onAccessEnded: { _ in ended.increment() },
            sessionFence: fence,
            authorityEpoch: { UInt64(epoch.value) })
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))

        let worker = Task { try await transport.syncWorkspace() }
        await token.waitUntilStarted()
        epoch.increment()
        token.release()
        do {
            _ = try await worker.value
            XCTFail("the exchange must stop after the origin is withdrawn")
        } catch { XCTAssertEqual(error as? MatrixClientFailure, .serviceUnavailable) }
        XCTAssertFalse(fence.isInvalidated)
        XCTAssertEqual(ended.value, 0)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no ID token submission or logout")
    }

    func testQueuedRoomSyncDoesNotSendBearerAfterAuthorityIsWithdrawn() async throws {
        let server = "atelier.kodera.test"
        let epoch = CounterBox(), gate = URLProtocolResponseGate()
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      protocolClass: URLProtocolFixture.self, timeout: 10)
        let session = try PersistedMatrixSession(homeserverOrigin: "https://\(server)", serverName: server,
            userId: "@alice:\(server)", deviceId: "DEVICE", accessToken: "fixture-access", refreshToken: nil)
        let bytes = try session.encodeVaultData()
        let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
            organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
            expectedSubjectProvider: { "alice" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .unauthorized },
            loadVault: { _, _ in bytes },
            saveVault: { _, _, _, _, _ in XCTFail("the session was restored"); return false },
            authorityEpoch: { UInt64(epoch.value) })
        let response = Data(#"{"next_batch":"first"}"#.utf8)
        URLProtocolFixture.install(sequence: [
            .gated(status: 200, data: response, gate: gate),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [response]),
        ])

        let first = Task { try await transport.syncRoom(roomId: "!first:\(server)", since: nil) }
        await gate.waitUntilStarted()
        let queued = Task { try await transport.syncRoom(roomId: "!queued:\(server)", since: nil) }
        let deadline = ContinuousClock.now.advanced(by: .seconds(3))
        var waiting = await client.syncWaiterCount
        while waiting == 0, ContinuousClock.now < deadline {
            try? await Task.sleep(for: .milliseconds(5))
            waiting = await client.syncWaiterCount
        }
        XCTAssertEqual(waiting, 1)
        epoch.increment()
        gate.release()
        let firstBatch = try await first.value
        XCTAssertEqual(firstBatch.nextBatch, "first")
        do {
            _ = try await queued.value
            XCTFail("the queued room request must stop after the origin is withdrawn")
        } catch { XCTAssertEqual(error as? MatrixClientFailure, .serviceUnavailable) }
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.value(forHTTPHeaderField: "Authorization") },
                       ["Bearer fixture-access"], "only the sync already in flight sent a bearer")
    }

    func testWorkspaceRecoverySendsNoBearerAfterForegroundAuthorityIsWithdrawn() async throws {
        let origin = "https://atelier.kodera.test"
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      protocolClass: URLProtocolFixture.self, timeout: 5)
        let session = try PersistedMatrixSession(homeserverOrigin: origin, serverName: "atelier.kodera.test",
            userId: "@alice:atelier.kodera.test", deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
            accessToken: "fixture-original", refreshToken: "fixture-refresh")
        let vault = VaultBytesBox(), epoch = CounterBox()
        vault.save(try session.encodeVaultData())
        let registration = try MatrixPusherRegistration(pushKey: "fixture-push-key",
            gateway: XCTUnwrap(URL(string: "https://push.example.test/notify")), appId: "io.kodera.test",
            appName: "Kodera", deviceName: "Test", language: "en")
        let transport = MatrixChannelConversationTransport(roomClient: client, organisationId: Self.orgId,
            organisationSlug: "atelier", matrixDomain: "kodera.test", vaultDeviceId: Self.deviceId,
            expectedSubjectProvider: { "alice" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .unauthorized },
            loadVault: { _, _ in vault.load() },
            saveVault: { _, _, data, _, _ in vault.save(data); return true },
            authorityEpoch: { UInt64(epoch.value) },
            prepareSession: { session throws(MatrixClientFailure) in
                try await client.setPusher(registration, session: session)
            },
            revalidateRecovery: { _ in epoch.value == 0 })
        let refresh = URLProtocolResponseGate()
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .gated(status: 200, data: Data(#"{"access_token":"fixture-recovered"}"#.utf8), gate: refresh),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"recovered"}"#.utf8)]),
        ])
        let worker = Task { try await transport.syncWorkspace() }
        let deadline = ContinuousClock.now.advanced(by: .seconds(3))
        while URLProtocolFixture.requests.count < 3, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        let requestsBeforeReturn = URLProtocolFixture.requests
        guard requestsBeforeReturn.map({ $0.url?.path }) == [
            "/_matrix/client/v3/pushers/set", "/_matrix/client/v3/sync", "/_matrix/client/v3/refresh",
        ] else {
            worker.cancel()
            _ = await worker.result
            return XCTFail("workspace sync must reach the held refresh")
        }
        await refresh.waitUntilStarted()
        // Foreground revalidation advances the authority epoch when Core withdraws the origin.
        epoch.increment()
        refresh.release()
        do {
            _ = try await worker.value
            XCTFail("recovery must stop after the origin is withdrawn")
        } catch { XCTAssertEqual(error as? MatrixClientFailure, .serviceUnavailable) }
        let afterReturn = URLProtocolFixture.requests.dropFirst(requestsBeforeReturn.count)
        XCTAssertTrue(afterReturn.isEmpty, "no pusher or sync request may send the recovered bearer")
    }

    func testPusherSendsTheSessionCredentialAndClassifiesConnectionLoss() async throws {
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse,
                                      protocolClass: URLProtocolFixture.self)
        let session = try PersistedMatrixSession(homeserverOrigin: "https://atelier.example.test",
            serverName: "atelier.example.test", userId: "@alice:atelier.example.test", deviceId: "DEVICE",
            accessToken: "fixture-access", refreshToken: nil)
        let registration = try MatrixPusherRegistration(pushKey: "fixture-push-key",
            gateway: XCTUnwrap(URL(string: "https://push.example.test/notify")), appId: "io.kodera.test",
            appName: "Kodera", deviceName: "Test", language: "en")

        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        try await client.setPusher(registration, session: session)
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(request.url?.path, "/_matrix/client/v3/pushers/set")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture-access")

        URLProtocolFixture.install(.failure(.notConnectedToInternet))
        do {
            try await client.setPusher(registration, session: session)
            XCTFail("connection loss must fail registration")
        } catch {
            guard case .transport = error else { return XCTFail("expected a transport failure, found \(error)") }
        }
    }

    func testPushWakeupInboxAcceptsReminderAndSkipsUnknownFutureKinds() async throws {
        let requester = try makeRequester()
        let coordinator = PushWakeupCoordinator(requester: requester)

        let inboxJSON = Data(#"""
        {
          "data": [
            {
              "id": "01935800-0000-7000-8000-000000000411",
              "kind": "reminder",
              "resourceId": "\#(Self.channelId)",
              "createdAt": "2026-12-18T10:00:00Z",
              "readAt": null
            },
            {
              "id": "01935800-0000-7000-8000-000000000412",
              "kind": "future_kind_v2",
              "resourceId": "\#(Self.channelId)",
              "createdAt": "2026-12-18T10:01:00Z",
              "readAt": null
            }
          ],
          "has_more": false,
          "next_cursor": null
        }
        """#.utf8)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [inboxJSON]))
        let page = try await coordinator.fetchNotificationInbox(limit: 20)
        XCTAssertEqual(page.items.count, 1)
        XCTAssertEqual(page.items.first?.kind, .reminder)
        XCTAssertEqual(page.items.first?.id, "01935800-0000-7000-8000-000000000411")

        // An unknown future kind with malformed fields must still fail closed with .protocolViolation.
        let malformedFutureJSON = Data(#"""
        {
          "data": [
            {
              "id": "01935800-0000-7000-8000-000000000413",
              "kind": "future_kind_v2",
              "resourceId": "not-a-uuid",
              "createdAt": "2026-12-18T10:02:00Z",
              "readAt": null
            }
          ],
          "has_more": false,
          "next_cursor": null
        }
        """#.utf8)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [malformedFutureJSON]))
        do {
            _ = try await coordinator.fetchNotificationInbox(limit: 20)
            XCTFail("Expected protocolViolation for malformed unknown-kind item")
        } catch {
            XCTAssertEqual(error, .protocolViolation)
        }
    }
}

private extension MatrixRoomClient {
    func holdForLogoutTest(started: XCTestExpectation, release: DispatchSemaphore) {
        started.fulfill()
        XCTAssertEqual(release.wait(timeout: .now() + 10), .success)
    }
}
