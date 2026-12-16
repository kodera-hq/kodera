import Foundation

/// A navigation request only; it carries no service origin or authentication authority.
public enum DeepLinkTarget: Equatable, Sendable {
    case channel(organisationSlug: String, channelId: String, eventId: String?)
    case joinWorkspace(organisationSlug: String)

    public var organisationSlug: String {
        switch self {
        case let .channel(slug, _, _), let .joinWorkspace(slug): slug
        }
    }
}

public enum DeepLinkParseResult: Equatable, Sendable {
    case target(DeepLinkTarget)
    case unsupported
}

public enum KoderaDeepLinkParser {
    /// Validate the original spelling before Foundation can normalize any path or authority.
    public static func parse(_ value: String, allowedHosts: Set<String>) -> DeepLinkParseResult? {
        guard value.utf8.count <= 2048, TrustPolicy.isVisibleASCII(value),
              !value.contains("\\"),
              let components = URLComponents(string: value), components.scheme?.lowercased() == "https",
              components.user == nil, components.password == nil,
              components.port == nil || components.port == 443,
              let host = components.host?.lowercased(), TrustPolicy.validDNSName(host),
              components.percentEncodedHost?.contains("%") == false,
              allowedHosts.contains(where: { $0.lowercased() == host }),
              let decoded = value.removingPercentEncoding,
              TrustPolicy.isVisibleASCII(decoded), !decoded.contains("\\") else { return nil }
        // Require the raw authority to name only the admitted host and canonical HTTPS port.
        let authority = value.dropFirst("https://".count).prefix { !"/?#".contains($0) }.lowercased()
        guard value.lowercased().hasPrefix("https://"),
              authority == host || authority == host + ":443" else { return nil }
        // Paths use canonical ASCII segments. Refuse escapes, empty segments and traversal outright.
        let path = components.percentEncodedPath
        guard !path.hasPrefix("/espace/callback"),
              !path.contains("%"), !path.contains("..") else { return nil }
        let parts = path.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard path == "/" || !parts.dropFirst().contains(where: { $0.isEmpty || $0 == "." }) else { return nil }
        if parts.count == 3, parts[0].isEmpty, parts[1] == "join",
           TrustPolicy.canonicalSlug(parts[2]), components.query == nil, components.fragment == nil {
            return .target(.joinWorkspace(organisationSlug: parts[2]))
        }
        if parts.count == 3, parts[1] == "join" { return nil }
        let channelId: String
        if parts.count == 4, parts[2] == "workspace" {
            channelId = parts[3]
        } else if parts.count == 5, parts[2] == "workspace", parts[3] == "channels" {
            channelId = parts[4]
        } else {
            return .unsupported
        }
        guard components.fragment == nil, parts[0].isEmpty, TrustPolicy.canonicalSlug(parts[1]),
              TrustPolicy.canonicalNonNilUUID(channelId) else { return nil }
        var eventId: String?
        if components.query != nil {
            guard components.percentEncodedQuery?.hasPrefix("event=") == true,
                  let items = components.queryItems, items.count == 1,
                  items[0].name == "event", let event = items[0].value,
                  validEventId(event) else { return nil }
            eventId = event
        }
        return .target(.channel(organisationSlug: parts[1], channelId: channelId, eventId: eventId))
    }

    private static func validEventId(_ value: String) -> Bool {
        let safe = Set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.~:/+=".utf8)
        return (2...255).contains(value.utf8.count) && value.first == "$" &&
            value.utf8.dropFirst().allSatisfy { safe.contains($0) }
    }
}
