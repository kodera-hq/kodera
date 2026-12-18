import Foundation
import KoderaDomain

public enum CoreInvitationsError: Error, Equatable, Sendable {
    case invalidInput
    case forbidden
    case notFound
    case conflict
    case expired
    case revoked
    case rateLimited
    case unavailable
    case protocolViolation
    case signedOut
    case signedOutNotWiped
    case identityUnavailable
    case transport(TransportFailure)
}

public struct WorkspaceInviteLink: Equatable, Identifiable, Sendable {
    public let id: String
    public let expiresAt: Date
    public let maxUses: Int
    public let usesCount: Int
    public let revokedAt: Date?
    public let channelId: String?
    public let role: String
    public let createdByDisplayName: String?
    /// Server-issued share URL, when returned by Core; never constructed client-side.
    public let shareURL: URL?

    public init(
        id: String,
        expiresAt: Date,
        maxUses: Int,
        usesCount: Int,
        revokedAt: Date?,
        channelId: String?,
        role: String,
        createdByDisplayName: String?,
        shareURL: URL? = nil
    ) {
        self.id = id
        self.expiresAt = expiresAt
        self.maxUses = maxUses
        self.usesCount = usesCount
        self.revokedAt = revokedAt
        self.channelId = channelId
        self.role = role
        self.createdByDisplayName = createdByDisplayName
        self.shareURL = shareURL
    }

    public func isActive(at now: Date = Date()) -> Bool {
        revokedAt == nil && expiresAt > now && usesCount < maxUses
    }
}

public struct CreatedWorkspaceInviteLink: Equatable, Sendable {
    public let link: WorkspaceInviteLink
    public let code: String
    /// Present ONLY when Core explicitly returned a valid HTTPS share URL.
    public let shareURL: URL?

    public init(link: WorkspaceInviteLink, code: String, shareURL: URL?) {
        self.link = link
        self.code = code
        self.shareURL = shareURL
    }
}

public struct WorkspaceInviteLinkPage: Equatable, Sendable {
    public let items: [WorkspaceInviteLink]
    public let nextCursor: String?
    public let hasMore: Bool

    public init(items: [WorkspaceInviteLink], nextCursor: String?, hasMore: Bool) {
        self.items = items
        self.nextCursor = nextCursor
        self.hasMore = hasMore
    }
}

public struct WorkspaceInvitePreview: Equatable, Sendable {
    public let organisationId: String
    public let organisationName: String
    public let role: String
    public let expiresAt: Date

    public init(organisationId: String, organisationName: String, role: String, expiresAt: Date) {
        self.organisationId = organisationId
        self.organisationName = organisationName
        self.role = role
        self.expiresAt = expiresAt
    }
}

public struct RedeemedWorkspaceInvite: Equatable, Sendable {
    public let organisationId: String
    public let membershipId: String

    public init(organisationId: String, membershipId: String) {
        self.organisationId = organisationId
        self.membershipId = membershipId
    }
}

public struct OrganisationInvitation: Equatable, Identifiable, Sendable {
    public let id: String
    public let organisationId: String
    public let email: String
    public let role: String
    public let state: String
    public let expiresAt: Date
    public let acceptedAt: Date?
    public let sentCount: Int
    public let createdAt: Date

    public init(
        id: String,
        organisationId: String,
        email: String,
        role: String,
        state: String,
        expiresAt: Date,
        acceptedAt: Date?,
        sentCount: Int,
        createdAt: Date
    ) {
        self.id = id
        self.organisationId = organisationId
        self.email = email
        self.role = role
        self.state = state
        self.expiresAt = expiresAt
        self.acceptedAt = acceptedAt
        self.sentCount = sentCount
        self.createdAt = createdAt
    }
}

public struct OrganisationInvitationPage: Equatable, Sendable {
    public let items: [OrganisationInvitation]
    public let nextCursor: String?
    public let hasMore: Bool

    public init(items: [OrganisationInvitation], nextCursor: String?, hasMore: Bool) {
        self.items = items
        self.nextCursor = nextCursor
        self.hasMore = hasMore
    }
}

public struct OrganisationInvitationBatchOutcome: Equatable, Sendable {
    public let created: Int
    public let skipped: Int
    public let failed: Int
    public let invitations: [OrganisationInvitation]

    public init(created: Int, skipped: Int, failed: Int, invitations: [OrganisationInvitation]) {
        self.created = created
        self.skipped = skipped
        self.failed = failed
        self.invitations = invitations
    }
}

public struct OrganisationInvitationPreview: Equatable, Sendable {
    public let organisationName: String
    public let inviterDisplayName: String?
    public let role: String
    public let expiresAt: Date

    public init(organisationName: String, inviterDisplayName: String?, role: String, expiresAt: Date) {
        self.organisationName = organisationName
        self.inviterDisplayName = inviterDisplayName
        self.role = role
        self.expiresAt = expiresAt
    }
}

public struct AcceptedOrganisationInvitation: Equatable, Sendable {
    public let membershipId: String
    public let organisationId: String
    public let role: String
    public let state: String

    public init(membershipId: String, organisationId: String, role: String, state: String) {
        self.membershipId = membershipId
        self.organisationId = organisationId
        self.role = role
        self.state = state
    }
}

/// Production Core invitations client covering workspace invite links and organisation email invitations.
/// Never fabricates share URLs client-side; validates any server-returned `shareUrl` strictly.
public struct CoreInvitationsClient: Sendable {
    private let requester: CoreRequester
    private let loopback: LoopbackPolicy

    public init(requester: CoreRequester, loopback: LoopbackPolicy = .refuse) {
        self.requester = requester
        self.loopback = loopback
    }

    // MARK: - Workspace Invite Links

    public func listWorkspaceInviteLinks(
        organisationId: String,
        cursor: String? = nil,
        limit: Int = 50
    ) async -> Result<WorkspaceInviteLinkPage, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              (1...200).contains(limit),
              cursor.map(CoreNotificationsClient.validCursor) ?? true else {
            return .failure(.invalidInput)
        }
        var query = [("limit", String(limit))]
        if let cursor { query.append(("cursor", cursor)) }
        let reply = await requester.get(
            path: "/api/v1/organisations/\(organisationId)/workspace/invite-links",
            query: query
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, body in
            Self.parseWorkspaceInviteLinkPage(body, loopback: loopback)
        }
    }

    public func createWorkspaceInviteLink(
        organisationId: String,
        expiresAt: Date,
        maxUses: Int,
        channelId: String? = nil,
        role: String = "org_member",
        idempotencyKey: String
    ) async -> Result<CreatedWorkspaceInviteLink, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey),
              (1...1000).contains(maxUses),
              ["org_member", "org_admin"].contains(role),
              channelId.map(TrustPolicy.canonicalNonNilUUID) ?? true else {
            return .failure(.invalidInput)
        }
        var payload: [String: Any] = [
            "expiresAt": Self.formatISO8601(expiresAt),
            "maxUses": maxUses,
            "role": role,
        ]
        if let channelId { payload["channelId"] = channelId }
        guard let body = try? JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys]) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/organisations/\(organisationId)/workspace/invite-links",
            jsonBody: body,
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [201]).flatMap { _, data in
            Self.parseCreatedWorkspaceInviteLink(data, loopback: loopback)
        }
    }

    public func revokeWorkspaceInviteLink(
        organisationId: String,
        inviteLinkId: String
    ) async -> Result<Void, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(inviteLinkId) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.delete(
            path: "/api/v1/organisations/\(organisationId)/workspace/invite-links/\(inviteLinkId)"
        )
        return Self.unwrap(reply, statuses: [204]).map { _ in () }
    }

    public func previewWorkspaceInvite(
        code: String,
        idempotencyKey: String
    ) async -> Result<WorkspaceInvitePreview, CoreInvitationsError> {
        guard Self.validSecret(code, minLength: 6),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey),
              let body = try? JSONEncoder().encode(["code": code]) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/workspace-invites/preview",
            jsonBody: body,
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            Self.parseWorkspaceInvitePreview(data)
        }
    }

    public func redeemWorkspaceInvite(
        code: String,
        idempotencyKey: String
    ) async -> Result<RedeemedWorkspaceInvite, CoreInvitationsError> {
        guard Self.validSecret(code, minLength: 6),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey),
              let body = try? JSONEncoder().encode(["code": code]) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/workspace-invites/redeem",
            jsonBody: body,
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            Self.parseRedeemedWorkspaceInvite(data)
        }
    }

    // MARK: - Organisation Email Invitations

    public func listOrganisationInvitations(
        organisationId: String,
        cursor: String? = nil,
        limit: Int = 50
    ) async -> Result<OrganisationInvitationPage, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              (1...200).contains(limit),
              cursor.map(CoreNotificationsClient.validCursor) ?? true else {
            return .failure(.invalidInput)
        }
        var query = [("limit", String(limit))]
        if let cursor { query.append(("cursor", cursor)) }
        let reply = await requester.get(
            path: "/api/v1/organisations/\(organisationId)/invitations",
            query: query
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            Self.parseOrganisationInvitationPage(data)
        }
    }

    public func createOrganisationInvitations(
        organisationId: String,
        emails: [String],
        role: String = "org_member",
        locale: String? = nil,
        idempotencyKey: String
    ) async -> Result<OrganisationInvitationBatchOutcome, CoreInvitationsError> {
        let normalizedEmails = emails
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { !$0.isEmpty }
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey),
              (1...50).contains(normalizedEmails.count),
              ["org_member", "org_admin"].contains(role),
              locale == nil || locale == "en" || locale == "fr",
              normalizedEmails.allSatisfy({ $0.utf8.count <= 320 && $0.contains("@") }) else {
            return .failure(.invalidInput)
        }
        var payload: [String: Any] = [
            "invitations": normalizedEmails.map { ["email": $0, "role": role] },
            "send_email": true,
        ]
        if let locale { payload["locale"] = locale }
        guard let body = try? JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys]) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/organisations/\(organisationId)/invitations",
            jsonBody: body,
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [201]).flatMap { _, data in
            Self.parseBatchOutcome(data)
        }
    }

    public func revokeOrganisationInvitation(
        invitationId: String
    ) async -> Result<Void, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(invitationId) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.delete(path: "/api/v1/invitations/\(invitationId)")
        return Self.unwrap(reply, statuses: [204]).map { _ in () }
    }

    public func resendOrganisationInvitation(
        invitationId: String,
        idempotencyKey: String
    ) async -> Result<OrganisationInvitation, CoreInvitationsError> {
        guard TrustPolicy.canonicalNonNilUUID(invitationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/invitations/\(invitationId)/actions/resend",
            jsonBody: Data("{}".utf8),
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            guard let object = try? StrictJSON.parse(data).object,
                  let parsed = Self.parseOrganisationInvitation(object) else {
                return .failure(.protocolViolation)
            }
            return .success(parsed)
        }
    }

    public func previewOrganisationInvitation(
        token: String
    ) async -> Result<OrganisationInvitationPreview, CoreInvitationsError> {
        guard Self.validSecret(token, minLength: 32),
              let body = try? JSONEncoder().encode(["token": token]) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/invitations/preview",
            jsonBody: body,
            idempotencyKey: nil
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            Self.parseOrganisationInvitationPreview(data)
        }
    }

    public func acceptOrganisationInvitation(
        token: String,
        displayName: String? = nil,
        idempotencyKey: String
    ) async -> Result<AcceptedOrganisationInvitation, CoreInvitationsError> {
        guard Self.validSecret(token, minLength: 32),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
            return .failure(.invalidInput)
        }
        var payload: [String: String] = ["token": token]
        if let displayName {
            let trimmed = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                guard trimmed.unicodeScalars.count <= 100 else { return .failure(.invalidInput) }
                payload["display_name"] = trimmed
            }
        }
        guard let body = try? JSONEncoder().encode(payload) else {
            return .failure(.invalidInput)
        }
        let reply = await requester.post(
            path: "/api/v1/invitations/accept",
            jsonBody: body,
            idempotencyKey: idempotencyKey
        )
        return Self.unwrap(reply, statuses: [200]).flatMap { _, data in
            Self.parseAcceptedOrganisationInvitation(data)
        }
    }

    // MARK: - Strict Decoding & Validation

    static func validateShareURL(_ raw: String?, loopback: LoopbackPolicy) -> URL? {
        guard let raw, !raw.isEmpty, raw.utf8.count <= 2048,
              raw.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }),
              let url = URL(string: raw),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.user == nil,
              components.password == nil,
              let host = components.host?.lowercased(),
              !host.isEmpty else {
            return nil
        }
        let scheme = components.scheme?.lowercased()
        let isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        if scheme == "https" {
            guard TrustPolicy.validDNSName(host) else { return nil }
            return url
        }
        if scheme == "http" && loopback == .admitForDevelopment && isLoopback {
            return url
        }
        return nil
    }

    private static func validSecret(_ value: String, minLength: Int) -> Bool {
        let bytes = Array(value.utf8)
        guard (minLength...256).contains(bytes.count) else { return false }
        return bytes.allSatisfy { byte in
            (byte >= 0x30 && byte <= 0x39)
                || (byte >= 0x41 && byte <= 0x5A)
                || (byte >= 0x61 && byte <= 0x7A)
                || byte == 0x2D || byte == 0x5F
        }
    }

    private static func parseWorkspaceInviteLinkPage(
        _ data: Data,
        loopback: LoopbackPolicy
    ) -> Result<WorkspaceInviteLinkPage, CoreInvitationsError> {
        guard let root = try? StrictJSON.parse(data).object,
              let values = root["data"]?.array,
              case let .boolean(hasMore) = root["has_more"] else {
            return .failure(.protocolViolation)
        }
        let nextCursor: String?
        switch root["next_cursor"] {
        case nil, .null: nextCursor = nil
        case let .string(value) where CoreNotificationsClient.validCursor(value): nextCursor = value
        default: return .failure(.protocolViolation)
        }
        var items: [WorkspaceInviteLink] = []
        for entry in values {
            guard let obj = entry.object,
                  let parsed = parseWorkspaceInviteLink(obj, loopback: loopback) else {
                return .failure(.protocolViolation)
            }
            items.append(parsed)
        }
        return .success(WorkspaceInviteLinkPage(items: items, nextCursor: nextCursor, hasMore: hasMore))
    }

    private static func parseCreatedWorkspaceInviteLink(
        _ data: Data,
        loopback: LoopbackPolicy
    ) -> Result<CreatedWorkspaceInviteLink, CoreInvitationsError> {
        guard let root = try? StrictJSON.parse(data).object,
              let linkObj = root["link"]?.object,
              let link = parseWorkspaceInviteLink(linkObj, loopback: loopback),
              let code = root["code"]?.string,
              validSecret(code, minLength: 6) else {
            return .failure(.protocolViolation)
        }
        let rawTopShare = root["shareUrl"]?.string ?? root["share_url"]?.string
        if (root["shareUrl"] != nil && root["shareUrl"]?.isNull != true && root["shareUrl"]?.string == nil)
            || (root["share_url"] != nil && root["share_url"]?.isNull != true && root["share_url"]?.string == nil) {
            return .failure(.protocolViolation)
        }
        let topShareURL: URL?
        if let rawTopShare {
            guard let valid = validateShareURL(rawTopShare, loopback: loopback) else {
                return .failure(.protocolViolation)
            }
            topShareURL = valid
        } else {
            topShareURL = link.shareURL
        }
        return .success(CreatedWorkspaceInviteLink(link: link, code: code, shareURL: topShareURL))
    }

    private static func parseWorkspaceInviteLink(
        _ obj: [String: StrictJSONValue],
        loopback: LoopbackPolicy
    ) -> WorkspaceInviteLink? {
        guard let id = obj["id"]?.string, TrustPolicy.canonicalNonNilUUID(id),
              let expiresAt = parseDate(obj["expiresAt"]),
              let maxUses64 = obj["maxUses"]?.integer, let maxUses = Int(exactly: maxUses64), maxUses >= 1,
              let uses64 = obj["usesCount"]?.integer, let usesCount = Int(exactly: uses64), usesCount >= 0,
              let role = obj["role"]?.string, !role.isEmpty else {
            return nil
        }
        let revokedAt: Date?
        switch obj["revokedAt"] {
        case nil, .null: revokedAt = nil
        default:
            guard let parsed = parseDate(obj["revokedAt"]) else { return nil }
            revokedAt = parsed
        }
        let channelId: String?
        switch obj["channelId"] {
        case nil, .null: channelId = nil
        case let .string(cid) where TrustPolicy.canonicalNonNilUUID(cid): channelId = cid
        default: return nil
        }
        let createdByDisplayName: String?
        switch obj["createdBy"] {
        case nil, .null: createdByDisplayName = nil
        case let .object(creator):
            createdByDisplayName = creator["displayName"]?.string
        default: return nil
        }
        let rawShare = obj["shareUrl"]?.string ?? obj["share_url"]?.string
        let shareURL: URL?
        if let rawShare {
            guard let valid = validateShareURL(rawShare, loopback: loopback) else { return nil }
            shareURL = valid
        } else {
            shareURL = nil
        }
        return WorkspaceInviteLink(
            id: id,
            expiresAt: expiresAt,
            maxUses: maxUses,
            usesCount: usesCount,
            revokedAt: revokedAt,
            channelId: channelId,
            role: role,
            createdByDisplayName: createdByDisplayName,
            shareURL: shareURL
        )
    }

    private static func parseWorkspaceInvitePreview(_ data: Data) -> Result<WorkspaceInvitePreview, CoreInvitationsError> {
        guard let obj = try? StrictJSON.parse(data).object,
              let orgId = obj["organisationId"]?.string, TrustPolicy.canonicalNonNilUUID(orgId),
              let orgName = obj["organisationName"]?.string, !orgName.isEmpty,
              let role = obj["role"]?.string, !role.isEmpty,
              let expiresAt = parseDate(obj["expiresAt"]) else {
            return .failure(.protocolViolation)
        }
        return .success(WorkspaceInvitePreview(
            organisationId: orgId,
            organisationName: orgName,
            role: role,
            expiresAt: expiresAt
        ))
    }

    private static func parseRedeemedWorkspaceInvite(_ data: Data) -> Result<RedeemedWorkspaceInvite, CoreInvitationsError> {
        guard let obj = try? StrictJSON.parse(data).object,
              let orgId = obj["organisationId"]?.string, TrustPolicy.canonicalNonNilUUID(orgId),
              let membershipId = obj["membershipId"]?.string, TrustPolicy.canonicalNonNilUUID(membershipId) else {
            return .failure(.protocolViolation)
        }
        return .success(RedeemedWorkspaceInvite(organisationId: orgId, membershipId: membershipId))
    }

    private static func parseOrganisationInvitationPage(_ data: Data) -> Result<OrganisationInvitationPage, CoreInvitationsError> {
        guard let root = try? StrictJSON.parse(data).object,
              let values = root["data"]?.array,
              case let .boolean(hasMore) = root["has_more"] else {
            return .failure(.protocolViolation)
        }
        let nextCursor: String?
        switch root["next_cursor"] {
        case nil, .null: nextCursor = nil
        case let .string(value) where CoreNotificationsClient.validCursor(value): nextCursor = value
        default: return .failure(.protocolViolation)
        }
        var items: [OrganisationInvitation] = []
        for entry in values {
            guard let obj = entry.object, let parsed = parseOrganisationInvitation(obj) else {
                return .failure(.protocolViolation)
            }
            items.append(parsed)
        }
        return .success(OrganisationInvitationPage(items: items, nextCursor: nextCursor, hasMore: hasMore))
    }

    private static func parseBatchOutcome(_ data: Data) -> Result<OrganisationInvitationBatchOutcome, CoreInvitationsError> {
        guard let root = try? StrictJSON.parse(data).object,
              let created64 = root["created"]?.integer, let created = Int(exactly: created64),
              let skipped64 = root["skipped"]?.integer, let skipped = Int(exactly: skipped64),
              let failed64 = root["failed"]?.integer, let failed = Int(exactly: failed64),
              let results = root["results"]?.array else {
            return .failure(.protocolViolation)
        }
        var invitations: [OrganisationInvitation] = []
        for entry in results {
            guard let row = entry.object else { return .failure(.protocolViolation) }
            if let invObj = row["invitation"]?.object {
                guard let inv = parseOrganisationInvitation(invObj) else {
                    return .failure(.protocolViolation)
                }
                invitations.append(inv)
            }
        }
        return .success(OrganisationInvitationBatchOutcome(
            created: created,
            skipped: skipped,
            failed: failed,
            invitations: invitations
        ))
    }

    private static func parseOrganisationInvitation(_ obj: [String: StrictJSONValue]) -> OrganisationInvitation? {
        guard let id = obj["id"]?.string, TrustPolicy.canonicalNonNilUUID(id),
              let orgId = obj["organisation_id"]?.string, TrustPolicy.canonicalNonNilUUID(orgId),
              let email = obj["email"]?.string, !email.isEmpty,
              let role = obj["role"]?.string, !role.isEmpty,
              let state = obj["state"]?.string, !state.isEmpty,
              let expiresAt = parseDate(obj["expires_at"]),
              let createdAt = parseDate(obj["created_at"]) else {
            return nil
        }
        let acceptedAt: Date?
        switch obj["accepted_at"] {
        case nil, .null: acceptedAt = nil
        default:
            guard let parsed = parseDate(obj["accepted_at"]) else { return nil }
            acceptedAt = parsed
        }
        let sentCount: Int
        if let rawSent = obj["sent_count"]?.integer, let parsed = Int(exactly: rawSent), parsed >= 0 {
            sentCount = parsed
        } else {
            sentCount = 0
        }
        return OrganisationInvitation(
            id: id,
            organisationId: orgId,
            email: email,
            role: role,
            state: state,
            expiresAt: expiresAt,
            acceptedAt: acceptedAt,
            sentCount: sentCount,
            createdAt: createdAt
        )
    }

    private static func parseOrganisationInvitationPreview(_ data: Data) -> Result<OrganisationInvitationPreview, CoreInvitationsError> {
        guard let obj = try? StrictJSON.parse(data).object,
              let orgName = obj["organisation_name"]?.string, !orgName.isEmpty,
              let role = obj["role"]?.string, !role.isEmpty,
              let expiresAt = parseDate(obj["expires_at"]) else {
            return .failure(.protocolViolation)
        }
        let inviter: String?
        switch obj["inviter_display_name"] {
        case nil, .null: inviter = nil
        case let .string(value): inviter = value
        default: return .failure(.protocolViolation)
        }
        return .success(OrganisationInvitationPreview(
            organisationName: orgName,
            inviterDisplayName: inviter,
            role: role,
            expiresAt: expiresAt
        ))
    }

    private static func parseAcceptedOrganisationInvitation(_ data: Data) -> Result<AcceptedOrganisationInvitation, CoreInvitationsError> {
        guard let obj = try? StrictJSON.parse(data).object,
              let id = obj["id"]?.string, TrustPolicy.canonicalNonNilUUID(id),
              let orgId = obj["organisation_id"]?.string, TrustPolicy.canonicalNonNilUUID(orgId),
              let role = obj["role"]?.string, !role.isEmpty,
              let state = obj["state"]?.string, !state.isEmpty else {
            return .failure(.protocolViolation)
        }
        return .success(AcceptedOrganisationInvitation(
            membershipId: id,
            organisationId: orgId,
            role: role,
            state: state
        ))
    }

    private static func unwrap(_ reply: CoreReply, statuses: Set<Int>) -> Result<(Int, Data), CoreInvitationsError> {
        switch reply {
        case let .answered(status, body):
            if statuses.contains(status) { return .success((status, body)) }
            switch status {
            case 400, 422: return .failure(.invalidInput)
            case 403: return .failure(.forbidden)
            case 404: return .failure(.notFound)
            case 409: return .failure(.conflict)
            case 410:
                if let problemType = (try? StrictJSON.parse(body).object)?["type"]?.string,
                   problemType.hasSuffix("/invitation-revoked") {
                    return .failure(.revoked)
                }
                return .failure(.expired)
            case 429: return .failure(.rateLimited)
            case 500...599: return .failure(.unavailable)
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

    private static func formatISO8601(_ date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        return formatter.string(from: date)
    }

    private static func parseDate(_ value: StrictJSONValue?) -> Date? {
        guard let text = value?.string, !text.isEmpty else { return nil }
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = text.contains(".")
            ? [.withInternetDateTime, .withFractionalSeconds]
            : [.withInternetDateTime]
        return formatter.date(from: text)
    }
}
