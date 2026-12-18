import SwiftUI
import KoderaClient

/// Preview & explicit Redeem/Accept sheet for incoming invite Universal Links (`B14`).
/// Rendered whenever signed in — including when the member has no organisation yet.
@MainActor
struct IncomingInviteSheet: View {
    @ObservedObject var controller: InvitationsController
    let onConfirm: () async -> Void
    let onDismiss: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("invite.incoming_title", comment: ""),
            onDismiss: onDismiss
        ) {
            switch controller.incomingPhase {
            case .idle, .loading:
                VStack(spacing: KoderaTokens.Space.s3) {
                    ProgressView()
                        .tint(palette.action)
                    Text("invite.incoming_loading")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, KoderaTokens.Space.s6)

            case let .readyWorkspace(preview):
                readyCard(
                    organisationName: preview.organisationName,
                    inviterName: nil,
                    expiresAt: preview.expiresAt,
                    isJoining: controller.isRedeemingIncomingInvite
                )

            case let .readyOrganisation(preview):
                readyCard(
                    organisationName: preview.organisationName,
                    inviterName: preview.inviterDisplayName,
                    expiresAt: preview.expiresAt,
                    isJoining: controller.isRedeemingIncomingInvite
                )

            case .redeeming:
                VStack(spacing: KoderaTokens.Space.s3) {
                    ProgressView()
                        .tint(palette.action)
                    Text("invite.incoming_joining")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, KoderaTokens.Space.s6)

            case .joined:
                KEmptyState(
                    icon: .check,
                    title: Text("invite.incoming_joined_title"),
                    message: Text("invite.incoming_joined_body"),
                    actionLabel: Text("kit.sheet.close"),
                    onAction: onDismiss
                )

            case .gone:
                KEmptyState(
                    icon: .warning,
                    title: Text("invite.incoming_gone_title"),
                    message: Text("invite.incoming_gone_body"),
                    actionLabel: Text("kit.sheet.close"),
                    onAction: onDismiss
                )

            case .failed:
                KEmptyState(
                    icon: .warning,
                    title: Text("invite.incoming_failed_title"),
                    message: Text("invite.incoming_failed_body"),
                    actionLabel: Text("kit.sheet.close"),
                    onAction: onDismiss
                )
            }
        }
    }

    private func readyCard(
        organisationName: String,
        inviterName: String?,
        expiresAt: Date,
        isJoining: Bool
    ) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            KCard {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    Text(verbatim: organisationName)
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                    if let inviterName, !inviterName.isEmpty {
                        Text(verbatim: String.localizedStringWithFormat(
                            NSLocalizedString("invite.incoming_invited_by", comment: ""),
                            inviterName
                        ))
                        .koderaTextStyle(.bodyCompact)
                        .foregroundStyle(palette.ink2)
                    }
                    Text(verbatim: String.localizedStringWithFormat(
                        NSLocalizedString("invite.incoming_expires", comment: ""),
                        expiresAt.formatted(date: .long, time: .omitted)
                    ))
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink3)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            KButton(
                Text("invite.incoming_accept_action"),
                variant: .primary,
                isLoading: isJoining,
                isEnabled: !isJoining,
                fullWidth: true
            ) {
                Task { await onConfirm() }
            }

            KButton(
                Text("invite.incoming_decline_action"),
                variant: .secondary,
                fullWidth: true,
                action: onDismiss
            )
        }
    }
}
