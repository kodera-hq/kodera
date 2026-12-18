import Foundation
import KoderaDomainCore

/// Validated strict `DEC-3` opaque APNs payload.
/// Never carries message plaintext, sender names, room titles, or room aliases.
public struct Dec3ApnsPayload: Equatable, Sendable {
    public let eventId: String?
    public let roomId: String?
    public let badge: Int?
    public let isBackgroundWakeup: Bool

    public init(eventId: String?, roomId: String?, badge: Int?, isBackgroundWakeup: Bool = false) {
        self.eventId = eventId
        self.roomId = roomId
        self.badge = badge
        self.isBackgroundWakeup = isBackgroundWakeup
    }
}

/// Strict fail-closed `DEC-3` parser for APNs `userInfo` dictionaries.
///
/// Extracts only opaque `event_id`, `room_id`, and `aps.badge`, enforces a `16 KiB` serialized cap,
/// and refuses any unexpected or cleartext fields (`sender`, `sender_display_name`, `room_name`,
/// `room_alias`, `content`, `body`, `title`, `subtitle`, `message`, `text`, `tweaks`).
public enum Dec3ApnsPayloadParser {
    public static let maxPayloadBytes = 16 * 1024
    public static let maxEventIdLength = 255
    public static let maxRoomIdLength = 255
    public static let maxBadgeCount = 1_000_000

    public static let routingRoomIdKey = "kodera_room_id"
    public static let routingEventIdKey = "kodera_event_id"
    public static let routingOrganisationIdKey = "kodera_organisation_id"
    public static let routingCanonicalIssuerKey = "kodera_canonical_issuer"
    public static let routingChannelIdKey = "kodera_channel_id"
    public static let routingIsDirectKey = "kodera_is_direct"

    private static let allowedTopLevelKeys: Set<String> = ["aps", "event_id", "room_id"]
    private static let allowedApsKeys: Set<String> = [
        "alert", "badge", "sound", "mutable-content", "content-available",
        "interruption-level", "thread-id", "relevance-score",
    ]
    private static let allowedAlertKeys: Set<String> = ["loc-key", "loc-args"]
    public static let forbiddenCleartextKeys: Set<String> = [
        "sender", "sender_display_name", "room_name", "room_alias",
        "content", "body", "title", "subtitle", "message", "text", "tweaks",
    ]

    public static func validEventId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard bytes.count >= 2, bytes.count <= maxEventIdLength, bytes[0] == UInt8(ascii: "$") else {
            return false
        }
        return bytes.dropFirst().allSatisfy { byte in
            (0x30...0x39).contains(byte)
                || (0x41...0x5A).contains(byte)
                || (0x61...0x7A).contains(byte)
                || byte == UInt8(ascii: "_")
                || byte == UInt8(ascii: "-")
                || byte == UInt8(ascii: ".")
                || byte == UInt8(ascii: "~")
                || byte == UInt8(ascii: ":")
                || byte == UInt8(ascii: "+")
                || byte == UInt8(ascii: "/")
                || byte == UInt8(ascii: "=")
        }
    }

    public static func validRoomId(_ value: String) -> Bool {
        TrustPolicy.isValidMatrixRoomId(value)
    }

    public static func parse(userInfo: [AnyHashable: Any]) -> Dec3ApnsPayload? {
        var stringDict: [String: Any] = [:]
        stringDict.reserveCapacity(userInfo.count)
        for (rawKey, value) in userInfo {
            guard let key = rawKey as? String else { return nil }
            if forbiddenCleartextKeys.contains(key.lowercased()) || !allowedTopLevelKeys.contains(key) {
                return nil
            }
            stringDict[key] = value
        }
        guard JSONSerialization.isValidJSONObject(stringDict),
              let serialized = try? JSONSerialization.data(withJSONObject: stringDict, options: []),
              serialized.count <= maxPayloadBytes else {
            return nil
        }

        var badge: Int?
        var isBackground = false
        if let rawAps = stringDict["aps"] {
            guard let aps = rawAps as? [String: Any] else { return nil }
            for (apsKey, apsVal) in aps {
                if forbiddenCleartextKeys.contains(apsKey.lowercased()) || !allowedApsKeys.contains(apsKey) {
                    return nil
                }
                if apsKey == "alert" {
                    // Only structured loc-key alerts are admitted; plain string alerts or body/title/subtitle fail closed.
                    guard let alertDict = apsVal as? [String: Any] else { return nil }
                    for (alertKey, alertVal) in alertDict {
                        if forbiddenCleartextKeys.contains(alertKey.lowercased()) || !allowedAlertKeys.contains(alertKey) {
                            return nil
                        }
                        if alertKey == "loc-key" {
                            guard let locKey = alertVal as? String,
                                  locKey == NotificationRenderCopy.genericMessageKey
                                  || locKey == NotificationRenderCopy.confidentialMessageKey else {
                                return nil
                            }
                        } else if alertKey == "loc-args" {
                            guard let args = alertVal as? [String], args.isEmpty else { return nil }
                        }
                    }
                } else if apsKey == "badge" {
                    guard let parsed = strictNonNegativeInt(apsVal), parsed <= maxBadgeCount else { return nil }
                    badge = parsed
                } else if apsKey == "content-available" {
                    guard let flag = strictNonNegativeInt(apsVal), flag == 0 || flag == 1 else { return nil }
                    isBackground = (flag == 1)
                }
            }
        }

        let eventId: String?
        if let rawEvent = stringDict["event_id"] {
            guard let str = rawEvent as? String, validEventId(str) else { return nil }
            eventId = str
        } else {
            eventId = nil
        }

        let roomId: String?
        if let rawRoom = stringDict["room_id"] {
            guard let str = rawRoom as? String, validRoomId(str) else { return nil }
            roomId = str
        } else {
            roomId = nil
        }

        return Dec3ApnsPayload(
            eventId: eventId,
            roomId: roomId,
            badge: badge,
            isBackgroundWakeup: isBackground && eventId == nil
        )
    }

    public static func sanitizeRoutingUserInfo(
        roomId: String?,
        eventId: String?,
        organisationId: String?,
        canonicalIssuer: String?,
        channelId: String? = nil,
        isDirect: Bool? = nil,
        loopback: LoopbackPolicy = .refuse
    ) -> [String: String] {
        var out: [String: String] = [:]
        if let roomId, validRoomId(roomId) {
            out[routingRoomIdKey] = roomId
        }
        if let eventId, validEventId(eventId) {
            out[routingEventIdKey] = eventId
        }
        if let organisationId, TrustPolicy.canonicalNonNilUUID(organisationId) {
            out[routingOrganisationIdKey] = organisationId.lowercased()
        }
        if let canonicalIssuer, NotificationRoomHint.validCanonicalIssuer(canonicalIssuer, loopback: loopback) {
            out[routingCanonicalIssuerKey] = canonicalIssuer
        }
        if let channelId, TrustPolicy.canonicalNonNilUUID(channelId) {
            out[routingChannelIdKey] = channelId.lowercased()
        }
        if let isDirect {
            out[routingIsDirectKey] = isDirect ? "1" : "0"
        }
        return out
    }

    private static func strictNonNegativeInt(_ raw: Any) -> Int? {
        guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else {
            return nil
        }
        let d = number.doubleValue
        guard d.isFinite, d >= 0, d == floor(d), d <= Double(maxBadgeCount) else { return nil }
        return Int(d)
    }
}
