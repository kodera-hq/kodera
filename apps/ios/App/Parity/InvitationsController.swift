import Foundation
import KoderaClient
import KoderaDomain
import UIKit

/// Pending incoming invitation parsed from a fragment-only Universal Link.
/// Kept strictly in memory — NEVER persisted to `UserDefaults` or disk.
enum PendingIncomingInvite: Equatable, Identifiable, Sendable {
    case workspace(code: String)
    case organisation(organisationId: String, organisationSlug: String, token: String)

    var id: String {
        switch self {
        case .workspace: "workspace"
        case let .organisation(organisationId, _, _): "organisation:\(organisationId)"
        }
    }
}

/// Session-fenced controller for production invitations (`B14`):
/// - Workspace invite links (`list`, `create`, `revoke`, `preview`, `redeem`)
/// - Organisation email invitations (`list`, `create`, `revoke`, `resend`, `preview`, `accept`)
/// - Direct channel member invites (`POST /_matrix/client/v3/rooms/{roomId}/invite`)
/// - In-memory incoming invite redemption sheet with dedicated operation identity & owned confirm task
///   (works even when the member has no organisation yet).
@MainActor
final class InvitationsController: ObservableObject {
    enum IncomingPhase: Equatable {
        case idle
        case loading
        case readyWorkspace(WorkspaceInvitePreview)
        case readyOrganisation(OrganisationInvitationPreview)
        case redeeming
        case joined(organisationId: String)
        case gone
        case failed
    }

    struct InviteLinkTarget: Equatable, Sendable {
        let organisationId: String
        let channelId: String?
    }

    @Published private(set) var workspaceLinks: [WorkspaceInviteLink] = []
    @Published private(set) var organisationInvitations: [OrganisationInvitation] = []
    @Published private(set) var lastCreatedLink: CreatedWorkspaceInviteLink?
    @Published private(set) var lastCreatedLinkTarget: InviteLinkTarget?
    @Published private(set) var isLoading = false
    @Published private(set) var isMutating = false
    @Published private(set) var statusKey: String?
    @Published private(set) var errorKey: String?

    /// In-memory only incoming invite secret and preview state; cleared on dismiss and every sign-out.
    @Published private(set) var pendingIncomingInvite: PendingIncomingInvite?
    @Published private(set) var incomingPhase: IncomingPhase = .idle

    var isRedeemingIncomingInvite: Bool {
        incomingPhase == .redeeming || confirmIncomingTask != nil
    }

    private var activeTask: Task<Void, Never>?
    private var activeLoadTaskId: UUID?
    private var createLinkTask: Task<Void, Never>?
    private var createLinkOperationId = UUID()
    private var activeCreateLinkTarget: InviteLinkTarget?
    private var incomingPreviewTask: Task<Void, Never>?
    private var confirmIncomingTask: Task<Void, Never>?
    private var incomingOperationId = UUID()
    private var generation: UInt64 = 0

    /// Copies an invite secret (link or code) to the local-only pasteboard with a 5-minute expiry
    /// so sensitive invitation secrets do not leak across Universal Clipboard.
    static func copySecretToLocalClipboard(_ secret: String) {
        UIPasteboard.general.setItems(
            [[UIPasteboard.typeAutomatic: secret]],
            options: [
                .localOnly: true,
                .expirationDate: Date().addingTimeInterval(300),
            ]
        )
    }

    /// Resets workspace-scoped invitation state and cancels management tasks.
    /// When `clearPendingIncoming == false` (e.g. org switch while an incoming invite is pending),
    /// the incoming invite and its dedicated operation identity remain intact.
    func resetAll(clearPendingIncoming: Bool = true) {
        generation &+= 1
        activeLoadTaskId = nil
        activeTask?.cancel()
        activeTask = nil
        clearLastCreatedLink()
        workspaceLinks = []
        organisationInvitations = []
        isLoading = false
        isMutating = false
        statusKey = nil
        errorKey = nil
        if clearPendingIncoming {
            dismissIncomingInvite()
        }
    }

    /// Clears the freshly created invite link secret from memory, cancels any in-flight link creation
    /// task, and advances `createLinkOperationId` so late completions can never repopulate `lastCreatedLink`.
    func clearLastCreatedLink() {
        let hadInFlightCreate = (createLinkTask != nil)
        createLinkOperationId = UUID()
        createLinkTask?.cancel()
        createLinkTask = nil
        activeCreateLinkTarget = nil
        lastCreatedLink = nil
        lastCreatedLinkTarget = nil
        if hadInFlightCreate {
            isMutating = false
        }
    }

    func clearTransientFeedback() {
        statusKey = nil
        errorKey = nil
    }

    func loadManagementLists(
        organisationId: String,
        includeOrganisationInvitations: Bool,
        client: CoreInvitationsClient?
    ) {
        guard let client else { return }
        activeTask?.cancel()
        let currentGen = generation
        let taskId = UUID()
        activeLoadTaskId = taskId
        isLoading = true
        errorKey = nil
        activeTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generation == currentGen && self.activeLoadTaskId == taskId {
                    self.isLoading = false
                    self.activeLoadTaskId = nil
                }
            }
            async let linksResult = client.listWorkspaceInviteLinks(organisationId: organisationId)
            let links = await linksResult
            guard self.generation == currentGen, self.activeLoadTaskId == taskId, !Task.isCancelled else { return }
            switch links {
            case let .success(page):
                self.workspaceLinks = page.items.filter { $0.isActive() }
            case .failure(.forbidden):
                self.workspaceLinks = []
            case .failure:
                self.errorKey = "invite.error_load"
            }

            if includeOrganisationInvitations {
                let orgResult = await client.listOrganisationInvitations(organisationId: organisationId)
                guard self.generation == currentGen, self.activeLoadTaskId == taskId, !Task.isCancelled else { return }
                switch orgResult {
                case let .success(page):
                    self.organisationInvitations = page.items.filter { $0.state == "pending" }
                case .failure(.forbidden):
                    self.organisationInvitations = []
                case .failure:
                    if self.errorKey == nil { self.errorKey = "invite.error_load" }
                }
            } else {
                self.organisationInvitations = []
            }
        }
    }

    func createWorkspaceLink(
        organisationId: String,
        channelId: String?,
        expiresInHours: Int,
        maxUses: Int,
        client: CoreInvitationsClient?
    ) async {
        guard let client,
              let key = (try? UuidV7Identifier.mint())?.description else {
            errorKey = "invite.error_create"
            return
        }
        createLinkTask?.cancel()
        let currentGen = generation
        let opId = UUID()
        let target = InviteLinkTarget(organisationId: organisationId, channelId: channelId)
        createLinkOperationId = opId
        activeCreateLinkTarget = target
        isMutating = true
        errorKey = nil
        statusKey = nil

        let expiry = Date().addingTimeInterval(TimeInterval(max(1, expiresInHours) * 3600))
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generation == currentGen && self.createLinkOperationId == opId {
                    self.isMutating = false
                    self.createLinkTask = nil
                }
            }
            let result = await client.createWorkspaceInviteLink(
                organisationId: organisationId,
                expiresAt: expiry,
                maxUses: maxUses,
                channelId: channelId,
                role: "org_member",
                idempotencyKey: key
            )
            guard self.generation == currentGen,
                  self.createLinkOperationId == opId,
                  self.activeCreateLinkTarget == target,
                  !Task.isCancelled else { return }
            switch result {
            case let .success(created):
                self.lastCreatedLink = created
                self.lastCreatedLinkTarget = target
                self.workspaceLinks.insert(created.link, at: 0)
                self.statusKey = "invite.status_link_created"
            case .failure(.forbidden):
                self.errorKey = "invite.error_forbidden"
            case .failure:
                self.errorKey = "invite.error_create"
            }
        }
        createLinkTask = task
        await task.value
    }

    func revokeWorkspaceLink(
        organisationId: String,
        linkId: String,
        client: CoreInvitationsClient?
    ) async {
        guard let client else { return }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        statusKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        let result = await client.revokeWorkspaceInviteLink(organisationId: organisationId, inviteLinkId: linkId)
        guard generation == currentGen else { return }
        switch result {
        case .success:
            workspaceLinks.removeAll { $0.id == linkId }
            if lastCreatedLink?.link.id == linkId { lastCreatedLink = nil }
            statusKey = "invite.status_revoked"
        case .failure:
            errorKey = "invite.error_revoke"
        }
    }

    func sendEmailInvitation(
        organisationId: String,
        email: String,
        role: String,
        locale: String?,
        client: CoreInvitationsClient?
    ) async -> Bool {
        guard let client,
              let key = (try? UuidV7Identifier.mint())?.description else {
            errorKey = "invite.error_email_send"
            return false
        }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        statusKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        let result = await client.createOrganisationInvitations(
            organisationId: organisationId,
            emails: [email],
            role: role,
            locale: locale,
            idempotencyKey: key
        )
        guard generation == currentGen else { return false }
        switch result {
        case let .success(outcome):
            for inv in outcome.invitations where inv.state == "pending" {
                if !organisationInvitations.contains(where: { $0.id == inv.id }) {
                    organisationInvitations.insert(inv, at: 0)
                }
            }
            if outcome.created > 0 {
                statusKey = "invite.status_email_sent"
                return true
            }
            errorKey = outcome.skipped > 0 ? "invite.error_already_invited" : "invite.error_email_send"
            return false
        case .failure(.forbidden):
            errorKey = "invite.error_forbidden"
            return false
        case .failure:
            errorKey = "invite.error_email_send"
            return false
        }
    }

    func resendOrganisationInvitation(invitationId: String, client: CoreInvitationsClient?) async {
        guard let client,
              let key = (try? UuidV7Identifier.mint())?.description else { return }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        statusKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        let result = await client.resendOrganisationInvitation(invitationId: invitationId, idempotencyKey: key)
        guard generation == currentGen else { return }
        switch result {
        case let .success(updated):
            if let index = organisationInvitations.firstIndex(where: { $0.id == updated.id }) {
                organisationInvitations[index] = updated
            }
            statusKey = "invite.status_resent"
        case .failure(.rateLimited):
            errorKey = "invite.error_rate_limited"
        case .failure:
            errorKey = "invite.error_resend"
        }
    }

    func revokeOrganisationInvitation(invitationId: String, client: CoreInvitationsClient?) async {
        guard let client else { return }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        statusKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        let result = await client.revokeOrganisationInvitation(invitationId: invitationId)
        guard generation == currentGen else { return }
        switch result {
        case .success:
            organisationInvitations.removeAll { $0.id == invitationId }
            statusKey = "invite.status_revoked"
        case .failure:
            errorKey = "invite.error_revoke"
        }
    }

    func inviteMemberToChannel(
        roomId: String?,
        userId: String,
        transport: (any ChannelConversationTransport)?
    ) async -> Bool {
        let trimmed = userId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let roomId, DirectConversations.isMatrixRoomId(roomId),
              DirectConversations.isMatrixUserId(trimmed),
              !DirectConversations.isServiceUserId(trimmed),
              let transport else {
            errorKey = "invite.error_member_handle"
            return false
        }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        statusKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        do {
            try await transport.inviteToRoom(roomId: roomId, userId: trimmed)
            guard generation == currentGen else { return false }
            statusKey = "invite.status_member_invited"
            return true
        } catch {
            if generation == currentGen { errorKey = "invite.error_member_invite" }
            return false
        }
    }

    // MARK: - Incoming Deep-Link Invitation (In-Memory Only, Dedicated Operation Identity)

    func queueIncomingInvite(_ invite: PendingIncomingInvite, client: CoreInvitationsClient?) {
        incomingPreviewTask?.cancel()
        incomingPreviewTask = nil
        confirmIncomingTask?.cancel()
        confirmIncomingTask = nil
        incomingOperationId = UUID()
        pendingIncomingInvite = invite
        guard let client else {
            incomingPhase = .loading
            return
        }
        loadIncomingPreview(client: client)
    }

    func loadIncomingPreviewIfNeeded(client: CoreInvitationsClient?) {
        guard pendingIncomingInvite != nil, let client else { return }
        switch incomingPhase {
        case .idle, .loading:
            if incomingPreviewTask == nil {
                loadIncomingPreview(client: client)
            }
        default:
            break
        }
    }

    private func loadIncomingPreview(client: CoreInvitationsClient) {
        guard let invite = pendingIncomingInvite else { return }
        incomingPreviewTask?.cancel()
        let opId = incomingOperationId
        incomingPhase = .loading
        incomingPreviewTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.incomingOperationId == opId {
                    self.incomingPreviewTask = nil
                }
            }
            switch invite {
            case let .workspace(code):
                guard let key = (try? UuidV7Identifier.mint())?.description else {
                    if self.incomingOperationId == opId { self.incomingPhase = .failed }
                    return
                }
                let result = await client.previewWorkspaceInvite(code: code, idempotencyKey: key)
                guard self.incomingOperationId == opId, !Task.isCancelled else { return }
                switch result {
                case let .success(preview):
                    self.incomingPhase = .readyWorkspace(preview)
                case .failure(.notFound), .failure(.expired), .failure(.revoked):
                    self.incomingPhase = .gone
                case .failure:
                    self.incomingPhase = .failed
                }
            case let .organisation(_, _, token):
                let result = await client.previewOrganisationInvitation(token: token)
                guard self.incomingOperationId == opId, !Task.isCancelled else { return }
                switch result {
                case let .success(preview):
                    self.incomingPhase = .readyOrganisation(preview)
                case .failure(.notFound), .failure(.expired), .failure(.revoked):
                    self.incomingPhase = .gone
                case .failure:
                    self.incomingPhase = .failed
                }
            }
        }
    }

    /// Confirms the pending incoming invitation inside an owned Task tied to `incomingOperationId`.
    /// Ignores duplicate taps while a redemption is already in flight and aborts cleanly on dismiss/replacement.
    func confirmIncomingInvite(
        client: CoreInvitationsClient?,
        onJoined: @escaping @MainActor (String) -> Void
    ) async {
        // Double-tap guard: never start a second redemption with a fresh idempotency key while one is active.
        guard incomingPhase != .redeeming, confirmIncomingTask == nil else { return }
        guard let invite = pendingIncomingInvite, let client,
              let key = (try? UuidV7Identifier.mint())?.description else {
            incomingPhase = .failed
            return
        }
        let opId = incomingOperationId
        incomingPhase = .redeeming
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.incomingOperationId == opId {
                    self.confirmIncomingTask = nil
                }
            }
            switch invite {
            case let .workspace(code):
                let result = await client.redeemWorkspaceInvite(code: code, idempotencyKey: key)
                guard self.incomingOperationId == opId, !Task.isCancelled else { return }
                switch result {
                case let .success(redeemed):
                    self.incomingPhase = .joined(organisationId: redeemed.organisationId)
                    onJoined(redeemed.organisationId)
                case .failure(.notFound), .failure(.expired), .failure(.revoked):
                    self.incomingPhase = .gone
                case .failure:
                    self.incomingPhase = .failed
                }
            case let .organisation(_, _, token):
                let result = await client.acceptOrganisationInvitation(token: token, idempotencyKey: key)
                guard self.incomingOperationId == opId, !Task.isCancelled else { return }
                switch result {
                case let .success(accepted):
                    self.incomingPhase = .joined(organisationId: accepted.organisationId)
                    onJoined(accepted.organisationId)
                case .failure(.notFound), .failure(.expired), .failure(.revoked):
                    self.incomingPhase = .gone
                case .failure:
                    self.incomingPhase = .failed
                }
            }
        }
        confirmIncomingTask = task
        await task.value
    }

    func dismissIncomingInvite() {
        incomingOperationId = UUID()
        incomingPreviewTask?.cancel()
        incomingPreviewTask = nil
        confirmIncomingTask?.cancel()
        confirmIncomingTask = nil
        pendingIncomingInvite = nil
        incomingPhase = .idle
    }
}
