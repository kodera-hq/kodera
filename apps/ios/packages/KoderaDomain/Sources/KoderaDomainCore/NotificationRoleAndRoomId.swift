import Foundation

/// Role of a Matrix session record (`.app` for main app, `.notifications` for Notification Service Extension).
public enum MatrixSessionRole: String, Codable, Sendable {
    case app
    case notifications
}

/// Resolves Keychain access groups dynamically from the signed bundle's `KoderaAppIdentifierPrefix`
/// (`$(AppIdentifierPrefix)`), avoiding hardcoded Apple Team IDs while returning `nil` only in
/// unsigned host test environments where `$(AppIdentifierPrefix)` is absent or unexpanded.
public enum KeychainAccessGroupResolver {
    public static let infoPlistKey = "KoderaAppIdentifierPrefix"
    public static let appPrivateSuffix = "io.kodera.app"
    public static let notificationsSharedSuffix = "io.kodera.app.notifications"

    public static func resolvedAppIdentifierPrefix(bundle: Bundle = .main) -> String? {
        resolvedPrefix(from: bundle.object(forInfoDictionaryKey: infoPlistKey) as? String)
    }

    public static func resolvedPrefix(from raw: String?) -> String? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.contains("$"),
              !trimmed.contains("("),
              !trimmed.contains(")"),
              trimmed.utf8.count <= 32,
              trimmed.hasSuffix(".") else {
            return nil
        }
        let stem = trimmed.dropLast()
        guard !stem.isEmpty,
              stem.utf8.allSatisfy({
                  ($0 >= 0x30 && $0 <= 0x39)
                      || ($0 >= 0x41 && $0 <= 0x5A)
                      || ($0 >= 0x61 && $0 <= 0x7A)
              }) else {
            return nil
        }
        return trimmed
    }

    public static func resolve(suffix: String, bundle: Bundle = .main) -> String? {
        guard let prefix = resolvedAppIdentifierPrefix(bundle: bundle) else { return nil }
        return prefix + suffix
    }

    public static var appPrivateAccessGroup: String? {
        resolve(suffix: appPrivateSuffix)
    }

    public static var notificationsSharedAccessGroup: String? {
        resolve(suffix: notificationsSharedSuffix)
    }
}

public extension TrustPolicy {
    /// Validates a Matrix room identifier (`!opaque` or `!opaque:server`, <= 255 visible ASCII bytes),
    /// matching `MatrixRoomId` without pulling the full invitation parser into extension targets.
    static func isValidMatrixRoomId(_ raw: String) -> Bool {
        let bytes = Array(raw.utf8)
        guard !bytes.isEmpty, bytes.count <= 255, bytes[0] == UInt8(ascii: "!"),
              bytes.allSatisfy({ $0 > 32 && $0 < 127 }),
              !raw.contains("..") else {
            return false
        }
        let parts = raw.dropFirst().split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        let opaque = parts[0]
        guard !opaque.isEmpty, opaque.utf8.allSatisfy({ byte in
            (byte >= 0x30 && byte <= 0x39)
                || (byte >= 0x41 && byte <= 0x5A)
                || (byte >= 0x61 && byte <= 0x7A)
                || byte == 0x2D || byte == 0x2E || byte == 0x5F || byte == 0x3D
        }) else {
            return false
        }
        if parts.count == 2 {
            let server = String(parts[1])
            let pattern = #"\A(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*|\[[0-9A-Fa-f:.]+\])(?::[0-9]{1,5})?\z"#
            guard server.range(of: pattern, options: .regularExpression) != nil else { return false }
        }
        return true
    }
}
