import Foundation
import KoderaDomain

/// APNs delivery environment matching Core `0.77.0` (`apps/notifications/validation.py`).
public enum ApnsEnvironment: String, Codable, Equatable, Sendable {
    case production
    case sandbox
}

/// Strict Core `0.77.0` APNs push subscription payload (`PUT /api/v1/push/subscriptions/{device_id}`).
///
/// Serializes strictly the 5 keys admitted by Core `_parse_subscription_input`:
/// `{"appId":"io.kodera.app","apnsEnvironment":"production"|"sandbox","platform":"ios","token":"<hex>","transport":"apns"}`
public struct ApnsPushSubscriptionPayload: Equatable, Sendable {
    public static let defaultAppId = "io.kodera.app"
    public static let platform = "ios"
    public static let transport = "apns"
    public static let maxMatrixPushkeyBytes = 512
    public static let maxMatrixAppIdLength = 64

    public let token: String
    public let appId: String
    public let apnsEnvironment: ApnsEnvironment

    public init(
        token: String,
        appId: String = ApnsPushSubscriptionPayload.defaultAppId,
        apnsEnvironment: ApnsEnvironment
    ) throws(PushWakeupFailure) {
        guard Self.isValidApnsToken(token),
              Self.isValidAppId(appId) else {
            throw .invalidInput
        }
        self.token = token
        self.appId = appId
        self.apnsEnvironment = apnsEnvironment
    }

    public static func hexToken(from deviceTokenData: Data) -> String {
        var hex = String()
        hex.reserveCapacity(deviceTokenData.count * 2)
        for byte in deviceTokenData {
            let hi = byte >> 4
            let lo = byte & 0x0F
            hex.append(Self.hexChar(hi))
            hex.append(Self.hexChar(lo))
        }
        return hex
    }

    private static func hexChar(_ nibble: UInt8) -> Character {
        nibble < 10 ? Character(UnicodeScalar(48 + nibble)) : Character(UnicodeScalar(87 + nibble))
    }

    /// `^[0-9a-fA-F]{64,256}$` matching Core `APNS_TOKEN_RE`.
    public static func isValidApnsToken(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (64...256).contains(bytes.count) else { return false }
        return bytes.allSatisfy { b in
            (0x30...0x39).contains(b) || (0x41...0x46).contains(b) || (0x61...0x66).contains(b)
        }
    }

    /// `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$` matching Core `APP_ID_RE`.
    public static func isValidAppId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (1...128).contains(bytes.count), let first = bytes.first else { return false }
        let validFirst = (0x30...0x39).contains(first) || (0x41...0x5A).contains(first) || (0x61...0x7A).contains(first)
        guard validFirst else { return false }
        return bytes.allSatisfy { b in
            (0x30...0x39).contains(b)
                || (0x41...0x5A).contains(b)
                || (0x61...0x7A).contains(b)
                || b == UInt8(ascii: ".")
                || b == UInt8(ascii: "_")
                || b == UInt8(ascii: "-")
        }
    }

    public static func isValidMatrixAppId(_ value: String) -> Bool {
        isValidAppId(value) && value.utf8.count <= maxMatrixAppIdLength
    }

    /// Builds `<coreApiOrigin>/_matrix/push/v1/notify` after validating the Core origin.
    public static func matrixGatewayURL(
        fromCoreApiOrigin origin: String,
        loopback: LoopbackPolicy = .refuse
    ) -> URL? {
        guard (try? IssuerAdmission.validateOrigin(origin, loopback: loopback)) != nil else {
            return nil
        }
        return URL(string: "\(origin)/_matrix/push/v1/notify")
    }

    public func strictJSONData() throws(PushWakeupFailure) -> Data {
        let body: [String: String] = [
            "transport": Self.transport,
            "platform": Self.platform,
            "token": token,
            "appId": appId,
            "apnsEnvironment": apnsEnvironment.rawValue,
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: body, options: [.sortedKeys]) else {
            throw .invalidInput
        }
        return data
    }
}
