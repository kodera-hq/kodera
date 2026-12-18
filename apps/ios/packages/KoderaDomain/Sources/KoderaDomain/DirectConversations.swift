import Foundation

public enum DirectConversationError: Error, Equatable, Sendable {
    case emptyOrTooManyPeople
    case invalidUserId
    case invalidRoomId
}

/// Summary of one joined direct conversation (`m.direct` account data).
public struct DirectSummary: Equatable, Hashable, Identifiable, Sendable {
    public let roomId: String
    /// The other people in the conversation, by Matrix user ID, sorted.
    public let userIds: [String]
    /// Display names as the room knows them, else their localparts/IDs, joined.
    public let name: String
    public let unread: Int
    /// Optional avatar MXC URI for a one-to-one peer.
    public let avatarMxc: String?
    /// Latest ordinary-room message excerpt, nil for confidential/quarantined rooms.
    public let lastMessageExcerpt: String?
    /// Latest message timestamp in epoch milliseconds, if known.
    public let lastMessageTimestampMs: Int64?
    /// True when encryption or confidential markers were observed on the room.
    public let isConfidential: Bool

    public var id: String { roomId }

    public init(
        roomId: String,
        userIds: [String],
        name: String,
        unread: Int = 0,
        avatarMxc: String? = nil,
        lastMessageExcerpt: String? = nil,
        lastMessageTimestampMs: Int64? = nil,
        isConfidential: Bool = false
    ) {
        self.roomId = roomId
        self.userIds = userIds
        self.name = name
        self.unread = max(0, unread)
        self.avatarMxc = avatarMxc
        self.lastMessageExcerpt = isConfidential ? nil : lastMessageExcerpt
        self.lastMessageTimestampMs = lastMessageTimestampMs
        self.isConfidential = isConfidential
    }
}

/// Pending direct-message invitation (`rooms.invite` with `is_direct == true`).
public struct PendingDirectInvite: Equatable, Hashable, Identifiable, Sendable {
    public let roomId: String
    public let inviterUserId: String
    public let inviterDisplayName: String
    public let roomName: String?
    public let isDirect: Bool

    public var id: String { roomId }

    public init(
        roomId: String,
        inviterUserId: String,
        inviterDisplayName: String,
        roomName: String? = nil,
        isDirect: Bool = true
    ) {
        self.roomId = roomId
        self.inviterUserId = inviterUserId
        self.inviterDisplayName = inviterDisplayName
        self.roomName = roomName
        self.isDirect = isDirect
    }
}

/// Pure `m.direct` account-data helpers matching `apps/web/src/features/espace/matrix/directs.ts`.
public enum DirectConversations {
    /// At most this many other people in a group direct conversation started here.
    public static let maxDirectPeople = 8

    /// Service accounts excluded from member search and direct messaging.
    private static let serviceLocalparts: Set<String> = ["kodera-agent", "room-access"]

    /// Whether `value` is a valid Matrix room ID (classic `!opaque:server` or MSC4291 `!opaque`).
    public static func isMatrixRoomId(_ value: String) -> Bool {
        (try? MatrixRoomId(value)) != nil
    }

    /// Whether `value` is a valid Matrix user ID (`@localpart:server`).
    public static func isMatrixUserId(_ value: String) -> Bool {
        (try? MatrixUserId(value)) != nil
    }

    /// Whether `userId` belongs to a Kodera internal service user (`@kodera-agent:...`, `@room-access:...`).
    public static func isServiceUserId(_ userId: String) -> Bool {
        guard let parsed = try? MatrixUserId(userId) else { return false }
        return serviceLocalparts.contains(parsed.localpart)
    }

    /// Filters an `m.direct` dictionary to valid Matrix user IDs and valid Matrix room IDs, deduplicated.
    public static func sanitizeDirectMap(_ raw: [String: [String]]) -> [String: [String]] {
        var result: [String: [String]] = [:]
        for (userId, rooms) in raw {
            guard isMatrixUserId(userId) else { continue }
            var seen: Set<String> = []
            var valid: [String] = []
            for roomId in rooms where isMatrixRoomId(roomId) {
                if seen.insert(roomId).inserted {
                    valid.append(roomId)
                }
            }
            if !valid.isEmpty {
                result[userId] = valid
            }
        }
        return result
    }

    /// Maps each listed room ID to the sorted unique list of user IDs it is listed under.
    public static func directRooms(from map: [String: [String]]) -> [String: [String]] {
        var rooms: [String: Set<String>] = [:]
        for (userId, roomIds) in sanitizeDirectMap(map) {
            for roomId in roomIds {
                rooms[roomId, default: []].insert(userId)
            }
        }
        return rooms.mapValues { $0.sorted() }
    }

    /// Normalizes and validates the peers for a new direct conversation: 1..8 valid user IDs,
    /// excluding `ownUserId`, deduplicated and sorted.
    public static func directPeople(_ userIds: [String], ownUserId: String) throws -> [String] {
        let trimmedMe = ownUserId.trimmingCharacters(in: .whitespacesAndNewlines)
        var seen: Set<String> = []
        var people: [String] = []
        for raw in userIds {
            let candidate = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard candidate != trimmedMe, !candidate.isEmpty else { continue }
            if seen.insert(candidate).inserted {
                people.append(candidate)
            }
        }
        guard !people.isEmpty, people.count <= maxDirectPeople else {
            throw DirectConversationError.emptyOrTooManyPeople
        }
        for person in people {
            guard isMatrixUserId(person) else {
                throw DirectConversationError.invalidUserId
            }
        }
        return people.sorted()
    }

    /// Returns a joined room already held with exactly `people` (sorted), if any.
    public static func existingDirect(
        rooms: [String: [String]],
        people: [String],
        isJoined: (String) -> Bool
    ) -> String? {
        let wanted = people.sorted()
        for roomId in rooms.keys.sorted() {
            guard isJoined(roomId), let listed = rooms[roomId], listed.sorted() == wanted else { continue }
            return roomId
        }
        return nil
    }

    /// Returns the sanitized `m.direct` map with `roomId` listed under each valid user ID in `people`.
    public static func withDirect(
        _ map: [String: [String]],
        roomId: String,
        people: [String]
    ) -> [String: [String]] {
        var next = sanitizeDirectMap(map)
        guard isMatrixRoomId(roomId) else { return next }
        for userId in people where isMatrixUserId(userId) {
            var list = next[userId] ?? []
            if !list.contains(roomId) {
                list.append(roomId)
            }
            next[userId] = list
        }
        return next
    }

    /// Returns the sanitized `m.direct` map with `roomId` removed from every user entry,
    /// dropping any user key whose room list becomes empty.
    public static func withoutDirect(
        _ map: [String: [String]],
        roomId: String
    ) -> [String: [String]] {
        var next: [String: [String]] = [:]
        for (userId, rooms) in sanitizeDirectMap(map) {
            let filtered = rooms.filter { $0 != roomId }
            if !filtered.isEmpty {
                next[userId] = filtered
            }
        }
        return next
    }
}
