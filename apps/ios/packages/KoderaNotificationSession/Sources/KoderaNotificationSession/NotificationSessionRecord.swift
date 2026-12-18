import Foundation
import KoderaDomainCore

/// Bounded opaque room routing metadata shared with the Notification Service Extension.
/// Never contains room titles, channel names, sender display names, or message plaintext.
public struct NotificationRoomHint: Equatable, Sendable {
    public let canonicalIssuer: String
    public let organisationId: String
    public let channelId: String?
    public let isConfidential: Bool
    public let isDirect: Bool

    public init(
        canonicalIssuer: String,
        organisationId: String,
        channelId: String? = nil,
        isConfidential: Bool,
        isDirect: Bool
    ) {
        self.canonicalIssuer = canonicalIssuer
        self.organisationId = organisationId.lowercased()
        self.channelId = channelId?.lowercased()
        self.isConfidential = isConfidential
        self.isDirect = isDirect
    }

    public func isValid(loopback: LoopbackPolicy = .refuse) -> Bool {
        guard Self.validCanonicalIssuer(canonicalIssuer, loopback: loopback),
              TrustPolicy.canonicalNonNilUUID(organisationId) else {
            return false
        }
        if let channelId, !TrustPolicy.canonicalNonNilUUID(channelId) {
            return false
        }
        return true
    }

    static func validCanonicalIssuer(_ raw: String, loopback: LoopbackPolicy) -> Bool {
        guard !raw.isEmpty, raw.utf8.count <= 512, NotificationSessionRecord.isVisibleASCII(raw),
              let range = raw.range(of: "/realms/") else {
            return false
        }
        let origin = String(raw[..<range.lowerBound])
        let realm = String(raw[range.upperBound...])
        guard (try? IssuerAdmission.validateOrigin(origin, loopback: loopback)) != nil,
              TrustPolicy.canonicalSlug(realm) else {
            return false
        }
        return true
    }

    func toDict() -> [String: Any] {
        var d: [String: Any] = [
            "canonicalIssuer": canonicalIssuer,
            "organisationId": organisationId,
            "isConfidential": isConfidential,
            "isDirect": isDirect,
        ]
        if let channelId { d["channelId"] = channelId }
        return d
    }

    static func fromDict(_ d: [String: Any]) -> NotificationRoomHint? {
        guard let issuer = d["canonicalIssuer"] as? String,
              let orgId = d["organisationId"] as? String,
              let conf = d["isConfidential"] as? Bool,
              let direct = d["isDirect"] as? Bool else { return nil }
        let channelId = d["channelId"] as? String
        return NotificationRoomHint(
            canonicalIssuer: issuer,
            organisationId: orgId,
            channelId: channelId,
            isConfidential: conf,
            isDirect: direct
        )
    }
}

/// Extension-safe Matrix notification session record stored in the shared Keychain access group (`IC-9`).
///
/// Strictly limited to `role == .notifications` Matrix metadata and opaque room hints (capped at 512).
/// Never stores OIDC tokens, vault keys, room titles, or sender names.
public struct NotificationSessionRecord: Equatable, Sendable {
    public static let maxRoomHints = 512
    public static let maxEncodedBytes = 128 * 1024

    public let role: MatrixSessionRole
    public let homeserverOrigin: String
    public let accessToken: String
    public let refreshToken: String?
    public let deviceId: String
    public let canonicalIssuer: String
    public let organisationId: String
    public let claimedForSignOut: Bool
    public let claimNonce: String?
    public let roomHints: [String: NotificationRoomHint]

    public init(
        role: MatrixSessionRole = .notifications,
        homeserverOrigin: String,
        accessToken: String,
        refreshToken: String? = nil,
        deviceId: String,
        canonicalIssuer: String,
        organisationId: String,
        claimedForSignOut: Bool = false,
        claimNonce: String? = nil,
        roomHints: [String: NotificationRoomHint] = [:]
    ) throws(NotificationKeychainFailure) {
        guard role == .notifications else { throw .invalidRecord }
        self.role = role
        self.homeserverOrigin = homeserverOrigin
        self.accessToken = accessToken
        self.refreshToken = refreshToken
        self.deviceId = deviceId
        self.canonicalIssuer = canonicalIssuer
        self.organisationId = organisationId.lowercased()
        self.claimedForSignOut = claimedForSignOut
        self.claimNonce = claimNonce
        self.roomHints = Self.boundedHints(roomHints)
    }

    /// True only when this record holds a live `.notifications` session not claimed for sign-out (`IC-10`).
    public var canPerformNetworkWakeup: Bool {
        role == .notifications && !claimedForSignOut
    }

    public func withClaimedForSignOut(nonce: String) throws(NotificationKeychainFailure) -> NotificationSessionRecord {
        guard Self.validVisibleToken(nonce, maxLength: 128) else { throw .invalidRecord }
        return try NotificationSessionRecord(
            role: role,
            homeserverOrigin: homeserverOrigin,
            accessToken: accessToken,
            refreshToken: nil,
            deviceId: deviceId,
            canonicalIssuer: canonicalIssuer,
            organisationId: organisationId,
            claimedForSignOut: true,
            claimNonce: nonce,
            roomHints: [:]
        )
    }

    public func validate(loopback: LoopbackPolicy = .refuse) throws(NotificationKeychainFailure) {
        guard role == .notifications else { throw .invalidRecord }
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil else {
            throw .invalidRecord
        }
        guard Self.validVisibleToken(accessToken, maxLength: 4096),
              Self.validVisibleToken(deviceId, maxLength: 255),
              TrustPolicy.canonicalNonNilUUID(organisationId),
              NotificationRoomHint.validCanonicalIssuer(canonicalIssuer, loopback: loopback) else {
            throw .invalidRecord
        }
        if let refreshToken, !Self.validVisibleToken(refreshToken, maxLength: 4096) {
            throw .invalidRecord
        }
        if let claimNonce, !Self.validVisibleToken(claimNonce, maxLength: 128) {
            throw .invalidRecord
        }
        guard roomHints.count <= Self.maxRoomHints else { throw .invalidRecord }
        for (roomId, hint) in roomHints {
            guard roomId.utf8.count <= 255,
                  TrustPolicy.isValidMatrixRoomId(roomId),
                  hint.isValid(loopback: loopback) else {
                throw .invalidRecord
            }
        }
    }

    public func encoded(loopback: LoopbackPolicy = .refuse) throws(NotificationKeychainFailure) -> Data {
        try validate(loopback: loopback)
        var rawHints: [String: Any] = [:]
        rawHints.reserveCapacity(roomHints.count)
        for (k, v) in roomHints {
            rawHints[k] = v.toDict()
        }
        var dict: [String: Any] = [
            "role": role.rawValue,
            "homeserverOrigin": homeserverOrigin,
            "accessToken": accessToken,
            "deviceId": deviceId,
            "canonicalIssuer": canonicalIssuer,
            "organisationId": organisationId,
            "claimedForSignOut": claimedForSignOut,
            "roomHints": rawHints,
        ]
        if let refreshToken { dict["refreshToken"] = refreshToken }
        if let claimNonce { dict["claimNonce"] = claimNonce }
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys]),
              data.count <= Self.maxEncodedBytes else {
            throw .invalidRecord
        }
        return data
    }

    public static func decoded(from data: Data, loopback: LoopbackPolicy = .refuse) throws(NotificationKeychainFailure)
        -> NotificationSessionRecord
    {
        guard !data.isEmpty, data.count <= maxEncodedBytes,
              let dict = (try? JSONSerialization.jsonObject(with: data, options: [])) as? [String: Any],
              let rawRole = dict["role"] as? String,
              let role = MatrixSessionRole(rawValue: rawRole),
              let origin = dict["homeserverOrigin"] as? String,
              let accessToken = dict["accessToken"] as? String,
              let deviceId = dict["deviceId"] as? String,
              let issuer = dict["canonicalIssuer"] as? String,
              let orgId = dict["organisationId"] as? String,
              let claimed = dict["claimedForSignOut"] as? Bool else {
            throw .invalidRecord
        }
        var hints: [String: NotificationRoomHint] = [:]
        if let rawHints = dict["roomHints"] as? [String: Any] {
            guard rawHints.count <= maxRoomHints else { throw .invalidRecord }
            for (roomId, rawVal) in rawHints {
                guard let hintDict = rawVal as? [String: Any],
                      let hint = NotificationRoomHint.fromDict(hintDict) else {
                    throw .invalidRecord
                }
                hints[roomId] = hint
            }
        }
        let record = try NotificationSessionRecord(
            role: role,
            homeserverOrigin: origin,
            accessToken: accessToken,
            refreshToken: dict["refreshToken"] as? String,
            deviceId: deviceId,
            canonicalIssuer: issuer,
            organisationId: orgId,
            claimedForSignOut: claimed,
            claimNonce: dict["claimNonce"] as? String,
            roomHints: hints
        )
        try record.validate(loopback: loopback)
        return record
    }

    static func isVisibleASCII(_ value: String) -> Bool {
        !value.isEmpty && value.utf8.allSatisfy { $0 >= 0x21 && $0 <= 0x7E }
    }

    private static func validVisibleToken(_ value: String, maxLength: Int) -> Bool {
        let count = value.utf8.count
        return count >= 1 && count <= maxLength && isVisibleASCII(value)
    }

    private static func boundedHints(_ hints: [String: NotificationRoomHint]) -> [String: NotificationRoomHint] {
        guard hints.count > maxRoomHints else { return hints }
        var trimmed: [String: NotificationRoomHint] = [:]
        trimmed.reserveCapacity(maxRoomHints)
        for key in hints.keys.sorted().prefix(maxRoomHints) {
            trimmed[key] = hints[key]
        }
        return trimmed
    }
}
