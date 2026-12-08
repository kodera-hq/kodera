import Foundation
import XCTest
import KoderaDomain
@testable import KoderaClient

final class CoreProximityClientTests: XCTestCase {
    private let workspace = "11111111-1111-4111-8111-111111111111"

    private func valid() -> [String: Any] {
        ["workspace_id": workspace, "event_scope": "default", "epoch_mac_key": String(repeating: "ab", count: 32),
         "epoch": 2_000, "epoch_expires_at": 1_800_900, "epoch_rotation_seconds": 900]
    }

    func testExplicitBootstrapUsesBoundedPostAndOneRefreshWithSameBody() async throws {
        let response = try JSONSerialization.data(withJSONObject: valid())
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: [:], chunks: []),
            .body(status: 200, headers: ["Content-Type": "application/json"], chunks: [response])
        ])
        let tokens = FakeTokens()
        let requester = try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse, tokens: tokens,
            protocolClass: URLProtocolFixture.self, timeout: 2)
        let material = try await CoreProximityClient(requester: requester, clock: { 1_800_000 }).bootstrap(workspaceId: workspace)
        XCTAssertEqual(material.workspaceId, workspace)
        XCTAssertEqual(material.epochMacKey, Data(repeating: 0xab, count: 32))
        XCTAssertEqual(material.epochExpiresAtUnixSeconds, 1_800_900)
        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.count, 2)
        XCTAssertEqual(requests.map(\.httpMethod), ["POST", "POST"])
        XCTAssertEqual(requests.map { $0.url?.absoluteString }, Array(repeating: "https://core.test/api/v1/proximity/bootstrap", count: 2))
        XCTAssertEqual(try URLProtocolFixture.bodyData(requests[0]), try URLProtocolFixture.bodyData(requests[1]))
        let refreshed = await tokens.forcedRefreshes
        XCTAssertEqual(refreshed, 1)
        requester.invalidate()
    }

    func testBootstrapRefusesCrossWorkspaceWeakKeysUnknownFieldsAndWrongEpochTypes() throws {
        var mutations: [[String: Any]] = []
        let changes: [(String, Any)] = [
            ("workspace_id", "22222222-2222-4222-8222-222222222222"), ("event_scope", "other"),
            ("epoch_mac_key", String(repeating: "00", count: 32)), ("epoch_mac_key", String(repeating: "AB", count: 32)),
            ("epoch_mac_key", "ab"), ("epoch_rotation_seconds", 901), ("epoch", true), ("epoch", -1), ("epoch", 1.5),
            ("epoch", 2_001), ("epoch", 1_999), ("epoch_expires_at", 1_800_901), ("epoch_expires_at", 1_800_000),
            ("workspace_beacon_key", String(repeating: "ab", count: 32)), ("extra", "unexpected")
        ]
        for (key, value) in changes {
            var changed = valid(); changed[key] = value; mutations.append(changed)
        }
        for mutation in mutations {
            XCTAssertThrowsError(try CoreProximityClient.decode(JSONSerialization.data(withJSONObject: mutation), workspaceId: workspace, nowUnixSeconds: 1_800_000))
        }
        XCTAssertThrowsError(try CoreProximityClient.decode(Data("{\"epoch\":1,\"epoch\":2}".utf8), workspaceId: workspace))
    }

    func testOversizePostIsRefusedBeforeAskingForAnyToken() async throws {
        let tokens = FakeTokens()
        let requester = try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse, tokens: tokens,
            protocolClass: URLProtocolFixture.self, timeout: 2)
        let reply = await requester.post(path: "/api/v1/proximity/bootstrap", jsonBody: Data(repeating: 0, count: 65_537))
        XCTAssertEqual(reply, .tooLarge)
        let count = await tokens.requested
        XCTAssertEqual(count, 0)
        requester.invalidate()
    }
    private var testOrigin: String {
        var components = URLComponents()
        components.scheme = "https"
        components.host = "core.test"
        return components.string ?? ""
    }

    private func brokerPeer() -> [String: Any] {
        ["handle": "nearby-member", "status_note": "Available", "rolling_pseudonym": "0123456789abcdef",
         "transport": "hybrid", "distance_band": "near", "expires_in_seconds": 900, "expires_at": 1_800_900]
    }

    func testPresenceRequestsUseExactSchemasAndMethods() async throws {
        let receipt: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "handle": "local-member",
            "status_note": "Hello", "rolling_pseudonym": "fedcba9876543210", "epoch": 2000,
            "ttl_seconds": 900, "expires_at": 1_800_900, "gps_persisted": false]
        let resolved: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "peers": [brokerPeer()]]
        var nearby = resolved
        nearby["self"] = ["handle": "local-member", "status_note": "Hello", "expires_in_seconds": 900, "expires_at": 1_800_900]
        let responses = try [receipt, resolved, nearby, ["checked_out": true]].enumerated().map { index, fields in
            URLProtocolFixture.Response.body(status: index == 0 ? 201 : 200,
                headers: ["Content-Type": "application/json"], chunks: [try JSONSerialization.data(withJSONObject: fields)])
        }
        URLProtocolFixture.install(sequence: responses)
        let requester = try CoreRequester(coreApiOrigin: testOrigin, loopback: .refuse, tokens: FakeTokens(),
            protocolClass: URLProtocolFixture.self, timeout: 2)
        defer { requester.invalidate() }
        let client = CoreProximityClient(requester: requester)
        let receiptValue = try await client.checkIn(workspaceId: workspace, beaconTokenHex: String(repeating: "ab", count: 32),
            ttlSeconds: 900, statusNote: "Hello", handle: "local-member")
        XCTAssertEqual(receiptValue.handle, "local-member")
        XCTAssertEqual(receiptValue.ttlSeconds, 900)
        XCTAssertFalse(receiptValue.gpsPersisted)
        let peers = try await client.resolve(workspaceId: workspace,
            observedTokens: [(String(repeating: "cd", count: 32), "immediate", "ble")])
        let fromNearby = try await client.nearby(workspaceId: workspace)
        XCTAssertEqual(peers, fromNearby)
        XCTAssertEqual(peers.first?.statusNote, "Available")
        await client.departPresence(workspaceId: workspace)
        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.map(\.httpMethod), ["POST", "POST", "GET", "POST"])
        XCTAssertEqual(requests.prefix(3).map { $0.url?.lastPathComponent }, ["checkin", "resolve", "nearby"])
        XCTAssertEqual(requests[2].url?.query, "workspace_id=" + workspace + "&event_scope=default")
        let first = try XCTUnwrap(JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(requests[0])) as? [String: Any])
        XCTAssertEqual(Set(first.keys), ["workspace_id", "event_scope", "beacon_token", "ttl_seconds", "status_note", "handle", "transport", "distance_band"])
        let second = try XCTUnwrap(JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(requests[1])) as? [String: Any])
        let observed = try XCTUnwrap(second["observed_tokens"] as? [[String: String]])
        XCTAssertEqual(observed, [["beacon_token": String(repeating: "cd", count: 32), "distance_band": "immediate", "transport": "ble"]])
        let departure = try XCTUnwrap(JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(requests[3])) as? [String: String])
        XCTAssertEqual(departure, ["workspace_id": workspace, "event_scope": "default"])
    }

    func testNearbyQueryAdmissionRefusesMalformedValuesAndOtherPathsBeforeTokens() async throws {
        let path = "/api/v1/proximity/nearby"
        for scope in ["default", "event_01-a", String(repeating: "a", count: 32)] {
            XCTAssertEqual(CoreRequester.encodeAdmittedQuery([("workspace_id", workspace), ("event_scope", scope)], path: path),
                           "?workspace_id=" + workspace + "&event_scope=" + scope)
        }
        let tokens = FakeTokens()
        let requester = try CoreRequester(coreApiOrigin: testOrigin, loopback: .refuse, tokens: tokens,
            protocolClass: URLProtocolFixture.self, timeout: 2)
        defer { requester.invalidate() }
        let bad: [[(String, String)]] = [
            [("workspace_id", "00000000-0000-0000-0000-000000000000")], [("workspace_id", workspace.uppercased() + " ")],
            [("workspace_id", "anything")], [("workspace_id", workspace), ("workspace_id", workspace)],
            [("latitude", "0")], [("cursor", "next")], [("limit", "1")],
            [("workspace_id", "ABCDEFAB-1111-4111-8111-111111111111")],
            [("event_scope", "default"), ("event_scope", "default")], [("event_scope", ""), ("event_scope", "-a"), ("event_scope", "_a"), ("event_scope", "A")], [("event_scope", "é")],
            [("event_scope", "default&limit=1")], [("event_scope", "default\n")], [("event_scope", "a.b")],
            [("event_scope", String(repeating: "a", count: 33))]]
        for query in bad {
            let reply = await requester.get(path: path, query: query)
            XCTAssertEqual(reply, .pathRefused)
        }
        let elsewhere = await requester.get(path: "/api/v1/me", query: [("workspace_id", workspace)])
        XCTAssertEqual(elsewhere, .pathRefused)
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
    }

    func testPeerResponsesRefuseUnknownFieldsCrossWorkspaceAndNonIntegerBounds() throws {
        for (key, value) in [("expires_at", true as Any), ("expires_at", -1), ("expires_in_seconds", 0),
                             ("expires_in_seconds", -1), ("expires_in_seconds", 7201), ("distance_band", "far"),
                             ("transport", "gps"), ("rolling_pseudonym", "ABCDEF0123456789"), ("status_note", "\u{E000}"),
                             ("latitude", 0)] {
            var peer = brokerPeer(); peer[key] = value
            let envelope: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "peers": [peer]]
            XCTAssertThrowsError(try CoreProximityClient.decodePeers(JSONSerialization.data(withJSONObject: envelope),
                workspaceId: workspace, includesSelf: false))
        }
        for (key, value) in [("expires_at", -1), ("expires_in_seconds", 0), ("expires_in_seconds", -1), ("expires_in_seconds", 7201)] {
            var nearby: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "peers": []]
            var own: [String: Any] = ["handle": "local-member", "status_note": "Hello", "expires_in_seconds": 900, "expires_at": 1_800_900]
            own[key] = value
            nearby["self"] = own
            XCTAssertThrowsError(try CoreProximityClient.decodePeers(JSONSerialization.data(withJSONObject: nearby),
                workspaceId: workspace, includesSelf: true))
        }
        let envelope: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "peers": [brokerPeer(), brokerPeer()]]
        let data = try JSONSerialization.data(withJSONObject: envelope)
        XCTAssertThrowsError(try CoreProximityClient.decodePeers(data, workspaceId: workspace, includesSelf: false))
        XCTAssertThrowsError(try CoreProximityClient.decodePeers(data,
            workspaceId: "22222222-2222-4222-8222-222222222222", includesSelf: false))
    }

    func testCheckInRefusesNegativeEpochOrExpiry() async throws {
        for (key, value) in [("epoch", -1), ("expires_at", -1), ("ttl_seconds", -900)] {
            var receipt: [String: Any] = ["workspace_id": workspace, "event_scope": "default", "handle": "local-member",
                "status_note": "Hello", "rolling_pseudonym": "fedcba9876543210", "epoch": 2000,
                "ttl_seconds": 900, "expires_at": 1_800_900, "gps_persisted": false]
            receipt[key] = value
            let response = URLProtocolFixture.Response.body(status: 201, headers: ["Content-Type": "application/json"],
                chunks: [try JSONSerialization.data(withJSONObject: receipt)])
            URLProtocolFixture.install(sequence: [response])
            let requester = try CoreRequester(coreApiOrigin: testOrigin, loopback: .refuse, tokens: FakeTokens(),
                protocolClass: URLProtocolFixture.self, timeout: 2)
            defer { requester.invalidate() }
            let client = CoreProximityClient(requester: requester)
            do {
                _ = try await client.checkIn(workspaceId: workspace, beaconTokenHex: String(repeating: "ab", count: 32),
                    ttlSeconds: 900, statusNote: "Hello", handle: nil)
                XCTFail("expected negative \(key) to be refused")
            } catch {}
        }
    }

    func testDepartureIsBoundedAndRefusalDoesNotEscape() async throws {
        URLProtocolFixture.install(.hold)
        let requester = try CoreRequester(coreApiOrigin: testOrigin, loopback: .refuse, tokens: FakeTokens(),
            protocolClass: URLProtocolFixture.self, timeout: 10)
        defer { requester.invalidate() }
        let start = ContinuousClock.now
        await CoreProximityClient(requester: requester).departPresence(workspaceId: workspace)
        XCTAssertLessThan(start.duration(to: .now), .seconds(5))
        let stops = await URLProtocolFixture.waitForStop()
        XCTAssertGreaterThan(stops, 0)
    }

}
