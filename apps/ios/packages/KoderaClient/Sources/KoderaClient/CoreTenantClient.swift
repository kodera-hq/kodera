import Foundation
import KoderaDomain

/// The Matrix session exchange URL Core advertises for a workspace's homeserver, once it has passed the
/// client's own check (SRV-ADR-0027 "The client uses that URL and nothing else"). Nothing else is ever
/// sent a credential for the exchange.
public struct MatrixSessionExchangeEndpoint: Equatable, Sendable {
    public static let path = "/_kodera/matrix/session"
    /// `https://{host}/_kodera/matrix/session`, rebuilt from the checked host: no port, user information,
    /// query or fragment can survive into it.
    public let url: URL
    /// The homeserver's client-API origin, `https://{host}`: the exchanged session's homeserver.
    public let origin: String
    /// The workspace's Matrix `server_name` the host was checked against.
    public let serverName: String

    /// The advertised value, accepted only when it is `https`, on the default port, with no user
    /// information, query or fragment, with exactly the exchange path, on a host equal to `serverName` or
    /// under it. Anything else (including `nil` or empty) is refused, and no request is ever made to it.
    public static func validate(_ raw: String?, serverName: String) -> MatrixSessionExchangeEndpoint? {
        let server = serverName.lowercased()
        guard let raw, !raw.isEmpty, raw.utf8.count <= 2048,
              raw.utf8.allSatisfy({ $0 > 0x20 && $0 < 0x7F }),
              // Spelt out before parsing: URL parsers disagree on these, so they never reach one.
              raw.hasPrefix("https://"), !raw.contains("@"), !raw.contains("?"), !raw.contains("#"),
              !raw.contains("\\"), !raw.contains("%"),
              TrustPolicy.validDNSName(server),
              let parts = URLComponents(string: raw),
              parts.scheme == "https", parts.user == nil, parts.password == nil, parts.port == nil,
              parts.query == nil, parts.fragment == nil, parts.percentEncodedPath == path,
              let host = parts.host?.lowercased(), TrustPolicy.validDNSName(host),
              raw == "https://\(parts.host ?? "")\(path)",
              host == server || host.hasSuffix("." + server),
              let url = URL(string: "https://\(host)\(path)") else { return nil }
        return MatrixSessionExchangeEndpoint(url: url, origin: "https://\(host)", serverName: server)
    }

    /// The sign-out route: the exchange URL followed by `/sign-out`.
    public var signOutURL: URL { url.appendingPathComponent("sign-out") }

    /// What a `200` body came to, checked field by field before anything is stored.
    public enum SessionAnswer: Equatable, Sendable {
        case session(PersistedMatrixSession)
        /// Outside the contract. `accessToken` is the issued token to log out, when one was readable, and
        /// `deviceId` its device, when that was readable and valid: the logout is reserved for that device.
        case malformed(accessToken: String?, deviceId: String?)
        /// A well-formed session for someone else, or on another homeserver: logged out, never kept.
        case wrongUser(accessToken: String)
    }

    /// Exactly `user_id`, `device_id` (`KDR` and 26 base32 characters), `access_token`, `refresh_token` and
    /// `expires_in_ms` (at least 1); `user_id` must be `expectedUserId` and end in `:{server_name}`.
    public func decodeSession(_ payload: Data, expectedUserId: String) -> SessionAnswer {
        let root = (try? StrictJSON.parse(payload, byteLimit: 65_536))?.object
        let rawAccess = root?["access_token"]?.string
        let access = rawAccess.flatMap { Self.validToken($0) ? $0 : nil }
        let rawDevice = root?["device_id"]?.string
        let device = rawDevice.flatMap { Self.validDeviceId($0) ? $0 : nil }
        guard let root, Set(root.keys) == ["user_id", "device_id", "access_token", "refresh_token", "expires_in_ms"],
              let userId = root["user_id"]?.string, let deviceId = root["device_id"]?.string,
              let access, let refresh = root["refresh_token"]?.string, Self.validToken(refresh),
              let expires = root["expires_in_ms"]?.integer, expires >= 1, Self.validDeviceId(deviceId) else {
            return .malformed(accessToken: access, deviceId: device)
        }
        guard userId == expectedUserId, userId.hasSuffix(":" + serverName),
              let session = try? PersistedMatrixSession(homeserverOrigin: origin, serverName: serverName, userId: userId,
                  deviceId: deviceId, accessToken: access, refreshToken: refresh) else {
            return .wrongUser(accessToken: access)
        }
        return .session(session)
    }

    /// `^KDR[A-Z2-7]{26}$`.
    public static func isExchangedDevice(_ value: String) -> Bool { validDeviceId(value) }

    static func validDeviceId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        return bytes.count == 29 && value.hasPrefix("KDR")
            && bytes.dropFirst(3).allSatisfy { (0x41...0x5A).contains($0) || (0x32...0x37).contains($0) }
    }

    static func validToken(_ value: String) -> Bool {
        (1...4096).contains(value.utf8.count) && value.utf8.allSatisfy { $0 > 0x20 && $0 < 0x7F }
    }
}

/// What Core's tenant read says about the exchange for one workspace homeserver.
public enum TenantExchangeLookup: Equatable, Sendable {
    /// Core advertises a URL, and it passed the check.
    case advertised(MatrixSessionExchangeEndpoint)
    /// No URL, one that failed the check, or a newest tenant that is not this homeserver's: nothing is sent.
    case notAdvertised
    /// Core could not be read. Treated as not advertised by callers: no credential leaves the device.
    case unavailable
}

/// The organisation's newest tenant that is not `deleted`, as Core's tenant read gave it.
public struct ResolvedTenant: Equatable, Sendable {
    /// `Tenant.slug`: the workspace homeserver is `{slug}.{matrix domain}`. It can differ from the organisation's slug.
    public let slug: String
    /// `matrix_session_exchange_url`, unchecked. `MatrixSessionExchangeEndpoint.validate` decides whether it is used.
    public let exchangeURL: String?

    public init(slug: String, exchangeURL: String?) {
        self.slug = slug
        self.exchangeURL = exchangeURL
    }

    /// `{slug}.{matrix domain}`, lower case.
    public func serverName(matrixDomain: String) -> String { "\(slug).\(matrixDomain.lowercased())" }
}

/// What Core's tenant read came to.
public enum TenantResolution: Equatable, Sendable {
    case tenant(ResolvedTenant)
    /// Every tenant of the organisation is `deleted`, or it has none.
    case none
    /// Core could not be read, a page was malformed, or the page bound was reached first.
    case unavailable
}

/// Reads `listTenants` through the session's `CoreRequester` and picks the organisation's newest tenant
/// that is not `deleted`, whose slug names the homeserver (`{slug}.{matrix domain}`). Only
/// `matrix_session_exchange_url` is read; `matrix_session_exchange` is Fleet's, never a client's.
public actor CoreTenantClient {
    /// The most pages one resolution reads (Core's default page is 50 tenants, so 400 rows). Core lists
    /// tenants newest first, so the first page that holds a tenant that is not `deleted` holds the newest one,
    /// and the read stops there. Reaching this bound first counts as `.unavailable`: nothing is sent.
    public static let maxTenantPages = 8

    private let requester: CoreRequester

    public init(requester: CoreRequester) { self.requester = requester }

    /// The newest tenant that is not `deleted`, following `next_cursor` while `has_more` is true.
    public func resolveTenant(organisationId: String) async -> TenantResolution {
        guard TrustPolicy.canonicalNonNilUUID(organisationId) else { return .unavailable }
        let path = "/api/v1/organisations/\(organisationId)/tenants"
        var cursor: String?
        for _ in 0..<Self.maxTenantPages {
            let reply = await requester.get(path: path, query: cursor.map { [("cursor", $0)] } ?? [])
            guard case let .answered(200, body) = reply else { return .unavailable }
            let page: TenantPage
            do { page = try Self.tenantPage(body) } catch { return .unavailable }
            if let newest = page.newest { return .tenant(ResolvedTenant(slug: newest.slug, exchangeURL: newest.exchangeURL)) }
            guard page.hasMore else { return .none }
            guard let next = page.nextCursor else { return .unavailable }
            cursor = next
        }
        return .unavailable
    }

    /// The exchange URL for `serverName`, when the newest tenant is that homeserver and its URL passes the check.
    public func exchangeEndpoint(organisationId: String, serverName: String, matrixDomain: String) async
        -> TenantExchangeLookup {
        switch await resolveTenant(organisationId: organisationId) {
        case let .tenant(tenant):
            guard tenant.serverName(matrixDomain: matrixDomain) == serverName.lowercased(),
                  let endpoint = MatrixSessionExchangeEndpoint.validate(tenant.exchangeURL, serverName: serverName)
            else { return .notAdvertised }
            return .advertised(endpoint)
        case .none:
            return .notAdvertised
        case .unavailable:
            return .unavailable
        }
    }

    struct TenantRow: Equatable {
        let slug: String
        let createdAt: Date
        let exchangeURL: String?
    }

    struct TenantPage: Equatable {
        /// The page's newest tenant that is not `deleted`.
        let newest: TenantRow?
        let hasMore: Bool
        let nextCursor: String?
    }

    /// `nil` when the page has no tenant that is not `deleted`. Throws on a malformed page.
    static func newestTenant(_ body: Data) throws -> TenantRow? {
        try tenantPage(body).newest
    }

    /// One `CursorPage` of tenants. `has_more` absent reads as false; `true` needs a `next_cursor`.
    static func tenantPage(_ body: Data) throws -> TenantPage {
        guard let root = try StrictJSON.parse(body, byteLimit: coreResponseByteLimit).object,
              let rows = root["data"]?.array else { throw WorkspaceFailure.protocolViolation }
        var hasMore = false
        if let value = root["has_more"], !value.isNull {
            guard case let .boolean(flag) = value else { throw WorkspaceFailure.protocolViolation }
            hasMore = flag
        }
        var nextCursor: String?
        if let value = root["next_cursor"], !value.isNull {
            guard let text = value.string, (1...512).contains(text.utf8.count) else {
                throw WorkspaceFailure.protocolViolation
            }
            nextCursor = text
        }
        let dates = ISO8601DateFormatter()
        let precise = ISO8601DateFormatter()
        precise.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        var newest: TenantRow?
        for row in rows {
            guard let fields = row.object, let slug = fields["slug"]?.string, let status = fields["status"]?.string,
                  let created = fields["created_at"]?.string,
                  let createdAt = dates.date(from: created) ?? precise.date(from: created),
                  Self.validSlug(slug) else { throw WorkspaceFailure.protocolViolation }
            var exchangeURL: String?
            if let value = fields["matrix_session_exchange_url"], !value.isNull {
                guard let text = value.string else { throw WorkspaceFailure.protocolViolation }
                exchangeURL = text
            }
            guard status != "deleted" else { continue }
            if newest == nil || createdAt > newest!.createdAt {
                newest = TenantRow(slug: slug, createdAt: createdAt, exchangeURL: exchangeURL)
            }
        }
        return TenantPage(newest: newest, hasMore: hasMore, nextCursor: nextCursor)
    }

    /// `^[a-z0-9][a-z0-9-]{1,30}[a-z0-9]$`, as Core's `Tenant.slug`.
    static func validSlug(_ slug: String) -> Bool {
        let bytes = Array(slug.utf8)
        func alnum(_ b: UInt8) -> Bool { (0x61...0x7A).contains(b) || (0x30...0x39).contains(b) }
        guard (3...32).contains(bytes.count), let first = bytes.first, let last = bytes.last,
              alnum(first), alnum(last) else { return false }
        return bytes.allSatisfy { alnum($0) || $0 == 0x2D }
    }
}
