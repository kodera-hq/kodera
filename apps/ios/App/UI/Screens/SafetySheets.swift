import KoderaClient
import SwiftUI

/// Scoped to the conversation destination. A sender without a verified Core membership has no action.
struct SafetyReportActions: Sendable {
    let revision: UInt64
    let submission: @MainActor @Sendable (MatrixTimelineMessage) ->
        (@MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>)?
    let prepare: (@MainActor @Sendable (MatrixTimelineMessage) -> Void)?
    let block: @MainActor @Sendable (MatrixTimelineMessage) ->
        (@MainActor @Sendable (UUID) async -> Result<BlockedMemberRecord, CoreSafetyError>)?

    init(
        revision: UInt64 = 0,
        submission: @escaping @MainActor @Sendable (MatrixTimelineMessage) ->
            (@MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>)?,
        prepare: (@MainActor @Sendable (MatrixTimelineMessage) -> Void)? = nil,
        block: @escaping @MainActor @Sendable (MatrixTimelineMessage) ->
            (@MainActor @Sendable (UUID) async -> Result<BlockedMemberRecord, CoreSafetyError>)? = { _ in nil }
    ) {
        self.revision = revision
        self.submission = submission
        self.prepare = prepare
        self.block = block
    }
}

/// Belongs to the session and organisation it was offered for; see `AppSessionModel.blockedUsersActions`.
struct BlockedUsersActions: Identifiable {
    let id = UUID()
    let generation: UInt64
    let controller: BlockedMembersController
    let refresh: @MainActor () async -> Void
    let unblock: @MainActor (UUID) async -> Result<Void, CoreSafetyError>
    /// What the member is called in this workspace, when it is known.
    let name: @MainActor (BlockedMemberRecord) -> String?
}

private struct SafetyReportActionsKey: EnvironmentKey {
    static let defaultValue: SafetyReportActions? = nil
}

extension EnvironmentValues {
    var safetyReportActions: SafetyReportActions? {
        get { self[SafetyReportActionsKey.self] }
        set { self[SafetyReportActionsKey.self] = newValue }
    }
}

/// A submission keeps both its body and its key until this sheet is closed. Retrying cannot create
/// another request after an accepted response was lost on the way back to this device.
struct AccountDeletionSheet: View {
    let onSubmit: (String?, UUID) async -> Result<AccountDeletionReceipt, CoreSafetyError>
    let onDismiss: () -> Void
    @State private var reason = ""
    @State private var confirmed = false
    @State private var idempotencyKey = UUID()
    @State private var attempted = false
    @State private var submitting = false
    @State private var error: CoreSafetyError?
    @State private var submittedReason: String?

    private var trimmedReason: String { reason.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        KSheetContainer(title: String(localized: "safety.delete.title"), onDismiss: submitting ? nil : onDismiss) {
            KCard {
                Text("safety.delete.warning")
                    .font(NativeTypography.body)
                TextField("safety.delete.reason", text: $reason, axis: .vertical)
                    .font(NativeTypography.body)
                    .disabled(attempted)
                Text("safety.reason.limit")
                    .font(NativeTypography.caption)
                Toggle("safety.delete.confirm", isOn: $confirmed)
                    .font(NativeTypography.body)
                    .disabled(attempted)
            }
            if let error { SafetyErrorBanner(error: error) }
            if let error, !error.isRetryable {
                KButton(Text("kit.sheet.close"), fullWidth: true, action: onDismiss)
            } else {
                KButton(error == nil ? Text("safety.delete.title") : Text("session.retry"), variant: .destructive,
                        isLoading: submitting, isEnabled: !submitting && confirmed
                            && (submittedReason ?? trimmedReason).unicodeScalars.count <= 500,
                        fullWidth: true) {
                    if !attempted { submittedReason = trimmedReason }
                    error = nil
                    attempted = true
                    submitting = true
                }
            }
        }
        .kSheetChrome(detents: [.large])
        .interactiveDismissDisabled(submitting)
        .task(id: submitting) {
            guard submitting, let submittedReason else { return }
            let result = await onSubmit(submittedReason.isEmpty ? nil : submittedReason, idempotencyKey)
            guard !Task.isCancelled else { return }
            submitting = false
            switch result {
            case .success: onDismiss()
            case let .failure(failure): error = failure
            }
        }
    }
}

struct ReportMessageSheet: View {
    let onSubmit: (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>
    let onDismiss: () -> Void
    @State private var reason: Reason = .spam
    @State private var note = ""
    @State private var idempotencyKey = UUID()
    @State private var attempted = false
    @State private var submitting = false
    @State private var error: CoreSafetyError?
    @State private var sent = false

    private enum Reason: String, CaseIterable {
        case spam, harassment, inappropriate, other
        var title: String {
            switch self {
            case .spam: String(localized: "safety.report.spam")
            case .harassment: String(localized: "safety.report.harassment")
            case .inappropriate: String(localized: "safety.report.inappropriate")
            case .other: String(localized: "safety.report.other")
            }
        }
    }

    @State private var submittedReason: String?
    private var trimmedNote: String { note.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var reportReason: String {
        trimmedNote.isEmpty ? reason.title : reason.title + ": " + trimmedNote
    }

    var body: some View {
        KSheetContainer(title: String(localized: "safety.report.title"), onDismiss: submitting ? nil : onDismiss) {
            if sent {
                KBanner(Text("safety.report.sent"), tone: .info)
            } else {
                KCard {
                    Picker("safety.report.reason", selection: $reason) {
                        ForEach(Reason.allCases, id: \.self) { item in
                            Text(verbatim: item.title).tag(item)
                        }
                    }
                    .font(NativeTypography.body)
                    TextField("safety.report.note", text: $note, axis: .vertical)
                        .font(NativeTypography.body)
                    Text("safety.reason.limit")
                        .font(NativeTypography.caption)
                }
                .disabled(attempted)
                if let error { SafetyErrorBanner(error: error) }
                if let error, !error.isRetryable {
                    KButton(Text("kit.sheet.close"), fullWidth: true, action: onDismiss)
                } else {
                    KButton(error == nil ? Text("safety.report.submit") : Text("session.retry"),
                            isLoading: submitting, isEnabled: !submitting
                                && (submittedReason ?? reportReason).unicodeScalars.count <= 500
                                && (attempted || reason != .other || !trimmedNote.isEmpty), fullWidth: true) {
                        if !attempted { submittedReason = reportReason }
                        error = nil
                        attempted = true
                        submitting = true
                    }
                }
            }
        }
        .kSheetChrome(detents: [.large])
        .interactiveDismissDisabled(submitting)
        .task(id: submitting) {
            guard submitting, let submittedReason else { return }
            let result = await onSubmit(submittedReason, idempotencyKey)
            guard !Task.isCancelled else { return }
            submitting = false
            switch result {
            case .success: sent = true
            case let .failure(failure): error = failure
            }
        }
    }
}

/// Confirms a block. The key is kept until the sheet closes, so trying again repeats the same request.
struct BlockUserSheet: View {
    let name: String
    let onSubmit: (UUID) async -> Result<BlockedMemberRecord, CoreSafetyError>
    let onDismiss: () -> Void
    @State private var idempotencyKey = UUID()
    @State private var submitting = false
    @State private var error: CoreSafetyError?

    var body: some View {
        KSheetContainer(title: String(localized: "safety.block.title"), onDismiss: submitting ? nil : onDismiss) {
            KCard {
                Text(verbatim: name)
                    .font(NativeTypography.emphasis)
                Text("safety.block.explanation")
                    .font(NativeTypography.body)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let error { SafetyErrorBanner(error: error) }
            if let error, !error.isRetryable {
                KButton(Text("kit.sheet.close"), fullWidth: true, action: onDismiss)
            } else {
                KButton(error == nil ? Text("safety.block.title") : Text("session.retry"), variant: .destructive,
                        isLoading: submitting, isEnabled: !submitting, fullWidth: true) {
                    error = nil
                    submitting = true
                }
            }
        }
        .kSheetChrome(detents: [.medium, .large])
        .interactiveDismissDisabled(submitting)
        .task(id: submitting) {
            guard submitting else { return }
            let result = await onSubmit(idempotencyKey)
            // The message goes with the block, and this sheet with the message: say it before checking for that.
            if case .success = result { ChannelConversationModel.postAnnouncement("safety.block.done") }
            guard !Task.isCancelled else { return }
            submitting = false
            switch result {
            case .success: onDismiss()
            case let .failure(failure): error = failure
            }
        }
    }
}

/// The members blocked in the current workspace, each with a way to unblock them.
struct BlockedUsersSheet: View {
    @ObservedObject var controller: BlockedMembersController
    let actions: BlockedUsersActions
    let onDismiss: () -> Void
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var refreshing = true
    @State private var unblocking: UUID?
    @State private var error: CoreSafetyError?

    init(actions: BlockedUsersActions, onDismiss: @escaping () -> Void) {
        self.controller = actions.controller
        self.actions = actions
        self.onDismiss = onDismiss
    }

    private var loadFailed: Bool {
        if case .failed = controller.loadState { return !refreshing }
        return false
    }

    var body: some View {
        KSheetContainer(title: String(localized: "safety.blocked.title"),
                        onDismiss: unblocking == nil ? onDismiss : nil) {
            if let error { SafetyErrorBanner(error: error) }
            if !controller.members.isEmpty {
                KListGroup(footer: String(localized: "safety.blocked.footer")) {
                    ForEach(Array(controller.members.enumerated()), id: \.element.membershipId) { index, record in
                        if index > 0 { KListDivider() }
                        row(record)
                    }
                }
            } else if controller.loadState == .loaded, !refreshing {
                KEmptyState(icon: .person, title: Text("safety.blocked.empty_title"),
                            message: Text("safety.blocked.empty_message"))
            }
            if refreshing {
                ProgressView { Text("safety.blocked.loading").font(NativeTypography.body) }
                    .frame(maxWidth: .infinity)
            } else if loadFailed {
                KBanner(String(localized: "safety.blocked.load_failed"), tone: .warn, announcesOnAppear: true)
                KButton(Text("session.retry"), variant: .secondary, isEnabled: unblocking == nil, fullWidth: true) {
                    refreshing = true
                }
            }
        }
        .kSheetChrome(detents: [.large])
        .interactiveDismissDisabled(unblocking != nil)
        .task(id: refreshing) {
            guard refreshing else { return }
            await actions.refresh()
            guard !Task.isCancelled else { return }
            refreshing = false
        }
        .task(id: unblocking) {
            guard let membershipId = unblocking else { return }
            let result = await actions.unblock(membershipId)
            guard !Task.isCancelled else { return }
            unblocking = nil
            switch result {
            case .success: ChannelConversationModel.postAnnouncement("safety.blocked.unblocked")
            case let .failure(failure): error = failure
            }
        }
    }

    /// Several members can be without a name: the end of the membership ID tells them apart. Its start is a
    /// timestamp, the same for memberships created within about a minute.
    static func unnamedLabel(for membershipId: UUID) -> String {
        String(localized: "safety.blocked.unnamed") + " (\(membershipId.uuidString.lowercased().suffix(8)))"
    }

    private func row(_ record: BlockedMemberRecord) -> some View {
        let name = actions.name(record) ?? Self.unnamedLabel(for: record.membershipId)
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s3))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s3))
        return layout {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: name)
                    .font(NativeTypography.emphasis)
                Text(verbatim: String(localized: "safety.blocked.since") + " "
                    + record.createdAt.formatted(date: .abbreviated, time: .omitted))
                    .font(NativeTypography.caption)
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            KButton(Text("safety.blocked.unblock"), variant: .secondary, size: .sm,
                    isLoading: unblocking == record.membershipId, isEnabled: unblocking == nil) {
                error = nil
                unblocking = record.membershipId
            }
            .accessibilityLabel(Text(verbatim: String(localized: "safety.blocked.unblock") + " " + name))
        }
        .padding(KoderaTokens.Space.s4)
    }
}

private struct SafetyErrorBanner: View {
    let error: CoreSafetyError

    var body: some View {
        switch error {
        case .signedOutNotWiped: KBanner(Text("session.not_wiped"), tone: .warn)
        case .signedOut: KBanner(Text("safety.error.signed_out"), tone: .warn)
        case .forbidden: KBanner(Text("safety.error.forbidden"), tone: .warn)
        case .conflict, .rejected: KBanner(Text("safety.error.refused"), tone: .warn)
        case .invalidInput: KBanner(Text("safety.error.input"), tone: .warn)
        case .protocolViolation: KBanner(Text("safety.error.response"), tone: .warn)
        case .notFound: KBanner(Text("safety.error.missing"), tone: .warn)
        case .unavailable, .identityUnavailable, .transport: KBanner(Text("safety.error.unavailable"), tone: .warn)
        }
    }
}
