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
/// Validates the exact two provider APNs shapes (`providers.py:132-144`):
/// 1. Background wakeup: `{"aps": {"content-available": 1}}` (no `event_id`, no `room_id`, no `alert`, no `badge`).
/// 2. Alert push: `{"aps": {"mutable-content": 1, "alert": {"loc-key": "push.new_message"|"push.new_confidential_message", ...}, "sound": "default"?, "badge": N?}, "event_id": "$...", "room_id": "!..."?}`.
///
/// Enforces a `16 KiB` serialized cap and refuses missing `aps`, empty alerts, unchecked `sound` /
/// `thread-id`, mixed alert+background, or any cleartext fields (`sender`, `sender_display_name`,
/// `room_name`, `room_alias`, `content`, `body`, `title`, `subtitle`, `message`, `text`, `tweaks`).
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
    private static let allowedAlertApsKeys: Set<String> = ["mutable-content", "alert", "sound", "badge"]
    private static let allowedAlertDictKeys: Set<String> = ["loc-key", "loc-args"]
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

        // `aps` is mandatory on every APNs payload.
        guard let aps = stringDict["aps"] as? [String: Any], !aps.isEmpty else {
            return nil
        }

        // Shape 1: Background wakeup `{"aps": {"content-available": 1}}` (zero event_id / room_id / alert / badge).
        if aps["content-available"] != nil {
            guard Set(stringDict.keys) == ["aps"],
                  Set(aps.keys) == ["content-available"],
                  strictNonNegativeInt(aps["content-available"] as Any) == 1 else {
                return nil
            }
            return Dec3ApnsPayload(eventId: nil, roomId: nil, badge: nil, isBackgroundWakeup: true)
        }

        // Shape 2: Alert push (`event_id` required, `mutable-content: 1`, structured `alert.loc-key`, optional `sound: "default"`, optional `badge`).
        guard let rawEvent = stringDict["event_id"] as? String, validEventId(rawEvent) else {
            return nil
        }
        let roomId: String?
        if let rawRoom = stringDict["room_id"] {
            guard let str = rawRoom as? String, validRoomId(str) else { return nil }
            roomId = str
        } else {
            roomId = nil
        }

        guard Set(aps.keys).isSubset(of: allowedAlertApsKeys),
              strictNonNegativeInt(aps["mutable-content"] as Any) == 1,
              let alertDict = aps["alert"] as? [String: Any],
              !alertDict.isEmpty,
              Set(alertDict.keys).isSubset(of: allowedAlertDictKeys),
              let locKey = alertDict["loc-key"] as? String,
              (locKey == NotificationRenderCopy.genericMessageKey
                  || locKey == NotificationRenderCopy.confidentialMessageKey) else {
            return nil
        }

        if let rawLocArgs = alertDict["loc-args"] {
            guard let args = rawLocArgs as? [String], args.isEmpty else { return nil }
        }

        if let rawSound = aps["sound"] {
            guard let sound = rawSound as? String, sound == "default" else { return nil }
        }

        var badge: Int?
        if let rawBadge = aps["badge"] {
            guard let parsed = strictNonNegativeInt(rawBadge), parsed <= maxBadgeCount else { return nil }
            badge = parsed
        }

        return Dec3ApnsPayload(
            eventId: rawEvent,
            roomId: roomId,
            badge: badge,
            isBackgroundWakeup: false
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
