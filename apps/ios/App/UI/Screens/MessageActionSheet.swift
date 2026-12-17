import KoderaClient
import KoderaDomain
import SwiftUI
import UIKit

struct MessageActionSheet: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.safetyReportActions) private var safetyReportActions
    @State private var activeReport: ReportDraft?

    private struct ReportDraft: Identifiable {
        let id = UUID()
        let submission: @MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>
    }

    let message: MatrixTimelineMessage
    let channelName: String
    let canReact: Bool
    let onSelectEmoji: (String) -> Void
    let onReply: (() -> Void)?
    let onCopyText: (() -> Void)?
    let onDismiss: () -> Void
    var onReport: (() -> Void)? = nil

    static func copyAction(for message: MatrixTimelineMessage, onCopied: @escaping () -> Void) -> (() -> Void)? {
        guard !message.isRedacted, message.deliveryStatus != .failed, !message.body.isEmpty else { return nil }
        return {
            UIPasteboard.general.string = message.body
            onCopied()
        }
    }

    var body: some View {
        let submission = safetyReportActions?.submission(message)
        let onReport: (() -> Void)? = self.onReport ?? submission.map { submit in
            { activeReport = ReportDraft(submission: submit) }
        }
        KSheetContainer(title: String(localized: "conversation.message_actions"), onDismiss: onDismiss) {
            if canReact {
                quickReactions
            }
            KListGroup {
                if let onReply {
                    KSettingsRow(title: String(localized: "conversation.reply_action"), icon: .reply) {
                        onReply()
                        onDismiss()
                    }
                    KListDivider()
                }
                if let onCopyText {
                    KSettingsRow(title: String(localized: "conversation.copy_action"), icon: .copy) {
                        onCopyText()
                        onDismiss()
                    }
                    KListDivider()
                }
                ShareLink(item: ChannelConversationModel.shareableText(for: message, channelName: channelName)) {
                    KSettingsRow(title: String(localized: "conversation.share_action"), icon: .share)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                if let onReport {
                    KListDivider()
                    KSettingsRow(title: String(localized: "safety.report.title"), role: .destructive) {
                        onReport()
                        if self.onReport != nil { onDismiss() }
                    }
                }
            }
        }
        .kSheetChrome(detents: [.medium, .large])
        .onAppear { safetyReportActions?.prepare?(message) }
        .sheet(item: $activeReport, onDismiss: onDismiss) { draft in
            ReportMessageSheet(onSubmit: draft.submission, onDismiss: { activeReport = nil })
        }
    }

    private var quickReactions: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: KoderaTokens.Space.s2) {
                ForEach(ReactionKeyValidator.quickPalette, id: \.self) { emoji in
                    Button {
                        onSelectEmoji(emoji)
                        onDismiss()
                    } label: {
                        Text(verbatim: emoji)
                            .koderaTextStyle(.headline)
                            .padding(.horizontal, KoderaTokens.Space.s2)
                            .kHitTarget()
                            .background(palette.muted, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text(verbatim: emoji))
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("conversation.react_action"))
    }
}
