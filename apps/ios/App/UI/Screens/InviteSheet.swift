import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit
import KoderaClient
import KoderaDomain

/// Production Invite sheet (`B14`) strictly gated on live server `canInvite`.
///
/// - Never fabricates a share URL client-side (`docs/mobile/specs/p0-shell.md:139-143`).
/// - Shows Share Link + QR code ONLY when Core returns a valid HTTPS `shareURL`.
/// - When Core returns `{link, code}` without `shareURL`, displays the code explicitly
///   labelled as an invitation code with local-only expiring clipboard copy.
@MainActor
struct InviteSheet: View {
    @ObservedObject var controller: InvitationsController
    let organisationId: String
    let channelId: String?
    let channelName: String?
    let loadedRoomId: String?
    /// Read live from the latest `WorkspaceSnapshot` — never frozen at sheet open!
    let liveCanInvite: Bool
    let liveCanManageWorkspace: Bool
    let onLoad: () -> Void
    let onCreateLink: (_ expiresInHours: Int, _ maxUses: Int) async -> Void
    let onRevokeLink: (_ linkId: String) async -> Void
    let onSendEmail: (_ email: String, _ role: String) async -> Bool
    let onResendEmail: (_ invitationId: String) async -> Void
    let onRevokeEmail: (_ invitationId: String) async -> Void
    let onInviteMemberToChannel: ((_ userId: String) async -> Bool)?
    let onDismiss: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @State private var expiryHours = 168
    @State private var maxUses = 10
    @State private var emailInput = ""
    @State private var memberHandleInput = ""
    @State private var copiedFeedbackKey: String?

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("invite.sheet_title", comment: ""),
            onDismiss: onDismiss
        ) {
            if !liveCanInvite {
                KEmptyState(
                    icon: .warning,
                    title: Text("invite.unavailable_title"),
                    message: Text("invite.unavailable_body")
                )
            } else {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
                    if let channelName {
                        Text(verbatim: "#\(channelName)")
                            .koderaTextStyle(.headline)
                            .foregroundStyle(palette.ink)
                    }

                    if let errorKey = controller.errorKey {
                        KBanner(Text(LocalizedStringKey(errorKey)), tone: .warn)
                    }
                    if let statusKey = controller.statusKey {
                        KBanner(Text(LocalizedStringKey(statusKey)), tone: .ok)
                    }
                    if let copiedFeedbackKey {
                        KBanner(Text(LocalizedStringKey(copiedFeedbackKey)), tone: .info)
                    }

                    workspaceLinkCreationSection
                    if let created = controller.lastCreatedLink,
                       controller.lastCreatedLinkTarget == InvitationsController.InviteLinkTarget(
                           organisationId: organisationId,
                           channelId: channelId
                       ) {
                        createdInviteCard(created)
                    }
                    activeLinksSection

                    if loadedRoomId != nil, onInviteMemberToChannel != nil {
                        channelMemberInviteSection
                    }

                    if liveCanManageWorkspace {
                        organisationEmailSection
                    }
                }
            }
        }
        .onAppear {
            controller.clearTransientFeedback()
            if liveCanInvite { onLoad() }
        }
        .onDisappear {
            controller.clearLastCreatedLink()
        }
    }

    private var workspaceLinkCreationSection: some View {
        KCard {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                Text("invite.create_section_title")
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                Text("invite.create_section_body")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)

                Picker(
                    NSLocalizedString("invite.expiry_label", comment: ""),
                    selection: $expiryHours
                ) {
                    Text("invite.expiry_24h").tag(24)
                    Text("invite.expiry_7d").tag(168)
                    Text("invite.expiry_30d").tag(720)
                }
                .pickerStyle(.segmented)

                Stepper(value: $maxUses, in: 1...100) {
                    Text(verbatim: String.localizedStringWithFormat(
                        NSLocalizedString("invite.max_uses_value", comment: ""),
                        maxUses
                    ))
                    .koderaTextStyle(.bodyCompact)
                    .foregroundStyle(palette.ink)
                }

                KButton(
                    Text("invite.create_link_action"),
                    variant: .primary,
                    isLoading: controller.isMutating,
                    isEnabled: !controller.isMutating,
                    fullWidth: true
                ) {
                    Task { await onCreateLink(expiryHours, maxUses) }
                }
            }
        }
    }

    private func createdInviteCard(_ created: CreatedWorkspaceInviteLink) -> some View {
        KCard {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                if let shareURL = created.shareURL {
                    Text("invite.share_link_label")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                    Text(verbatim: shareURL.absoluteString)
                        .koderaTextStyle(.monoCaption)
                        .foregroundStyle(palette.ink)
                        .padding(KoderaTokens.Space.s3)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))

                    if let qr = Self.qrImage(for: shareURL.absoluteString) {
                        HStack {
                            Spacer(minLength: 0)
                            Image(uiImage: qr)
                                .interpolation(.none)
                                .resizable()
                                .frame(width: 144, height: 144)
                                .padding(KoderaTokens.Space.s2)
                                .background(palette.page, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                                .accessibilityLabel(Text("invite.qr_accessibility"))
                            Spacer(minLength: 0)
                        }
                    }

                    HStack(spacing: KoderaTokens.Space.s2) {
                        KButton(Text("invite.copy_link_action"), variant: .secondary, size: .md, leadingIcon: .copy, fullWidth: true) {
                            InvitationsController.copySecretToLocalClipboard(shareURL.absoluteString)
                            copiedFeedbackKey = "invite.copied_local_notice"
                        }
                        ShareLink(item: shareURL) {
                            HStack(spacing: KoderaTokens.Space.s2) {
                                KIcon(.share, size: .md)
                                Text("invite.share_link_action")
                                    .koderaTextStyle(.callout)
                            }
                            .foregroundStyle(palette.page)
                            .padding(.horizontal, KoderaTokens.Space.s3)
                            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Mobile.Composer.attachSize)
                            .background(palette.ink, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                            .kHitTarget()
                        }
                        .buttonStyle(.plain)
                    }
                } else {
                    // Strict p0-shell compliance: NEVER fabricate a URL or present a bare code as a link.
                    Text("invite.code_only_label")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                    Text(verbatim: created.code)
                        .koderaTextStyle(.monoCaption)
                        .foregroundStyle(palette.ink)
                        .padding(KoderaTokens.Space.s3)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                    Text("invite.code_only_hint")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink3)
                    KButton(Text("invite.copy_code_action"), variant: .primary, leadingIcon: .copy, fullWidth: true) {
                        InvitationsController.copySecretToLocalClipboard(created.code)
                        copiedFeedbackKey = "invite.copied_local_notice"
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var activeLinksSection: some View {
        if !controller.workspaceLinks.isEmpty {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                KSectionHeader(NSLocalizedString("invite.active_links_section", comment: ""))
                ForEach(controller.workspaceLinks) { link in
                    KCard {
                        HStack(spacing: KoderaTokens.Space.s3) {
                            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                                Text(verbatim: String.localizedStringWithFormat(
                                    NSLocalizedString("invite.uses_summary", comment: ""),
                                    link.usesCount,
                                    link.maxUses
                                ))
                                .koderaTextStyle(.bodyCompact)
                                .foregroundStyle(palette.ink)
                                Text(verbatim: link.expiresAt.formatted(date: .abbreviated, time: .shortened))
                                    .koderaTextStyle(.footnote)
                                    .foregroundStyle(palette.ink2)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            KButton(
                                Text("invite.revoke_action"),
                                variant: .destructive,
                                size: .sm,
                                isEnabled: !controller.isMutating
                            ) {
                                Task { await onRevokeLink(link.id) }
                            }
                        }
                    }
                }
            }
        }
    }

    private var channelMemberInviteSection: some View {
        KCard {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                Text("invite.channel_member_section")
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                KTextField(
                    text: $memberHandleInput,
                    accessibilityLabel: Text("invite.channel_member_placeholder"),
                    prompt: Text("invite.channel_member_placeholder"),
                    clearLabel: Text("input.clear"),
                    onClear: { memberHandleInput = "" },
                    submitLabel: .send
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                KButton(
                    Text("invite.send_member_action"),
                    variant: .secondary,
                    isEnabled: !controller.isMutating && !memberHandleInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                    fullWidth: true
                ) {
                    let target = memberHandleInput
                    Task {
                        if let inviteAction = onInviteMemberToChannel, await inviteAction(target) {
                            memberHandleInput = ""
                        }
                    }
                }
            }
        }
    }

    private var organisationEmailSection: some View {
        KCard {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                Text("invite.email_section_title")
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                KTextField(
                    text: $emailInput,
                    accessibilityLabel: Text("invite.email_placeholder"),
                    prompt: Text("invite.email_placeholder"),
                    clearLabel: Text("input.clear"),
                    onClear: { emailInput = "" },
                    submitLabel: .send
                )
                .keyboardType(.emailAddress)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                KButton(
                    Text("invite.send_email_action"),
                    variant: .secondary,
                    isEnabled: !controller.isMutating && !emailInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                    fullWidth: true
                ) {
                    let email = emailInput
                    Task {
                        if await onSendEmail(email, "org_member") {
                            emailInput = ""
                        }
                    }
                }

                if !controller.organisationInvitations.isEmpty {
                    KListDivider()
                    ForEach(controller.organisationInvitations) { inv in
                        HStack(spacing: KoderaTokens.Space.s2) {
                            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                                Text(verbatim: inv.email)
                                    .koderaTextStyle(.bodyCompact)
                                    .foregroundStyle(palette.ink)
                                Text(verbatim: inv.expiresAt.formatted(date: .abbreviated, time: .omitted))
                                    .koderaTextStyle(.caption)
                                    .foregroundStyle(palette.ink2)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            KButton(Text("invite.resend_action"), variant: .secondary, size: .sm, isEnabled: !controller.isMutating) {
                                Task { await onResendEmail(inv.id) }
                            }
                            KButton(Text("invite.revoke_action"), variant: .destructive, size: .sm, isEnabled: !controller.isMutating) {
                                Task { await onRevokeEmail(inv.id) }
                            }
                        }
                    }
                }
            }
        }
    }

    private static func qrImage(for text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 6, y: 6))
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}
