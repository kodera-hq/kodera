import Foundation
import KoderaDomain

public enum WorkspaceState: String, Equatable, Sendable { case notInitialised = "not_initialised", initialised }
public enum WorkspaceSetupState: String, Equatable, Sendable { case pending, running, ready, failed }
public enum WorkspaceSetupReason: String, Equatable, Sendable {
    case awaitingOwnerConfirmation = "awaiting_owner_confirmation"
    case issuerUntrusted = "issuer_untrusted"
    case realmJobFailed = "realm_job_failed"
}
public enum WorkspaceChannelKind: String, Equatable, Sendable { case text, audio }
public enum WorkspaceChannelLifecycle: String, Equatable, Sendable { case active, archived }
public enum WorkspaceChannelRoomState: String, Equatable, Sendable { case pending, ready, failed }

public struct WorkspaceSetup: Equatable, Sendable {
    public let state: WorkspaceSetupState
    public let reason: WorkspaceSetupReason?
}

/// Server-filtered metadata only. A ready room does not establish current Matrix access.
/// Display precedence survives translated names and administrator reordering.
public func isArrivalsChannelName(_ name: String, templateKey: String? = nil) -> Bool {
    [name, templateKey ?? ""].contains { value in
        let normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "#"))
            .folding(options: [.diacriticInsensitive, .caseInsensitive], locale: Locale(identifier: "en_US_POSIX"))
        return ["arrivals", "arrivees"].contains(normalized)
    }
}

public struct WorkspaceChannel: Equatable, Sendable {
    public let id: String
    public let kind: WorkspaceChannelKind
    public let name: String
    public let templateKey: String?
    public let topic: String
    public let lifecycle: WorkspaceChannelLifecycle
    public let isConfidential: Bool?
    public let canInvite: Bool?
    public let roomState: WorkspaceChannelRoomState

    /// Fail-closed caller invite capability (`false` whenever absent or `false`).
    public var effectiveCanInvite: Bool { canInvite == true }

    public init(
        id: String,
        kind: WorkspaceChannelKind,
        name: String,
        templateKey: String?,
        topic: String,
        lifecycle: WorkspaceChannelLifecycle,
        roomState: WorkspaceChannelRoomState,
        isConfidential: Bool? = nil,
        canInvite: Bool? = nil
    ) {
        self.id = id
        self.kind = kind
        self.name = name
        self.templateKey = templateKey
        self.topic = topic
        self.lifecycle = lifecycle
        self.roomState = roomState
        self.isConfidential = isConfidential
        self.canInvite = canInvite
    }
}

public struct WorkspaceCategory: Equatable, Sendable {
    public let id: String
    public let name: String
    public let templateKey: String?
    public let channels: [WorkspaceChannel]
}

/// One caller's ordered view; never messages, room identifiers, occupancy or provider authority.
public struct WorkspaceSnapshot: Equatable, Sendable {
    public let organisationId: String
    public let state: WorkspaceState
    public let setup: WorkspaceSetup
    public let canInitialise: Bool
    public let id: String?
    public let categories: [WorkspaceCategory]
    public let uncategorisedChannels: [WorkspaceChannel]
    public let displayName: String?
    public let logoUrl: String?
    public let defaultUiMode: String?
    public let defaultChannelId: String?
    public let allowMemberChannelCreation: Bool
    public let allowMemberInvites: Bool
    public let allowLinkPreviews: Bool
    public let canInvite: Bool?
    public let canCreateChannel: Bool?
    public let canManageWorkspace: Bool?

    /// Fail-closed workspace capabilities (`false` whenever absent or `false`).
    public var effectiveCanInvite: Bool { canInvite == true }
    public var effectiveCanCreateChannel: Bool { canCreateChannel == true }
    public var effectiveCanManageWorkspace: Bool { canManageWorkspace == true }

    public init(
        organisationId: String,
        state: WorkspaceState,
        setup: WorkspaceSetup,
        canInitialise: Bool,
        id: String?,
        categories: [WorkspaceCategory],
        uncategorisedChannels: [WorkspaceChannel],
        displayName: String? = nil,
        logoUrl: String? = nil,
        defaultUiMode: String? = nil,
        defaultChannelId: String? = nil,
        allowMemberChannelCreation: Bool = false,
        allowMemberInvites: Bool = false,
        allowLinkPreviews: Bool = false,
        canInvite: Bool? = nil,
        canCreateChannel: Bool? = nil,
        canManageWorkspace: Bool? = nil
    ) {
        self.organisationId = organisationId
        self.state = state
        self.setup = setup
        self.canInitialise = canInitialise
        self.id = id
        self.categories = categories
        self.uncategorisedChannels = uncategorisedChannels
        self.displayName = displayName
        self.logoUrl = logoUrl
        self.defaultUiMode = defaultUiMode
        self.defaultChannelId = defaultChannelId
        self.allowMemberChannelCreation = allowMemberChannelCreation
        self.allowMemberInvites = allowMemberInvites
        self.allowLinkPreviews = allowLinkPreviews
        self.canInvite = canInvite
        self.canCreateChannel = canCreateChannel
        self.canManageWorkspace = canManageWorkspace
    }
}

public enum WorkspaceFailure: Error, Equatable, Sendable {
    case protocolViolation, forbidden, notFound, serviceUnavailable, identityUnavailable
    case transport(TransportFailure)
}

public enum WorkspaceOutcome: Equatable, Sendable {
    case loaded(WorkspaceSnapshot)
    case signedOut
    /// The session ended, but its stored copy could not be wiped. Preserve the owner's warning.
    case signedOutNotWiped
    case unavailable(WorkspaceFailure)
}

/// An unconditional, uncached `getWorkspace` read through the session's `CoreRequester`.
/// The caller supplies an organisation from its current membership; Core authorises it again.
/// Owns no requester lifecycle, token, cache or provider connection. A consumer must fence an
/// already-sent answer against its session before presenting it.
public actor CoreWorkspaceClient {
    private let requester: CoreRequester

    public init(requester: CoreRequester) { self.requester = requester }

    public func fetch(organisationId: String) async -> WorkspaceOutcome {
        guard TrustPolicy.canonicalNonNilUUID(organisationId) else { return .unavailable(.protocolViolation) }
        switch await requester.get(path: "/api/v1/organisations/\(organisationId)/workspace") {
        case let .answered(status, body):
            switch status {
            case 200:
                guard let workspace = try? Self.decode(body, organisationId: organisationId) else {
                    return .unavailable(.protocolViolation)
                }
                return .loaded(workspace)
            case 404: return .unavailable(.notFound)
            case 429, 500...599: return .unavailable(.serviceUnavailable)
            // No conditional request or cached view: an unsolicited 304 is not an empty workspace.
            default: return .unavailable(.protocolViolation)
            }
        case .forbidden: return .unavailable(.forbidden)
        case .signedOut: return .signedOut
        case .signedOutNotWiped: return .signedOutNotWiped
        case .identityUnavailable: return .unavailable(.identityUnavailable)
        case .redirected, .tooLarge, .pathRefused: return .unavailable(.protocolViolation)
        case let .transport(reason): return .unavailable(.transport(reason))
        }
    }

    static func decode(_ data: Data, organisationId: String) throws -> WorkspaceSnapshot {
        let root = try object(
            StrictJSON.parse(data, byteLimit: coreResponseByteLimit),
            fields: ["organisation_id", "state", "setup", "can_initialise", "id", "categories", "uncategorised_channels"],
            optional: [
                "arrivals_channel_id", "display_name", "logo_url", "default_ui_mode",
                "default_channel_id", "allow_member_channel_creation", "allow_member_invites",
                "allow_link_previews", "can_invite", "can_create_channel", "can_manage_workspace",
            ]
        )
        let returnedOrganisation = try uuid(root["organisation_id"])
        guard TrustPolicy.canonicalNonNilUUID(organisationId), returnedOrganisation == organisationId,
              let state = WorkspaceState(rawValue: try text(root["state"])),
              let canInitialiseValue = root["can_initialise"], case let .boolean(canInitialise) = canInitialiseValue,
              let categoryValues = root["categories"]?.array,
              let uncategorisedValues = root["uncategorised_channels"]?.array else {
            throw WorkspaceFailure.protocolViolation
        }
        let canInvite = try optionalBool(root["can_invite"])
        let canCreateChannel = try optionalBool(root["can_create_channel"])
        let canManageWorkspace = try optionalBool(root["can_manage_workspace"])
        let allowMemberChannelCreation = try optionalBool(root["allow_member_channel_creation"]) ?? false
        let allowMemberInvites = try optionalBool(root["allow_member_invites"]) ?? false
        let allowLinkPreviews = try optionalBool(root["allow_link_previews"]) ?? false
        let displayName = try optionalNullableText(root["display_name"], maxScalars: 200)
        let logoUrl = try optionalNullableText(root["logo_url"], maxScalars: 2048)
        let defaultUiMode = try optionalNullableText(root["default_ui_mode"], maxScalars: 64)
        let defaultChannelId = try optionalNullableText(root["default_channel_id"], maxScalars: 36)
        if let defaultChannelId, !TrustPolicy.canonicalNonNilUUID(defaultChannelId) {
            throw WorkspaceFailure.protocolViolation
        }
        let setup = try setup(root["setup"])
        let id = try optionalText(root["id"])
        if let id, !TrustPolicy.canonicalNonNilUUID(id) { throw WorkspaceFailure.protocolViolation }
        let storedCategories = try categoryValues.map(category)
        let storedUncategorised = try uncategorisedValues.map(channel)
        let arrivalsId = root["arrivals_channel_id"]?.string
        let priority: (WorkspaceChannel) -> Bool = { $0.id == arrivalsId || isArrivalsChannelName($0.name, templateKey: $0.templateKey) }
        let arrivals = (storedUncategorised + storedCategories.flatMap(\.channels)).filter(priority)
        let categories = storedCategories.map { category in
            WorkspaceCategory(id: category.id, name: category.name, templateKey: category.templateKey,
                channels: category.channels.filter { !priority($0) })
        }
        let uncategorised = arrivals + storedUncategorised.filter { !priority($0) }
        switch state {
        case .notInitialised:
            guard id == nil, categories.isEmpty, uncategorised.isEmpty else { throw WorkspaceFailure.protocolViolation }
        case .initialised:
            guard id != nil, !canInitialise else { throw WorkspaceFailure.protocolViolation }
        }
        guard !canInitialise || setup.state == .ready else { throw WorkspaceFailure.protocolViolation }
        return WorkspaceSnapshot(organisationId: returnedOrganisation, state: state, setup: setup,
            canInitialise: canInitialise, id: id, categories: categories, uncategorisedChannels: uncategorised,
            displayName: displayName, logoUrl: logoUrl, defaultUiMode: defaultUiMode,
            defaultChannelId: defaultChannelId,
            allowMemberChannelCreation: allowMemberChannelCreation,
            allowMemberInvites: allowMemberInvites,
            allowLinkPreviews: allowLinkPreviews,
            canInvite: canInvite, canCreateChannel: canCreateChannel, canManageWorkspace: canManageWorkspace)
    }

    private static func setup(_ value: StrictJSONValue?) throws -> WorkspaceSetup {
        let fields = try object(value, fields: ["state", "reason"])
        guard let state = WorkspaceSetupState(rawValue: try text(fields["state"])) else { throw WorkspaceFailure.protocolViolation }
        let rawReason = try optionalText(fields["reason"])
        let reason: WorkspaceSetupReason?
        if let rawReason {
            guard let decoded = WorkspaceSetupReason(rawValue: rawReason) else { throw WorkspaceFailure.protocolViolation }
            reason = decoded
        } else { reason = nil }
        switch reason {
        case .awaitingOwnerConfirmation:
            guard state == .pending else { throw WorkspaceFailure.protocolViolation }
        case .issuerUntrusted, .realmJobFailed:
            guard state == .failed else { throw WorkspaceFailure.protocolViolation }
        case nil: break
        }
        return WorkspaceSetup(state: state, reason: reason)
    }

    private static func category(_ value: StrictJSONValue) throws -> WorkspaceCategory {
        let fields = try object(value, fields: ["id", "name", "template_key", "channels"])
        guard let channels = fields["channels"]?.array else { throw WorkspaceFailure.protocolViolation }
        return try WorkspaceCategory(id: uuid(fields["id"]), name: name(fields["name"]),
            templateKey: templateKey(fields["template_key"]), channels: channels.map(channel))
    }

    private static func channel(_ value: StrictJSONValue) throws -> WorkspaceChannel {
        guard let raw = value.object else { throw WorkspaceFailure.protocolViolation }
        let securityKeys: Set<String> = ["isConfidential", "is_confidential", "confidential"]
        let fields = try object(
            value,
            fields: Set(["id", "kind", "name", "template_key", "topic", "lifecycle", "room_state"]).union(Set(raw.keys).intersection(securityKeys)),
            optional: ["can_invite"]
        )
        var confidential: Bool?
        for key in securityKeys where fields[key] != nil {
            guard case let .boolean(flag) = fields[key] else { throw WorkspaceFailure.protocolViolation }
            if let confidential, confidential != flag { throw WorkspaceFailure.protocolViolation }
            confidential = flag
        }
        let canInvite = try optionalBool(fields["can_invite"])
        guard let kind = WorkspaceChannelKind(rawValue: try text(fields["kind"])),
              let lifecycle = WorkspaceChannelLifecycle(rawValue: try text(fields["lifecycle"])),
              let roomState = WorkspaceChannelRoomState(rawValue: try text(fields["room_state"])) else {
            throw WorkspaceFailure.protocolViolation
        }
        let topic = try text(fields["topic"])
        guard topic.unicodeScalars.count <= 1024 else { throw WorkspaceFailure.protocolViolation }
        return try WorkspaceChannel(id: uuid(fields["id"]), kind: kind, name: name(fields["name"]),
            templateKey: templateKey(fields["template_key"]), topic: topic, lifecycle: lifecycle, roomState: roomState,
            isConfidential: confidential, canInvite: canInvite)
    }

    private static func optionalBool(_ value: StrictJSONValue?) throws -> Bool? {
        guard let value else { return nil }
        guard case let .boolean(flag) = value else { throw WorkspaceFailure.protocolViolation }
        return flag
    }

    private static func object(_ value: StrictJSONValue?, fields: Set<String>, optional: Set<String> = []) throws -> [String: StrictJSONValue] {
        guard let object = value?.object, fields.isSubset(of: Set(object.keys)), Set(object.keys).isSubset(of: fields.union(optional)) else { throw WorkspaceFailure.protocolViolation }
        return object
    }

    private static func text(_ value: StrictJSONValue?) throws -> String {
        guard let text = value?.string else { throw WorkspaceFailure.protocolViolation }
        return text
    }

    private static func optionalText(_ value: StrictJSONValue?) throws -> String? {
        guard let value else { throw WorkspaceFailure.protocolViolation }
        if value.isNull { return nil }
        return try text(value)
    }

    private static func optionalNullableText(_ value: StrictJSONValue?, maxScalars: Int) throws -> String? {
        guard let value else { return nil }
        if value.isNull { return nil }
        let parsed = try text(value)
        guard parsed.unicodeScalars.count <= maxScalars else { throw WorkspaceFailure.protocolViolation }
        return parsed
    }

    private static func uuid(_ value: StrictJSONValue?) throws -> String {
        let id = try text(value)
        guard TrustPolicy.canonicalNonNilUUID(id) else { throw WorkspaceFailure.protocolViolation }
        return id
    }

    private static func name(_ value: StrictJSONValue?) throws -> String {
        let name = try text(value)
        guard (1...100).contains(name.unicodeScalars.count),
              !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw WorkspaceFailure.protocolViolation }
        return name
    }

    private static func templateKey(_ value: StrictJSONValue?) throws -> String? {
        guard let key = try optionalText(value) else { return nil }
        let bytes = Array(key.utf8)
        guard (1...32).contains(bytes.count), let first = bytes.first, (97...122).contains(first),
              bytes.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 95 }) else {
            throw WorkspaceFailure.protocolViolation
        }
        return key
    }
}
