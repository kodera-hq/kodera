import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import KoderaClient

@MainActor
final class CoreNotificationsClientTests: XCTestCase {
    private let id = "00000000-0000-7000-8000-000000000001"
    private let resource = "00000000-0000-7000-8000-000000000002"
    private let key = "00000000-0000-4000-8000-000000000003"
    private let nilID = "00000000-0000-0000-0000-000000000000"

    private var item: String {
        """
        {"id":"\(id)","kind":"mention","resourceId":"\(resource)","createdAt":"2026-01-01T12:00:00Z","readAt":null}
        """
    }
    private func page(_ items: String, cursor: String? = nil, more: Bool = false) throws -> String {
        let encodedCursor = try String(decoding: JSONEncoder().encode(cursor), as: UTF8.self)
        return "{\"data\":[\(items)],\"next_cursor\":\(encodedCursor),\"has_more\":\(more)}"
    }
    private func client(_ tokens: FakeTokens = FakeTokens()) throws -> CoreNotificationsClient {
        CoreNotificationsClient(requester: try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse,
            tokens: tokens, protocolClass: URLProtocolFixture.self, timeout: 2))
    }
    private func response(_ status: Int, _ body: String = "") -> URLProtocolFixture.Response {
        .body(status: status, headers: ["Content-Type": "application/json"], chunks: [Data(body.utf8)])
    }
    private func assertFailure<Value>(_ result: Result<Value, CoreSafetyError>, _ error: CoreSafetyError,
                                      file: StaticString = #filePath, line: UInt = #line) {
        guard case let .failure(actual) = result else { return XCTFail("Expected \(error)", file: file, line: line) }
        XCTAssertEqual(actual, error, file: file, line: line)
    }

    func testDefaultGetAndOpaquePaginationRoundTrip() async throws {
        let client = try client()
        let cursor = "ImI5NDY3YTMtMGY5Yi03Y2MzIg:1tAbCd:eFgH_iJk-lMn.0~1"
        URLProtocolFixture.install(response(200, try page(item, cursor: cursor, more: true)))
        let first = try await client.listNotifications().get()
        XCTAssertEqual(first.items.count, 1)
        XCTAssertEqual(first.items[0].id, id)
        XCTAssertEqual(first.items[0].resourceId, resource)
        XCTAssertTrue(first.items[0].isUnread)
        XCTAssertEqual(first.items[0].createdAt.timeIntervalSince1970, 1_767_268_800)
        XCTAssertEqual(first.nextCursor, cursor)
        XCTAssertTrue(first.hasMore)
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertEqual(request.url?.absoluteString, "https://core.test/api/v1/notifications?limit=50")
        XCTAssertNil(request.httpBody)
        XCTAssertNil(request.value(forHTTPHeaderField: "Idempotency-Key"))

        URLProtocolFixture.install(response(200, try page("")))
        let last = try await client.listNotifications(cursor: first.nextCursor).get()
        XCTAssertFalse(last.hasMore)
        XCTAssertNil(last.nextCursor)
        XCTAssertTrue(last.items.isEmpty)
        let next = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(next.url?.absoluteString,
            "https://core.test/api/v1/notifications?limit=50&cursor=ImI5NDY3YTMtMGY5Yi03Y2MzIg%3A1tAbCd%3AeFgH_iJk-lMn.0~1")
        let query = try XCTUnwrap(URLComponents(url: XCTUnwrap(next.url), resolvingAgainstBaseURL: false)?.queryItems)
        XCTAssertEqual(query.map(\.name), ["limit", "cursor"])
        XCTAssertEqual(query.last?.value, cursor)
    }

    func testKindsUnknownKindAndOptionalFields() async throws {
        let client = try client()
        let kinds = ["mention", "invitation", "moderation", "document", "reminder", "future-kind"]
        let items = kinds.map { item.replacingOccurrences(of: "\"mention\"", with: "\"\($0)\"") }
        URLProtocolFixture.install(response(200, try page(items.joined(separator: ","))))
        let result = try await client.listNotifications().get()
        XCTAssertEqual(result.items.map(\.kind), [.mention, .invitation, .moderation, .document, .reminder])
        let read = item.replacingOccurrences(of: "\"readAt\":null", with: "\"readAt\":\"2026-01-02T13:00:00.123+01:00\"")
        URLProtocolFixture.install(response(200, "{\"data\":[\(read)],\"has_more\":true}"))
        let withoutCursor = try await client.listNotifications().get()
        XCTAssertTrue(withoutCursor.hasMore)
        XCTAssertNil(withoutCursor.nextCursor)
        XCTAssertFalse(withoutCursor.items[0].isUnread)
        XCTAssertNotNil(withoutCursor.items[0].readAt)
        URLProtocolFixture.install(response(200, try page(item.replacingOccurrences(of: ",\"readAt\":null", with: ""))))
        let withoutReadAt = try await client.listNotifications().get()
        XCTAssertTrue(withoutReadAt.items[0].isUnread)
    }

    func testMalformedEnvelopesFailClosed() async throws {
        let client = try client()
        for body in ["", "not json", "[]", "{}", "{\"data\":[],\"has_more\":1}",
                     "{\"data\":{},\"has_more\":false}", "{\"data\":[],\"has_more\":null}",
                     "{\"data\":[],\"has_more\":false,\"next_cursor\":12}",
                     "{\"data\":[],\"has_more\":false,\"has_more\":true}",
                     "{\"data\":[],\"has_more\":false} trailing",
                     "{\"data\":[null],\"has_more\":false}"] {
            URLProtocolFixture.install(response(200, body))
            assertFailure(await client.listNotifications(), .protocolViolation)
        }
        for cursor in ["", "with space", "line\nfeed", String(repeating: "a", count: 513)] {
            URLProtocolFixture.install(response(200, try page("", cursor: cursor)))
            assertFailure(await client.listNotifications(), .protocolViolation)
        }
    }

    func testMalformedItemsIncludingFutureKindsFailClosed() async throws {
        let client = try client()
        var malformed = [String]()
        for field in ["id", "resourceId"] {
            let original = field == "id" ? id : resource
            for value in ["not-a-uuid", nilID, "00000000-0000-7000-8000-00000000000A"] {
                malformed.append(item.replacingOccurrences(of: original, with: value))
            }
            malformed.append(item.replacingOccurrences(of: "\"\(field)\":\"\(original)\"", with: "\"\(field)\":false"))
            malformed.append(item.replacingOccurrences(of: "\"\(field)\":\"\(original)\",", with: ""))
        }
        for date in ["yesterday", "2026-02-30T12:00:00Z", "2026-01-01", "2026-01-01T99:00:00Z", "2026-01-01T24:00:00Z", "2026-01-01T12:00:00+99:00", "2026-01-01T12:00:00Z extra"] {
            malformed.append(item.replacingOccurrences(of: "2026-01-01T12:00:00Z", with: date))
            malformed.append(item.replacingOccurrences(of: "\"readAt\":null", with: "\"readAt\":\"\(date)\""))
        }
        malformed += [item.replacingOccurrences(of: "\"kind\":\"mention\"", with: "\"kind\":false"),
                      item.replacingOccurrences(of: "\"kind\":\"mention\"", with: "\"kind\":\"\""),
                      item.replacingOccurrences(of: "\"kind\":\"mention\",", with: ""),
                      item.replacingOccurrences(of: "\"createdAt\":\"2026-01-01T12:00:00Z\"", with: "\"createdAt\":null"),
                      item.replacingOccurrences(of: "\"readAt\":null", with: "\"readAt\":12"),
                      item.replacingOccurrences(of: "\"readAt\":null", with: "\"readAt\":null,\"readAt\":null")]
        for body in malformed {
            for raw in [body, body.replacingOccurrences(of: "\"mention\"", with: "\"future-kind\"")] {
                URLProtocolFixture.install(response(200, try page(raw)))
                assertFailure(await client.listNotifications(), .protocolViolation)
            }
        }
    }

    func testInvalidInputRejectedBeforeTokensOrNetwork() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(.hold)
        for cursor in ["", " ", "a b", "a\n", "a\u{0}", "a\u{7F}", "a\u{00A0}b", "opaque:+/=?&#%é", String(repeating: "a", count: 513)] {
            assertFailure(await client.listNotifications(cursor: cursor), .invalidInput)
        }
        for limit in [Int.min, -1, 0, 201, Int.max] {
            assertFailure(await client.listNotifications(limit: limit), .invalidInput)
        }
        for ids in [[], [id, id], [nilID], ["bad"], ["00000000-0000-7000-8000-00000000000A"],
                    (0...200).map { String(format: "00000000-0000-7000-8000-%012d", $0 + 1) }] {
            assertFailure(await client.markNotificationsRead(ids: ids, idempotencyKey: key), .invalidInput)
        }
        for badKey in [nilID, "", "bad", "00000000-0000-4000-8000-00000000000A"] {
            assertFailure(await client.markNotificationsRead(ids: [id], idempotencyKey: badKey), .invalidInput)
        }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
    }

    func testInputBoundaries() async throws {
        let client = try client()
        for limit in [1, 200] {
            URLProtocolFixture.install(response(200, try page("")))
            _ = try await client.listNotifications(cursor: String(repeating: "a", count: 512), limit: limit).get()
            XCTAssertEqual(URLProtocolFixture.requests.count, 1)
        }
        URLProtocolFixture.install(response(204))
        let ids = (1...200).map { String(format: "00000000-0000-7000-8000-%012d", $0) }
        try await client.markNotificationsRead(ids: ids, idempotencyKey: key).get()
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
    }

    func testExactPostAndEmptyOrValidReplayBodies() async throws {
        let client = try client()
        for (status, body) in [(204, ""), (200, ""), (200, "{}"), (200, "{\"ids\":[]}")] {
            URLProtocolFixture.install(response(status, body))
            try await client.markNotificationsRead(ids: [id, resource], idempotencyKey: key).get()
            let request = try XCTUnwrap(URLProtocolFixture.requests.first)
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, "https://core.test/api/v1/notifications/read")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Idempotency-Key"), key)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
            XCTAssertEqual(String(decoding: try URLProtocolFixture.bodyData(request), as: UTF8.self),
                           "{\"ids\":[\"\(id)\",\"\(resource)\"]}")
        }
        for body in ["not json", "{\"a\":1,\"a\":2}"] {
            URLProtocolFixture.install(response(200, body))
            assertFailure(await client.markNotificationsRead(ids: [id], idempotencyKey: key), .protocolViolation)
        }
        URLProtocolFixture.install(response(204, "{}"))
        assertFailure(await client.markNotificationsRead(ids: [id], idempotencyKey: key), .protocolViolation)
    }

    func test401RefreshesOnceWithIdenticalBodyAndKey() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(sequence: [response(401), response(204)])
        try await client.markNotificationsRead(ids: [id, resource], idempotencyKey: key).get()
        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.count, 2)
        XCTAssertEqual(try URLProtocolFixture.bodyData(requests[0]), try URLProtocolFixture.bodyData(requests[1]))
        XCTAssertEqual(requests.map { $0.value(forHTTPHeaderField: "Idempotency-Key") }, [key, key])
        XCTAssertEqual(requests[0].url, requests[1].url)
        let refreshes = await tokens.forcedRefreshes
        XCTAssertEqual(refreshes, 1)
    }

    func testGetRefreshPreservesQuery() async throws {
        let tokens = FakeTokens()
        let client = try client(tokens)
        URLProtocolFixture.install(sequence: [response(401), response(200, try page(""))])
        _ = try await client.listNotifications(cursor: "opaque:1tAbCd:eFgH_iJk-lMn").get()
        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.count, 2)
        XCTAssertEqual(requests[0].url, requests[1].url)
        let refreshes = await tokens.forcedRefreshes
        XCTAssertEqual(refreshes, 1)
    }

    func testHTTPRefusalMappings() async throws {
        for (status, error) in [(400, CoreSafetyError.rejected), (422, .rejected), (403, .forbidden),
                                (404, .notFound), (409, .conflict), (429, .unavailable),
                                (500, .unavailable), (503, .unavailable), (599, .unavailable), (201, .protocolViolation)] {
            let tokens = FakeTokens()
            let client = try client(tokens)
            URLProtocolFixture.install(response(status))
            assertFailure(await client.listNotifications(), error)
            assertFailure(await client.markNotificationsRead(ids: [id], idempotencyKey: key), error)
            let refreshes = await tokens.forcedRefreshes
            let localEnds = await tokens.localEnds
            XCTAssertEqual(refreshes, 0)
            XCTAssertEqual(localEnds, 0)
        }
    }

    func testRepeated401EndsOnlyOnceAndPreservesWipeFailure() async throws {
        for notWiped in [false, true] {
            for mutation in [false, true] {
                let tokens = FakeTokens(keepsStoredCopy: notWiped)
                let client = try client(tokens)
                URLProtocolFixture.install(response(401))
                let error: CoreSafetyError = notWiped ? .signedOutNotWiped : .signedOut
                if mutation {
                    assertFailure(await client.markNotificationsRead(ids: [id], idempotencyKey: key), error)
                } else {
                    assertFailure(await client.listNotifications(), error)
                }
                XCTAssertEqual(URLProtocolFixture.requests.count, 2)
                let refreshes = await tokens.forcedRefreshes
                let localEnds = await tokens.localEnds
                XCTAssertEqual(refreshes, 1)
                XCTAssertEqual(localEnds, 1)
            }
        }
    }
}
