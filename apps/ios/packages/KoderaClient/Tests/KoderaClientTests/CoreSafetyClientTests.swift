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

    // MARK: Blocked members

    private var blocksURL: String {
        "https://core.test/api/v1/organisations/\(organisation.uuidString.lowercased())/workspace/blocks"
    }
    private func block(id: UUID? = nil, member: UUID? = nil, user: String = "\"@alice:atelier.kodera.io\"",
                       createdAt: String = "2026-01-01T12:00:00Z") -> String {
        """
        {"id":"\((id ?? key).uuidString.lowercased())","membershipId":"\((member ?? membership).uuidString.lowercased())",\
        "matrixUserId":\(user),"createdAt":"\(createdAt)"}
        """
    }
    private func page(_ items: [String], hasMore: String = "false", cursor: String = "null") -> String {
        "{\"data\":[\(items.joined(separator: ","))],\"has_more\":\(hasMore),\"next_cursor\":\(cursor)}"
    }

    func testListBlockedMembersExactRequestAndPagination() async throws {
        let client = try client()
        URLProtocolFixture.install(response(200, page([
            block(), block(id: channel, member: organisation, user: "null", createdAt: "2026-01-02T12:00:00.250+01:00")
        ], hasMore: "true", cursor: "\"next:page_2\"")))
        let first = await client.listBlockedMembers(organisationId: organisation)
        guard case let .success(result) = first else { return XCTFail("\(first)") }
        XCTAssertEqual(result.items.map(\.id), [key, channel])
        XCTAssertEqual(result.items.map(\.membershipId), [membership, organisation])
        XCTAssertEqual(result.items.map(\.matrixUserId), ["@alice:atelier.kodera.io", nil])
        XCTAssertEqual(result.items[0].createdAt, Date(timeIntervalSince1970: 1_767_268_800))
        XCTAssertEqual(result.items[1].createdAt.timeIntervalSince1970, 1_767_351_600.25, accuracy: 0.001)
        XCTAssertTrue(result.hasMore)
        XCTAssertEqual(result.nextCursor, "next:page_2")
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertEqual(request.url?.absoluteString, blocksURL + "?limit=50")
        XCTAssertNil(request.value(forHTTPHeaderField: "Idempotency-Key"))

        URLProtocolFixture.install(response(200, page([])))
        let last = await client.listBlockedMembers(organisationId: organisation, cursor: "next_page-2", limit: 200)
        XCTAssertEqual(last, .success(BlockedMembersPage(items: [], hasMore: false, nextCursor: nil)))
        let components = try XCTUnwrap(URLProtocolFixture.requests.first?.url.flatMap {
            URLComponents(url: $0, resolvingAgainstBaseURL: false)
        })
        XCTAssertEqual(Set(components.queryItems ?? []), [URLQueryItem(name: "limit", value: "200"),
                                                          URLQueryItem(name: "cursor", value: "next_page-2")])
    }

    func testBlockMemberExactRequestForNewAndExistingBlocks() async throws {
        let client = try client()
        for (status, user, expected) in [(201, "\"@alice:atelier.kodera.io\"", "@alice:atelier.kodera.io" as String?),
                                         (200, "null", nil)] {
            URLProtocolFixture.install(response(status, block(user: user)))
            let result = await client.blockMember(organisationId: organisation, membershipId: membership,
                                                  idempotencyKey: key)
            guard case let .success(record) = result else { return XCTFail("\(result)") }
            XCTAssertEqual(record.membershipId, membership)
            XCTAssertEqual(record.matrixUserId, expected)
            let request = try XCTUnwrap(URLProtocolFixture.requests.first)
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, blocksURL)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Idempotency-Key"), key.uuidString.lowercased())
            XCTAssertEqual(try json(request), ["membershipId": membership.uuidString.lowercased()])
        }
    }

    func testUnblockMemberExactRequestAndEmptyReply() async throws {
        let client = try client()
        URLProtocolFixture.install(response(204))
        let result = await client.unblockMember(organisationId: organisation, membershipId: membership)
        guard case .success = result else { return XCTFail("\(result)") }
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
        XCTAssertEqual(request.httpMethod, "DELETE")
        XCTAssertEqual(request.url?.absoluteString, blocksURL + "/" + membership.uuidString.lowercased())
        XCTAssertNil(request.value(forHTTPHeaderField: "Idempotency-Key"))
        XCTAssertNil(request.httpBody)
        XCTAssertNil(request.httpBodyStream)
        // Only an empty 204 confirms that the member is no longer blocked.
        for (status, body) in [(200, ""), (201, ""), (202, ""), (200, block())] {
            URLProtocolFixture.install(response(status, body))
            let refused = await client.unblockMember(organisationId: organisation, membershipId: membership)
            guard case .failure(.protocolViolation) = refused else { return XCTFail("HTTP \(status): \(refused)") }
        }
    }

    func testBlockedMemberProtocolViolationsFailClosed() async throws {
        let client = try client()
        let hexMember = UUID(uuidString: "00000000-0000-7000-8000-0000000000cd")!
        let hexID = hexMember.uuidString.lowercased()
        let valid = block(member: hexMember)
        let invalidRecords = [
            "{}", "[]", "null",
            valid.replacingOccurrences(of: hexID, with: hexID.uppercased()),
            valid.replacingOccurrences(of: hexID, with: "not-a-uuid"),
            valid.replacingOccurrences(of: hexID, with: nilID.uuidString),
            valid.replacingOccurrences(of: key.uuidString.lowercased(), with: nilID.uuidString),
            valid.replacingOccurrences(of: "\"id\"", with: "\"identifier\""),
            valid.replacingOccurrences(of: "\"createdAt\"", with: "\"created\""),
            valid.replacingOccurrences(of: "\"matrixUserId\":\"@alice:atelier.kodera.io\",", with: ""),
            valid.replacingOccurrences(of: "\"matrixUserId\"", with: "\"userId\""),
            valid.replacingOccurrences(of: "\"createdAt\"", with: "\"displayName\":\"Alice\",\"createdAt\""),
            block(member: hexMember, user: "\"alice\""),
            block(member: hexMember, user: "\"\""),
            block(member: hexMember, user: "7"),
            block(member: hexMember, createdAt: "yesterday"),
            block(member: hexMember, createdAt: "2026-02-30T12:00:00Z")
        ]
        for record in invalidRecords {
            URLProtocolFixture.install(response(201, record))
            let blocked = await client.blockMember(organisationId: organisation, membershipId: hexMember, idempotencyKey: key)
            XCTAssertEqual(blocked, .failure(.protocolViolation), record)
            URLProtocolFixture.install(response(200, page([record])))
            let listed = await client.listBlockedMembers(organisationId: organisation)
            XCTAssertEqual(listed, .failure(.protocolViolation), record)
        }
        // A record about somebody else, a repeated key, or an unexpected status confirms nothing.
        for (status, body) in [(201, block(member: channel)), (201, "not json"), (202, valid), (204, ""),
                               (201, valid.replacingOccurrences(of: "\"createdAt\"", with: "\"id\":\"\(hexID)\",\"createdAt\""))] {
            URLProtocolFixture.install(response(status, body))
            let blocked = await client.blockMember(organisationId: organisation, membershipId: hexMember, idempotencyKey: key)
            XCTAssertEqual(blocked, .failure(.protocolViolation), "HTTP \(status): \(body)")
        }
        for body in ["{}", "[]", "not json", "{\"data\":[],\"next_cursor\":null}",
                     "{\"data\":{},\"has_more\":false,\"next_cursor\":null}",
                     page([], hasMore: "\"false\""), page([], hasMore: "true"),
                     page([], hasMore: "true", cursor: "\"\""), page([], hasMore: "true", cursor: "\"a b\""),
                     page([], hasMore: "true", cursor: "7"),
                     page([valid, block(id: channel, member: hexMember)])] {
            URLProtocolFixture.install(response(200, body))
            let listed = await client.listBlockedMembers(organisationId: organisation)
            XCTAssertEqual(listed, .failure(.protocolViolation), body)
        }
    }

    func testBlockedMembersPageLongerThanRequestedIsRefused() async throws {
        let client = try client()
        let items = [block(), block(id: channel, member: organisation)]
        URLProtocolFixture.install(response(200, page(items)))
        let refused = await client.listBlockedMembers(organisationId: organisation, limit: 1)
        XCTAssertEqual(refused, .failure(.protocolViolation))
        URLProtocolFixture.install(response(200, page(items)))
        let accepted = await client.listBlockedMembers(organisationId: organisation, limit: 2)
        guard case let .success(result) = accepted else { return XCTFail("\(accepted)") }
        XCTAssertEqual(result.items.map(\.membershipId), [membership, organisation])
    }

    func testBlockedMemberInvalidInputRejectedBeforeTokensOrNetwork() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(.hold)
        for (org, cursor, limit) in [(nilID, nil, 50), (organisation, nil, 0), (organisation, nil, 201),
                                     (organisation, nil, -1), (organisation, "", 50), (organisation, "a b", 50),
                                     (organisation, "a&limit=1", 50),
                                     (organisation, String(repeating: "a", count: 513), 50)] as [(UUID, String?, Int)] {
            let listed = await client.listBlockedMembers(organisationId: org, cursor: cursor, limit: limit)
            XCTAssertEqual(listed, .failure(.invalidInput))
        }
        for (org, member, key) in [(nilID, membership, self.key), (organisation, nilID, self.key),
                                   (organisation, membership, nilID)] {
            let blocked = await client.blockMember(organisationId: org, membershipId: member, idempotencyKey: key)
            XCTAssertEqual(blocked, .failure(.invalidInput))
        }
        for (org, member) in [(nilID, membership), (organisation, nilID)] {
            let unblocked = await client.unblockMember(organisationId: org, membershipId: member)
            guard case .failure(.invalidInput) = unblocked else { return XCTFail("\(unblocked)") }
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
    }

    func testBlockedMemberHTTPErrorsAndAuthRefresh() async throws {
        for (status, expected) in [(400, CoreSafetyError.rejected), (403, .forbidden), (404, .notFound),
                                   (409, .conflict), (422, .rejected), (429, .unavailable), (500, .unavailable),
                                   (503, .unavailable)] {
            let tokens = FakeTokens()
            let client = try client(tokens)
            URLProtocolFixture.install(response(status))
            let listed = await client.listBlockedMembers(organisationId: organisation)
            XCTAssertEqual(listed, .failure(expected), "HTTP \(status)")
            let blocked = await client.blockMember(organisationId: organisation, membershipId: membership, idempotencyKey: key)
            XCTAssertEqual(blocked, .failure(expected), "HTTP \(status)")
            let unblocked = await client.unblockMember(organisationId: organisation, membershipId: membership)
            guard case let .failure(error) = unblocked else { return XCTFail("HTTP \(status)") }
            XCTAssertEqual(error, expected, "HTTP \(status)")
            XCTAssertEqual(URLProtocolFixture.requests.count, 3)
            let refreshes = await tokens.forcedRefreshes
            let localEnds = await tokens.localEnds
            XCTAssertEqual(refreshes, 0)
            XCTAssertEqual(localEnds, 0)
        }

        // One refresh replays the same body under the same key.
        let refreshTokens = FakeTokens()
        let refreshClient = try client(refreshTokens)
        URLProtocolFixture.install(sequence: [response(401), response(201, block())])
        let retried = await refreshClient.blockMember(organisationId: organisation, membershipId: membership, idempotencyKey: key)
        guard case .success = retried else { return XCTFail("\(retried)") }
        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.count, 2)
        XCTAssertEqual(try json(requests[0]), try json(requests[1]))
        XCTAssertEqual(requests.map { $0.value(forHTTPHeaderField: "Idempotency-Key") },
                       [key.uuidString.lowercased(), key.uuidString.lowercased()])
        let refreshes = await refreshTokens.forcedRefreshes
        XCTAssertEqual(refreshes, 1)

        for notWiped in [false, true] {
            let tokens = FakeTokens(keepsStoredCopy: notWiped)
            let client = try client(tokens)
            URLProtocolFixture.install(response(401))
            let listed = await client.listBlockedMembers(organisationId: organisation)
            XCTAssertEqual(listed, .failure(notWiped ? .signedOutNotWiped : .signedOut))
            let localEnds = await tokens.localEnds
            XCTAssertEqual(localEnds, 1)
        }
    }

    // MARK: resolveReportSenders

    func testResolveReportSendersExactRequestDeduplicationAndSubsetResponse() async throws {
        let client = try client()
        let alice = "@alice:atelier.kodera.io"
        let bob = "@bob:atelier.kodera.io"
        let external = "@guest:other.example"
        let body = """
        {"channelId":"\(channel.uuidString.lowercased())","members":{"\(alice)":"\(membership.uuidString.lowercased())"}}
        """
        URLProtocolFixture.install(response(200, body))

        let result = await client.resolveReportSenders(
            organisationId: organisation,
            channelId: channel,
            matrixUserIds: [alice, bob, alice, external, bob]
        )
        XCTAssertEqual(result, .success([alice: membership]))

        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(
            request.url?.absoluteString,
            "https://core.test/api/v1/organisations/\(organisation.uuidString.lowercased())/workspace/reports/resolve-senders"
        )
        XCTAssertNil(request.url?.query)
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertNil(request.value(forHTTPHeaderField: "Idempotency-Key"))
        let sent = try XCTUnwrap(
            JSONSerialization.jsonObject(with: URLProtocolFixture.bodyData(request)) as? [String: Any]
        )
        XCTAssertEqual(Set(sent.keys), ["channelId", "matrixUserIds"])
        XCTAssertEqual(sent["channelId"] as? String, channel.uuidString.lowercased())
        XCTAssertEqual(sent["matrixUserIds"] as? [String], [alice, bob, external])
    }

    func testResolveReportSendersEmptyMembersAndMaxBatchBoundary() async throws {
        let client = try client()
        let fiftyUsers = (1...50).map { "@user\($0):atelier.kodera.io" }
        let emptyBody = """
        {"channelId":"\(channel.uuidString.lowercased())","members":{}}
        """
        URLProtocolFixture.install(response(200, emptyBody))
        let emptyResult = await client.resolveReportSenders(
            organisationId: organisation,
            channelId: channel,
            matrixUserIds: fiftyUsers
        )
        XCTAssertEqual(emptyResult, .success([:]))
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)

        // Minimum 4-char and maximum 255-char valid MXIDs (including port) are accepted.
        let maxMxid = "@" + String(repeating: "a", count: 244) + ":x.io:8448"
        XCTAssertEqual(maxMxid.utf8.count, 255)
        let boundaryBody = """
        {"channelId":"\(channel.uuidString.lowercased())","members":{"@a:b":"\(membership.uuidString.lowercased())","\(maxMxid)":"\(key.uuidString.lowercased())"}}
        """
        URLProtocolFixture.install(response(200, boundaryBody))
        let boundaryResult = await client.resolveReportSenders(
            organisationId: organisation,
            channelId: channel,
            matrixUserIds: ["@a:b", maxMxid]
        )
        XCTAssertEqual(boundaryResult, .success(["@a:b": membership, maxMxid: key]))
    }

    func testResolveReportSendersInvalidInputRejectedBeforeTokensOrNetwork() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(.hold)

        let fiftyOneUsers = (1...51).map { "@user\($0):atelier.kodera.io" }
        let tooLongMxid = "@" + String(repeating: "a", count: 250) + ":x.io"
        XCTAssertEqual(tooLongMxid.utf8.count, 256)

        let invalidInputs: [(UUID, UUID, [String])] = [
            (nilID, channel, ["@alice:atelier.kodera.io"]),
            (organisation, nilID, ["@alice:atelier.kodera.io"]),
            (organisation, channel, []),
            (organisation, channel, fiftyOneUsers),
            (organisation, channel, ["alice:atelier.kodera.io"]),
            (organisation, channel, ["@alice"]),
            (organisation, channel, ["@:atelier.kodera.io"]),
            (organisation, channel, ["@alice:"]),
            (organisation, channel, ["@a:"]),
            (organisation, channel, ["@a b:atelier.kodera.io"]),
            (organisation, channel, ["@alice:atelier.kodera.io\n"]),
            (organisation, channel, ["@alice\u{0}:atelier.kodera.io"]),
            (organisation, channel, ["@alice\u{7F}:atelier.kodera.io"]),
            (organisation, channel, ["@é:atelier.kodera.io"]),
            (organisation, channel, [tooLongMxid]),
            (organisation, channel, ["@alice:atelier.kodera.io", "invalid"])
        ]

        for (org, ch, users) in invalidInputs {
            let result = await client.resolveReportSenders(organisationId: org, channelId: ch, matrixUserIds: users)
            XCTAssertEqual(result, .failure(.invalidInput), "expected invalidInput for \(users.prefix(2))")
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
    }

    func testResolveReportSendersProtocolViolationsFailClosed() async throws {
        let client = try client()
        let alice = "@alice:atelier.kodera.io"
        let unsolicited = "@mallory:atelier.kodera.io"
        let hexChannel = UUID(uuidString: "00000000-0000-7000-8000-0000000000ab")!
        let hexMember = UUID(uuidString: "00000000-0000-7000-8000-0000000000cd")!
        let ch = hexChannel.uuidString.lowercased()
        let mem = hexMember.uuidString.lowercased()

        let invalidBodies = [
            "{}",
            "[]",
            "not json",
            // Channel mismatch / malformed channelId
            #"{"channelId":"\#(organisation.uuidString.lowercased())","members":{}}"#,
            #"{"channelId":"\#(nilID.uuidString.lowercased())","members":{}}"#,
            #"{"channelId":"\#(ch.uppercased())","members":{}}"#,
            // Unsolicited sender key not in request
            #"{"channelId":"\#(ch)","members":{"\#(unsolicited)":"\#(mem)"}}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":"\#(mem)","\#(unsolicited)":"\#(key.uuidString.lowercased())"}}"#,
            // Malformed membership UUID values
            #"{"channelId":"\#(ch)","members":{"\#(alice)":"not-a-uuid"}}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":"\#(nilID.uuidString.lowercased())"}}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":"\#(mem.uppercased())"}}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":null}}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":123}}"#,
            // Extra root key / wrong members type / duplicate keys
            #"{"channelId":"\#(ch)","members":{},"extra":true}"#,
            #"{"channelId":"\#(ch)"}"#,
            #"{"channelId":"\#(ch)","members":[]}"#,
            #"{"channelId":"\#(ch)","members":null}"#,
            #"{"channelId":"\#(ch)","members":{"\#(alice)":"\#(mem)","\#(alice)":"\#(mem)"}}"#
        ]

        for body in invalidBodies {
            URLProtocolFixture.install(response(200, body))
            let result = await client.resolveReportSenders(
                organisationId: organisation,
                channelId: hexChannel,
                matrixUserIds: [alice]
            )
            XCTAssertEqual(result, .failure(.protocolViolation), "expected protocolViolation for body: \(body)")
        }

        let validBody = #"{"channelId":"\#(ch)","members":{"\#(alice)":"\#(mem)"}}"#
        for status in [201, 202, 204] {
            URLProtocolFixture.install(response(status, validBody))
            let result = await client.resolveReportSenders(
                organisationId: organisation,
                channelId: hexChannel,
                matrixUserIds: [alice]
            )
            XCTAssertEqual(result, .failure(.protocolViolation), "expected protocolViolation for HTTP \(status)")
        }

        // Non-ASCII Unicode canonical-equivalent MXID (Kelvin sign U+212A vs ASCII 'K') must fail closed.
        for kelvinBody in [
            #"{"channelId":"\#(ch)","members":{"@\u212A:example.test":"\#(mem)"}}"#,
            "{\"channelId\":\"\(ch)\",\"members\":{\"@\u{212A}:example.test\":\"\(mem)\"}}"
        ] {
            URLProtocolFixture.install(response(200, kelvinBody))
            let result = await client.resolveReportSenders(
                organisationId: organisation,
                channelId: hexChannel,
                matrixUserIds: ["@K:example.test"]
            )
            XCTAssertEqual(result, .failure(.protocolViolation), "expected protocolViolation for canonical-equivalent key")
        }
    }

    func testResolveReportSendersHTTPErrorsAndAuthRefresh() async throws {
        let alice = "@alice:atelier.kodera.io"
        for (status, expected) in [
            (400, CoreSafetyError.rejected),
            (403, .forbidden),
            (404, .notFound),
            (409, .conflict),
            (422, .rejected),
            (429, .unavailable),
            (500, .unavailable),
            (503, .unavailable)
        ] {
            let tokens = FakeTokens()
            let client = try client(tokens)
            URLProtocolFixture.install(response(status))
            let result = await client.resolveReportSenders(
                organisationId: organisation,
                channelId: channel,
                matrixUserIds: [alice]
            )
            XCTAssertEqual(result, .failure(expected), "HTTP \(status)")
            let refreshes = await tokens.forcedRefreshes
            let localEnds = await tokens.localEnds
            XCTAssertEqual(refreshes, 0)
            XCTAssertEqual(localEnds, 0)
            XCTAssertEqual(URLProtocolFixture.requests.count, 1)
        }

        // Single 401 triggers one forced refresh and succeeds without sending Idempotency-Key.
        let refreshTokens = FakeTokens()
        let refreshClient = try client(refreshTokens)
        let okBody = #"{"channelId":"\#(channel.uuidString.lowercased())","members":{"\#(alice)":"\#(membership.uuidString.lowercased())"}}"#
        URLProtocolFixture.install(sequence: [response(401), response(200, okBody)])
        let retried = await refreshClient.resolveReportSenders(
            organisationId: organisation,
            channelId: channel,
            matrixUserIds: [alice]
        )
        XCTAssertEqual(retried, .success([alice: membership]))
        XCTAssertEqual(URLProtocolFixture.requests.count, 2)
        XCTAssertNil(URLProtocolFixture.requests[0].value(forHTTPHeaderField: "Idempotency-Key"))
        XCTAssertNil(URLProtocolFixture.requests[1].value(forHTTPHeaderField: "Idempotency-Key"))
        let refreshes = await refreshTokens.forcedRefreshes
        XCTAssertEqual(refreshes, 1)

        // Repeated 401 ends session cleanly, preserving signedOut vs signedOutNotWiped.
        for notWiped in [false, true] {
            let tokens = FakeTokens(keepsStoredCopy: notWiped)
            let client = try client(tokens)
            URLProtocolFixture.install(response(401))
            let result = await client.resolveReportSenders(
                organisationId: organisation,
                channelId: channel,
                matrixUserIds: [alice]
            )
            XCTAssertEqual(result, .failure(notWiped ? .signedOutNotWiped : .signedOut))
            let localEnds = await tokens.localEnds
            XCTAssertEqual(localEnds, 1)
        }
    }
}
