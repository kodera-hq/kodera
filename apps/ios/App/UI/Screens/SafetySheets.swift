import KoderaClient
import SwiftUI

/// Scoped to the conversation destination. A sender without a verified Core membership has no action.
struct SafetyReportActions: Sendable {
    let revision: UInt64
    let submission: @MainActor @Sendable (MatrixTimelineMessage) ->
        (@MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>)?
    let prepare: (@MainActor @Sendable (MatrixTimelineMessage) -> Void)?

    init(
        revision: UInt64 = 0,
        submission: @escaping @MainActor @Sendable (MatrixTimelineMessage) ->
            (@MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>)?,
        prepare: (@MainActor @Sendable (MatrixTimelineMessage) -> Void)? = nil
    ) {
        self.revision = revision
        self.submission = submission
        self.prepare = prepare
    }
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
