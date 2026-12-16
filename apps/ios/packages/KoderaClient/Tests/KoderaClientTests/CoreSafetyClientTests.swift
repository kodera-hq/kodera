import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import KoderaClient

@MainActor
final class CoreSafetyClientTests: XCTestCase {
    private let organisation = UUID(uuidString: "00000000-0000-7000-8000-000000000001")!
    private let membership = UUID(uuidString: "00000000-0000-7000-8000-000000000002")!
    private let channel = UUID(uuidString: "00000000-0000-7000-8000-000000000003")!
    private let key = UUID(uuidString: "00000000-0000-7000-8000-000000000004")!
    private let nilID = UUID(uuidString: "00000000-0000-0000-0000-000000000000")!
    private let deletion = """
    {"id":"00000000-0000-7000-8000-000000000001","scope":"account","kind":"deletion","status":"queued"}
    """
    private let report = """
    {"id":"00000000-0000-7000-8000-000000000001","membershipId":"00000000-0000-7000-8000-000000000002",
    "reason":"Spam","status":"open","resolution":null,"createdAt":"2026-01-01T12:00:00Z"}
    """

    private func client(_ tokens: FakeTokens = FakeTokens()) throws -> CoreSafetyClient {
        CoreSafetyClient(requester: try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse,
            tokens: tokens, protocolClass: URLProtocolFixture.self, timeout: 2))
    }
    private func response(_ status: Int, _ body: String = "") -> URLProtocolFixture.Response {
        .body(status: status, headers: ["Content-Type": "application/json"], chunks: [Data(body.utf8)])
    }
    private func json(_ request: URLRequest) throws -> [String: String] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(request)) as? [String: String])
    }
    private func createReport(_ client: CoreSafetyClient, reason: String = " Spam ") async
        -> Result<AbuseReportReceipt, CoreSafetyError> {
        await client.createAbuseReport(organisationId: organisation, membershipId: membership, channelId: channel,
            eventId: "$message:example.test", reason: reason, idempotencyKey: key)
    }

    func testDeletionExactRequestAndReplay() async throws {
        let client = try client()
        for status in [202, 200] {
            URLProtocolFixture.install(response(status, deletion))
            let result = await client.requestAccountDeletion(reason: "  Leaving\n", idempotencyKey: key)
            guard case let .success(receipt) = result else { return XCTFail("\(result)") }
            XCTAssertEqual(receipt.id, organisation)
            XCTAssertEqual(receipt.status, .queued)
            let request = try XCTUnwrap(URLProtocolFixture.requests.first)
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, "https://core.test/api/v1/me/privacy/deletions")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Idempotency-Key"), key.uuidString.lowercased())
            XCTAssertEqual(try json(request), ["confirmation": "delete", "reason": "Leaving"])
        }
        URLProtocolFixture.install(response(202, deletion))
        _ = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
        XCTAssertEqual(try json(XCTUnwrap(URLProtocolFixture.requests.first)), ["confirmation": "delete"])
    }

    func testReportExactRequestAndReplay() async throws {
        let client = try client()
        for status in [201, 200] {
            URLProtocolFixture.install(response(status, report))
            let result = await createReport(client)
            guard case let .success(receipt) = result else { return XCTFail("\(result)") }
            XCTAssertEqual(receipt.membershipId, membership)
            XCTAssertEqual(receipt.status, .open)
            XCTAssertEqual(receipt.reason, "Spam")
            let request = try XCTUnwrap(URLProtocolFixture.requests.first)
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.path, "/api/v1/organisations/\(organisation.uuidString.lowercased())/workspace/reports")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Idempotency-Key"), key.uuidString.lowercased())
            XCTAssertEqual(try json(request), ["membershipId": membership.uuidString.lowercased(),
                "channelId": channel.uuidString.lowercased(), "eventId": "$message:example.test", "reason": "Spam"])
        }
        URLProtocolFixture.install(response(201, report))
        _ = await client.createAbuseReport(organisationId: organisation, membershipId: membership, channelId: nil,
            eventId: nil, reason: "Spam", idempotencyKey: key)
        XCTAssertEqual(try json(XCTUnwrap(URLProtocolFixture.requests.first)),
            ["membershipId": membership.uuidString.lowercased(), "reason": "Spam"])
    }

    func testFetchChecksReceiptIdentityAndUsesGet() async throws {
        let client = try client()
        URLProtocolFixture.install(response(200, deletion))
        let result = await client.fetchAccountDeletion(requestId: organisation)
        guard case .success = result else { return XCTFail("\(result)") }
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertEqual(request.url?.path, "/api/v1/me/privacy/deletions/\(organisation.uuidString.lowercased())")
        XCTAssertNil(request.value(forHTTPHeaderField: "Idempotency-Key"))
        let mismatch = await client.fetchAccountDeletion(requestId: membership)
        XCTAssertEqual(mismatch, .failure(.protocolViolation))
    }

    func testReportTrimsEventIdBeforeSerializing() async throws {
        let client = try client()
        URLProtocolFixture.install(response(201, report))
        let result = await client.createAbuseReport(organisationId: organisation, membershipId: membership,
            channelId: channel, eventId: "  $message:example.test  ", reason: "Spam", idempotencyKey: key)
        guard case .success = result else { return XCTFail("\(result)") }
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(try json(request)["eventId"], "$message:example.test")
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
    }

    func testHTTP400IsRejectedForBothMutations() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(response(400))
        let deletionResult = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
        let reportResult = await createReport(client)
        XCTAssertEqual(deletionResult, .failure(.rejected))
        XCTAssertEqual(reportResult, .failure(.rejected))
        XCTAssertEqual(URLProtocolFixture.requests.count, 2)
        let refreshes = await tokens.forcedRefreshes
        let localEnds = await tokens.localEnds
        XCTAssertEqual(refreshes, 0)
        XCTAssertEqual(localEnds, 0)
    }

    func testHTTP404IsNotFoundForMutationsAndFetch() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(response(404))
        let deletionResult = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
        let reportResult = await createReport(client)
        let fetchResult = await client.fetchAccountDeletion(requestId: organisation)
        XCTAssertEqual(deletionResult, .failure(.notFound))
        XCTAssertEqual(reportResult, .failure(.notFound))
        XCTAssertEqual(fetchResult, .failure(.notFound))
        XCTAssertEqual(URLProtocolFixture.requests.count, 3)
        let refreshes = await tokens.forcedRefreshes
        let localEnds = await tokens.localEnds
        XCTAssertEqual(refreshes, 0)
        XCTAssertEqual(localEnds, 0)
    }

    func testOnlyTransientSafetyErrorsAreRetryable() {
        let retryable: [CoreSafetyError] = [.unavailable, .identityUnavailable, .protocolViolation,
            .transport(.timeout), .transport(.offline), .transport(.tls),
            .transport(.authenticationChallenge), .transport(.other)]
        for error in retryable { XCTAssertTrue(error.isRetryable, "\(error)") }
        let definitive: [CoreSafetyError] = [.invalidInput, .forbidden, .conflict, .rejected,
            .notFound, .signedOut, .signedOutNotWiped]
        for error in definitive { XCTAssertFalse(error.isRetryable, "\(error)") }
    }

    func test401RefreshesOnceAndPreservesBodyAndKeyForBothMutations() async throws {
        for isDeletion in [true, false] {
            let tokens = FakeTokens()
            let client = try client(tokens)
            URLProtocolFixture.install(sequence: [response(401), response(isDeletion ? 202 : 201, isDeletion ? deletion : report)])
            if isDeletion {
                let result = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
                guard case .success = result else { return XCTFail("\(result)") }
            } else {
                let result = await createReport(client)
                guard case .success = result else { return XCTFail("\(result)") }
            }
            let requests = URLProtocolFixture.requests
            XCTAssertEqual(requests.count, 2)
            XCTAssertEqual(try json(requests[0]), try json(requests[1]))
            XCTAssertEqual(requests.map { $0.value(forHTTPHeaderField: "Idempotency-Key") },
                [key.uuidString.lowercased(), key.uuidString.lowercased()])
            let refreshes = await tokens.forcedRefreshes
            XCTAssertEqual(refreshes, 1)
        }
    }

    func testForbiddenConflictValidationAndServiceFailures() async throws {
        for (status, error) in [(403, CoreSafetyError.forbidden), (409, .conflict), (422, .rejected),
                                (429, .unavailable), (503, .unavailable)] {
            let tokens = FakeTokens()
            let client = try client(tokens)
            URLProtocolFixture.install(response(status))
            let deletionResult = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
            XCTAssertEqual(deletionResult, .failure(error))
            let reportResult = await createReport(client)
            XCTAssertEqual(reportResult, .failure(error))
            let signOuts = await tokens.signOuts
            let localEnds = await tokens.localEnds
            let refreshes = await tokens.forcedRefreshes
            XCTAssertEqual(signOuts, 0)
            XCTAssertEqual(localEnds, 0)
            XCTAssertEqual(refreshes, 0)
            XCTAssertEqual(URLProtocolFixture.requests.count, 2)
        }
    }

    func testRepeated401AndFailedWipeStayDistinct() async throws {
        for notWiped in [false, true] {
            let tokens = FakeTokens(keepsStoredCopy: notWiped)
            URLProtocolFixture.install(response(401))
            let client = try client(tokens)
            let result = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
            XCTAssertEqual(result, .failure(notWiped ? .signedOutNotWiped : .signedOut))
            XCTAssertEqual(URLProtocolFixture.requests.count, 2)
            let refreshes = await tokens.forcedRefreshes
            let localEnds = await tokens.localEnds
            XCTAssertEqual(refreshes, 1)
            XCTAssertEqual(localEnds, 1)
        }
    }

    func testMalformedAndNonconformingReceiptsFailClosed() async throws {
        let client = try client()
        for body in ["{}", "[]", "not json", deletion.replacingOccurrences(of: "account", with: "workspace"),
                     deletion.replacingOccurrences(of: "deletion", with: "export"),
                     deletion.replacingOccurrences(of: "queued", with: "cancelled"),
                     deletion.replacingOccurrences(of: "\"status\":\"queued\"", with: "\"status\":true"),
                     deletion.replacingOccurrences(of: "\"scope\":\"account\"", with: "\"scope\":\"account\",\"scope\":\"account\""),
                     deletion.replacingOccurrences(of: organisation.uuidString.lowercased(), with: nilID.uuidString)] {
            URLProtocolFixture.install(response(202, body))
            let result = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
            XCTAssertEqual(result, .failure(.protocolViolation))
        }
        for body in ["{}", "[]", report.replacingOccurrences(of: "\"open\"", with: "\"queued\""),
                     report.replacingOccurrences(of: "Spam", with: ""),
                     report.replacingOccurrences(of: "Spam", with: "Different reason"),
                     report.replacingOccurrences(of: membership.uuidString.lowercased(), with: channel.uuidString.lowercased())] {
            URLProtocolFixture.install(response(201, body))
            let result = await createReport(client)
            XCTAssertEqual(result, .failure(.protocolViolation))
        }
        for status in [201, 204] {
            URLProtocolFixture.install(response(status, deletion))
            let result = await client.requestAccountDeletion(reason: nil, idempotencyKey: key)
            XCTAssertEqual(result, .failure(.protocolViolation))
        }
        URLProtocolFixture.install(response(202, report))
        let result = await createReport(client)
        XCTAssertEqual(result, .failure(.protocolViolation))
    }

    func testInvalidInputRejectedBeforeTokensOrNetwork() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(.hold)
        for reason in ["", " \n", String(repeating: "a", count: 501), String(repeating: "e\u{301}", count: 251)] {
            let deletionResult = await client.requestAccountDeletion(reason: reason, idempotencyKey: key)
            XCTAssertEqual(deletionResult, .failure(.invalidInput))
            let reportResult = await createReport(client, reason: reason)
            XCTAssertEqual(reportResult, .failure(.invalidInput))
        }
        let invalidKey = await client.requestAccountDeletion(reason: nil, idempotencyKey: nilID)
        XCTAssertEqual(invalidKey, .failure(.invalidInput))
        let invalidFetch = await client.fetchAccountDeletion(requestId: nilID)
        XCTAssertEqual(invalidFetch, .failure(.invalidInput))
        for (org, member, channel, event, key) in [
            (nilID, membership, self.channel, "$event", self.key),
            (organisation, nilID, self.channel, "$event", self.key),
            (organisation, membership, nilID, "$event", self.key),
            (organisation, membership, self.channel, " \n", self.key),
            (organisation, membership, self.channel, "$event\n", self.key),
            (organisation, membership, self.channel, "$event\u{0}id", self.key),
            (organisation, membership, self.channel, "$event\u{7F}id", self.key),
            (organisation, membership, self.channel, String(repeating: "x", count: 513), self.key),
            (organisation, membership, self.channel, "$event", nilID)
        ] {
            let result = await client.createAbuseReport(organisationId: org, membershipId: member, channelId: channel,
                eventId: event, reason: "Spam", idempotencyKey: key)
            XCTAssertEqual(result, .failure(.invalidInput))
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
    }

    func testReasonBoundaryAndAllDeletionStates() async throws {
        let client = try client()
        for status in ["queued", "running", "retention_pending", "completed", "failed"] {
            URLProtocolFixture.install(response(202, deletion.replacingOccurrences(of: "queued", with: status)))
            let result = await client.requestAccountDeletion(reason: String(repeating: "é", count: 500), idempotencyKey: key)
            guard case let .success(receipt) = result else { return XCTFail("\(result)") }
            XCTAssertEqual(receipt.status.rawValue, status)
        }
    }
}
