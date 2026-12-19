import Foundation
import KoderaDomain

public enum CoreNotificationKind: String, Equatable, Sendable {
    case mention, invitation, moderation, document, reminder
}

public struct CoreNotificationItem: Equatable, Sendable, Identifiable {
    public let id: String
    public let kind: CoreNotificationKind
    public let resourceId: String
    public let createdAt: Date
    public let readAt: Date?
    public var isUnread: Bool { readAt == nil }
}

public struct CoreNotificationPage: Equatable, Sendable {
    public let items: [CoreNotificationItem]
    public let nextCursor: String?
    public let hasMore: Bool
}

/// Uses the session's requester for origin fencing, bounded replies and one token refresh.
public struct CoreNotificationsClient: Sendable {
    private let requester: CoreRequester

    public init(requester: CoreRequester) { self.requester = requester }

    public func listNotifications(cursor: String? = nil, limit: Int = 50) async
        -> Result<CoreNotificationPage, CoreSafetyError> {
        guard (1...200).contains(limit), cursor.map(Self.validCursor) ?? true else {
            return .failure(.invalidInput)
        }
        var query = [("limit", String(limit))]
        if let cursor { query.append(("cursor", cursor)) }
        return Self.body(await requester.get(path: "/api/v1/notifications", query: query), statuses: [200])
            .flatMap(Self.page)
    }

    public func markNotificationsRead(ids: [String], idempotencyKey: String) async
        -> Result<Void, CoreSafetyError> {
        guard (1...200).contains(ids.count), ids.allSatisfy(TrustPolicy.canonicalNonNilUUID),
              Set(ids.map { $0.lowercased() }).count == ids.count,
              TrustPolicy.canonicalNonNilUUID(idempotencyKey),
              let body = try? JSONEncoder().encode(["ids": ids]) else { return .failure(.invalidInput) }
        // Encode once: both attempts use exactly the same bytes and key.
        let reply = await requester.post(path: "/api/v1/notifications/read", jsonBody: body,
                                         idempotencyKey: idempotencyKey)
        return Self.statusBody(reply, statuses: [200, 204]).flatMap { status, data in
            if status == 204 {
                return data.isEmpty ? .success(()) : .failure(.protocolViolation)
            }
            guard data.isEmpty || (try? StrictJSON.parse(data)) != nil else {
                return .failure(.protocolViolation)
            }
            return .success(())
        }
    }

    static func validCursor(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (1...512).contains(bytes.count) else { return false }
        return bytes.allSatisfy { byte in
            (65...90).contains(byte) || (97...122).contains(byte) || (48...57).contains(byte)
                || byte == 45 || byte == 46 || byte == 95 || byte == 126 || byte == 58
        }
    }

    private static func page(_ data: Data) -> Result<CoreNotificationPage, CoreSafetyError> {
        guard let object = try? StrictJSON.parse(data).object,
              let values = object["data"]?.array,
              case let .boolean(hasMore) = object["has_more"] else { return .failure(.protocolViolation) }
        let nextCursor: String?
        switch object["next_cursor"] {
        case nil, .null: nextCursor = nil
        case let .string(value) where validCursor(value): nextCursor = value
        default: return .failure(.protocolViolation)
        }
        var items: [CoreNotificationItem] = []
        for value in values {
            guard let item = value.object,
                  let id = item["id"]?.string, TrustPolicy.canonicalNonNilUUID(id),
                  let resourceId = item["resourceId"]?.string, TrustPolicy.canonicalNonNilUUID(resourceId),
                  let rawKind = item["kind"]?.string, !rawKind.isEmpty,
                  let createdAt = date(item["createdAt"]) else { return .failure(.protocolViolation) }
            let readAt: Date?
            switch item["readAt"] {
            case nil, .null: readAt = nil
            default:
                guard let parsed = date(item["readAt"]) else { return .failure(.protocolViolation) }
                readAt = parsed
            }
            // Validate the entire item before skipping a future kind, as with the web feed.
            guard let kind = CoreNotificationKind(rawValue: rawKind) else { continue }
            items.append(CoreNotificationItem(id: id.lowercased(), kind: kind, resourceId: resourceId.lowercased(),
                                              createdAt: createdAt, readAt: readAt))
        }
        return .success(CoreNotificationPage(items: items, nextCursor: nextCursor, hasMore: hasMore))
    }

    private static func date(_ value: StrictJSONValue?) -> Date? {
        guard let text = value?.string,
              text.range(of: #"\A[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})\z"#,
                         options: .regularExpression) != nil else { return nil }
        // Foundation can normalize impossible calendar dates or offsets; validate bounds before parsing.
        let fields = text.prefix(10).split(separator: "-").compactMap { Int($0) }
        guard fields.count == 3, (1...12).contains(fields[1]) else { return nil }
        let year = fields[0]
        let leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        let days = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
        guard (1...days[fields[1] - 1]).contains(fields[2]) else { return nil }
        let timeStart = text.index(text.startIndex, offsetBy: 11)
        let timeEnd = text.index(timeStart, offsetBy: 8)
        let clock = text[timeStart..<timeEnd].split(separator: ":").compactMap { Int($0) }
        guard clock.count == 3, (0...23).contains(clock[0]), (0...59).contains(clock[1]), (0...59).contains(clock[2]) else {
            return nil
        }
        if !text.hasSuffix("Z") {
            let tz = text.suffix(5).split(separator: ":").compactMap { Int($0) }
            guard tz.count == 2, (0...23).contains(tz[0]), (0...59).contains(tz[1]) else { return nil }
        }
        let format = ISO8601DateFormatter()
        format.formatOptions = text.contains(".") ? [.withInternetDateTime, .withFractionalSeconds] : [.withInternetDateTime]
        return format.date(from: text)
    }

    private static func body(_ reply: CoreReply, statuses: Set<Int>) -> Result<Data, CoreSafetyError> {
        statusBody(reply, statuses: statuses).map(\.1)
    }

    private static func statusBody(_ reply: CoreReply, statuses: Set<Int>) -> Result<(Int, Data), CoreSafetyError> {
        switch reply {
        case let .answered(status, body):
            if statuses.contains(status) { return .success((status, body)) }
            switch status {
            case 400, 422: return .failure(.rejected)
            case 403: return .failure(.forbidden)
            case 404: return .failure(.notFound)
            case 409: return .failure(.conflict)
            case 429, 500...599: return .failure(.unavailable)
            default: return .failure(.protocolViolation)
            }
        case .forbidden: return .failure(.forbidden)
        case .signedOut: return .failure(.signedOut)
        case .signedOutNotWiped: return .failure(.signedOutNotWiped)
        case .identityUnavailable: return .failure(.identityUnavailable)
        case let .transport(reason): return .failure(.transport(reason))
        case .redirected, .tooLarge, .pathRefused: return .failure(.protocolViolation)
        }
    }
}
