import SwiftUI

struct WorkspaceMenuSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let workspaceName: String
    let channelCount: Int?
    let canRetryChannels: Bool
    let isWorkspaceLoaded: Bool
    let onRefresh: () -> Void
    let onOpenProximity: () -> Void
    let onSignOutWorkspace: () -> Void
    var canInvite: Bool = false
    var onOpenInvite: (() -> Void)? = nil
    var onOpenSearch: (() -> Void)? = nil

    var body: some View {
        KSheetContainer(title: NSLocalizedString("workspace.menu_title", comment: ""), onDismiss: { dismiss() }) {
            workspaceCard
            KListGroup {
                if let onOpenSearch {
                    KSettingsRow(
                        title: NSLocalizedString("search.workspace_title", comment: ""),
                        icon: .search,
                        accessory: .chevron
                    ) {
                        dismiss()
                        onOpenSearch()
                    }
                    KListDivider()
                }
                if canInvite, let onOpenInvite {
                    KSettingsRow(
                        title: NSLocalizedString("invite.open_action", comment: ""),
                        icon: .personPlus,
                        accessory: .chevron
                    ) {
                        dismiss()
                        onOpenInvite()
                    }
                    KListDivider()
                }
                KSettingsRow(
                    title: NSLocalizedString("workspace.refresh", comment: ""),
                    icon: .refresh,
                    isEnabled: canRetryChannels
                ) {
                    onRefresh()
                    dismiss()
                }
                KListDivider()
                KSettingsRow(
                    title: NSLocalizedString("workspace.proximity_card_title", comment: ""),
                    icon: .aroundMe,
                    accessory: .chevron
                ) {
                    onOpenProximity()
                    dismiss()
                }
                if isWorkspaceLoaded {
                    KListDivider()
                    KSettingsRow(
                        title: NSLocalizedString("session.workspace_sign_out", comment: ""),
                        role: .destructive
                    ) {
                        onSignOutWorkspace()
                        dismiss()
                    }
                }
            }
        }
    }

    private var workspaceCard: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        return KCard {
            HStack(alignment: .top, spacing: KoderaTokens.Space.s3) {
                KMarkTile(size: .md)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text(verbatim: workspaceName)
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                        .accessibilityAddTraits(.isHeader)
                    if let channelSummary {
                        Text(verbatim: channelSummary)
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                    }
                }
                .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    var channelSummary: String? {
        guard let channelCount else { return nil }
        return switch channelCount {
        case 0: NSLocalizedString("workspace.channel_count_zero", comment: "")
        case 1: NSLocalizedString("workspace.channel_count_one", comment: "")
        default: String.localizedStringWithFormat(NSLocalizedString("workspace.channel_count_many", comment: ""), channelCount)
        }
    }
}
