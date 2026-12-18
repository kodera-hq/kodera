import KoderaAuth
import KoderaClient
import SwiftUI

/// Token-derived dimensions for the iPad 3-pane `NavigationSplitView` and Space Rail (`F7`).
enum SpaceRailMetrics {
    /// Fixed 64pt Space Rail width (`KoderaTokens.Mobile.Avatar.xl`).
    static let railWidth: CGFloat = KoderaTokens.Mobile.Avatar.xl
    /// Minimum sidebar column width: 280pt (`264 + 16`).
    static let sidebarMinWidth: CGFloat = KoderaTokens.Space.shellSidebarWidth + KoderaTokens.Space.s4
    /// Ideal sidebar column width: 320pt (`340 - 20`).
    static let sidebarIdealWidth: CGFloat = KoderaTokens.Space.shellDockWidth - KoderaTokens.Space.s5
    /// Maximum sidebar column width: 380pt (`360 + 20`).
    static let sidebarMaxWidth: CGFloat = KoderaTokens.Space.shellDocumentMinWidth + KoderaTokens.Space.s5
    /// Active rail indicator pill width & height.
    static let activePillWidth: CGFloat = KoderaTokens.Space.s1
    static let activePillHeight: CGFloat = KoderaTokens.Mobile.Icon.xl
    /// Square space tile dimension meeting iOS minimum hit-target size (44pt).
    static let tileSize: CGFloat = KoderaTokens.Mobile.Row.member
}

/// Fixed 64pt vertical Space Rail for iPad regular-width 3-pane navigation (`F7`).
/// Orders Community first, then remaining workspaces deterministically, followed by `+ Join a workspace`.
@MainActor
struct SpaceRailView: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale

    let spaces: [KnownSpace]
    let activeSpaceKey: String?
    let onSelectSpace: (KnownSpace) -> Void
    let onAddSpace: (() -> Void)?

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var orderedSpaces: [KnownSpace] {
        orderKnownSpaces(spaces, loopback: AppConfiguration.loopback)
    }

    var body: some View {
        HStack(spacing: 0) {
            VStack(spacing: KoderaTokens.Space.s2) {
                ScrollView(.vertical, showsIndicators: false) {
                    LazyVStack(spacing: KoderaTokens.Space.s2) {
                        ForEach(orderedSpaces, id: \.id) { space in
                            let key = space.spaceKey(loopback: AppConfiguration.loopback)
                            let isActive = key != nil && key == activeSpaceKey
                            SpaceRailTileButton(
                                space: space,
                                isActive: isActive,
                                palette: palette,
                                action: { onSelectSpace(space) }
                            )
                        }
                    }
                    .padding(.vertical, KoderaTokens.Space.s1)
                }

                if let onAddSpace {
                    Rectangle()
                        .fill(palette.borderSoft)
                        .frame(height: KoderaTokens.Mobile.Border.hairline(displayScale: displayScale))
                        .padding(.horizontal, KoderaTokens.Space.s3)

                    Button(action: onAddSpace) {
                        ZStack {
                            RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
                                .fill(palette.surface)
                                .overlay(
                                    RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
                                        .strokeBorder(
                                            palette.borderStrong,
                                            lineWidth: KoderaTokens.Mobile.Border.hairline(displayScale: displayScale)
                                        )
                                )
                            KIcon(.add, size: .md)
                                .foregroundStyle(palette.ink)
                        }
                        .frame(width: SpaceRailMetrics.tileSize, height: SpaceRailMetrics.tileSize)
                        .kHitTarget()
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text("space.join_action"))
                    .accessibilityAddTraits(.isButton)
                }
            }
            .padding(.vertical, KoderaTokens.Space.s3)
            .frame(width: SpaceRailMetrics.railWidth)
            .frame(maxHeight: .infinity)
            .background(palette.sunken.ignoresSafeArea(edges: [.top, .bottom, .leading]))
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("space.rail_label"))

            Rectangle()
                .fill(palette.borderSoft)
                .frame(width: KoderaTokens.Mobile.Border.hairline(displayScale: displayScale))
                .ignoresSafeArea(edges: [.top, .bottom])
        }
    }
}

@MainActor
private struct SpaceRailTileButton: View {
    @Environment(\.displayScale) private var displayScale

    let space: KnownSpace
    let isActive: Bool
    let palette: KoderaTokens.Palette
    let action: () -> Void

    private var accessibilityDescription: String {
        var parts = [space.name]
        if isActive {
            parts.append(NSLocalizedString("space.active_status", comment: ""))
        }
        if space.needsReauth {
            parts.append(NSLocalizedString("space.needs_reauth_status", comment: ""))
        }
        if !isActive, space.lastKnownUnreadCount > 0 {
            parts.append(SpaceAccessibilityFormatter.unreadText(for: space.lastKnownUnreadCount))
        }
        return parts.joined(separator: ", ")
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 0) {
                Capsule(style: .continuous)
                    .fill(isActive ? palette.accentInk : Color.clear)
                    .frame(
                        width: SpaceRailMetrics.activePillWidth,
                        height: isActive ? SpaceRailMetrics.activePillHeight : 0
                    )

                Spacer(minLength: 0)

                ZStack {
                    SpaceAvatarTile(space: space, isActive: isActive, palette: palette)

                    if !isActive, space.lastKnownUnreadCount > 0 {
                        let badgeText = space.lastKnownUnreadCount > 99 ? "99+" : "\(space.lastKnownUnreadCount)"
                        Text(verbatim: badgeText)
                            .koderaTextStyle(.caption)
                            .foregroundStyle(palette.onInverse)
                            .padding(.horizontal, KoderaTokens.Mobile.Badge.padX)
                            .padding(.vertical, KoderaTokens.Mobile.Border.hairline(displayScale: displayScale))
                            .background(palette.action, in: Capsule())
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                    }

                    if space.needsReauth {
                        ZStack {
                            Circle()
                                .fill(palette.warnSoft)
                                .overlay(
                                    Circle().strokeBorder(
                                        palette.sunken,
                                        lineWidth: KoderaTokens.Mobile.Border.hairline(displayScale: displayScale)
                                    )
                                )
                            KIcon(.warning, size: .sm)
                                .foregroundStyle(palette.warn)
                        }
                        .frame(width: KoderaTokens.Mobile.Badge.minSize, height: KoderaTokens.Mobile.Badge.minSize)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    }
                }
                .frame(width: KoderaTokens.Space.s12, height: KoderaTokens.Space.s12)

                Spacer(minLength: 0)
            }
            .padding(.vertical, KoderaTokens.Mobile.Message.compactPadY)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: accessibilityDescription))
        .accessibilityAddTraits(isActive ? [.isButton, .isSelected] : .isButton)
    }
}

@MainActor
struct SpaceAvatarTile: View {
    @Environment(\.displayScale) private var displayScale

    let space: KnownSpace
    let isActive: Bool
    let palette: KoderaTokens.Palette

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
        let borderColor = isActive ? palette.accentInk : palette.borderSoft
        let borderWidth = isActive
            ? KoderaTokens.Mobile.Presence.ringWidth
            : KoderaTokens.Mobile.Border.hairline(displayScale: displayScale)

        if space.isCommunity {
            ZStack {
                shape.fill(palette.surface)
                KMarkTile(size: .sm)
            }
            .frame(width: SpaceRailMetrics.tileSize, height: SpaceRailMetrics.tileSize)
            .overlay(shape.strokeBorder(borderColor, lineWidth: borderWidth))
        } else {
            let tone = KMemberTone.tone(for: space.organisationId)
            let rawInitials = KMemberTone.initials(for: space.name)
            let initials = rawInitials.isEmpty ? String(space.slug.prefix(2)).uppercased() : rawInitials
            ZStack {
                shape.fill(tone.background(in: palette))
                Text(verbatim: initials)
                    .koderaTextStyle(.callout)
                    .foregroundStyle(tone.foreground(in: palette))
                    .lineLimit(1)
            }
            .frame(width: SpaceRailMetrics.tileSize, height: SpaceRailMetrics.tileSize)
            .overlay(shape.strokeBorder(borderColor, lineWidth: borderWidth))
        }
    }
}

enum SpaceAccessibilityFormatter {
    static func unreadText(for count: Int) -> String {
        if count == 1 {
            return NSLocalizedString("space.unread_one", comment: "")
        }
        return String.localizedStringWithFormat(NSLocalizedString("space.unread_many", comment: ""), count)
    }
}

/// Compact space switcher sheet accessible from the workspace menu and blocking/error views
/// so members can always switch spaces or add another workspace on both iPhone and iPad.
@MainActor
struct SpaceSwitcherSheet: View {
    @Environment(\.dismiss) private var dismiss

    let spaces: [KnownSpace]
    let activeSpaceKey: String?
    let onSelectSpace: (KnownSpace) -> Void
    let onAddSpace: (() -> Void)?

    private var orderedSpaces: [KnownSpace] {
        orderKnownSpaces(spaces, loopback: AppConfiguration.loopback)
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("space.switcher_heading", comment: ""),
            onDismiss: { dismiss() }
        ) {
            KListGroup {
                ForEach(Array(orderedSpaces.enumerated()), id: \.element.id) { index, space in
                    if index > 0 { KListDivider() }
                    let isActive = space.spaceKey(loopback: AppConfiguration.loopback) == activeSpaceKey
                    let statusValue: String? = {
                        if isActive { return NSLocalizedString("space.active_status", comment: "") }
                        if space.needsReauth { return NSLocalizedString("space.needs_reauth_status", comment: "") }
                        if space.lastKnownUnreadCount > 0 {
                            return SpaceAccessibilityFormatter.unreadText(for: space.lastKnownUnreadCount)
                        }
                        return nil
                    }()
                    KSettingsRow(
                        title: space.name,
                        value: statusValue,
                        icon: space.needsReauth ? .warning : (isActive ? .check : .chat),
                        accessory: isActive ? .none : .chevron
                    ) {
                        dismiss()
                        onSelectSpace(space)
                    }
                }
                if let onAddSpace {
                    if !orderedSpaces.isEmpty { KListDivider() }
                    KSettingsRow(
                        title: NSLocalizedString("space.join_action", comment: ""),
                        icon: .add,
                        accessory: .chevron
                    ) {
                        dismiss()
                        onAddSpace()
                    }
                }
            }
        }
    }
}

/// `LeaveCallGuard` confirmation sheet shown before switching spaces, adding a space, or
/// accepting an invite into another workspace while a voice/video call is active.
@MainActor
struct LeaveCallGuardSheet: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let pending: PendingSpaceSwitch
    let onConfirm: () -> Void
    let onCancel: () -> Void

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var bodyCopy: String {
        switch pending {
        case .addSpace:
            NSLocalizedString("space.leave_call_add_body", comment: "")
        case .switchSpace, .incomingInvite:
            String.localizedStringWithFormat(
                NSLocalizedString("space.leave_call_body", comment: ""),
                pending.targetDisplayName
            )
        }
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("space.leave_call_title", comment: ""),
            onDismiss: onCancel
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                Text(verbatim: bodyCopy)
                .koderaTextStyle(.body)
                .foregroundStyle(palette.ink2)
                .fixedSize(horizontal: false, vertical: true)

                VStack(spacing: KoderaTokens.Space.s2) {
                    KButton(
                        Text("space.leave_call_confirm"),
                        variant: .destructive,
                        fullWidth: true,
                        action: onConfirm
                    )
                    KButton(
                        Text("space.leave_call_cancel"),
                        variant: .secondary,
                        fullWidth: true,
                        action: onCancel
                    )
                }
            }
        }
    }
}

/// Re-authentication prompt when switching to a known dedicated-realm space whose grant expired
/// or was cleared locally.
@MainActor
struct SpaceReauthSheet: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let space: KnownSpace
    let isBusy: Bool
    let noticeKey: String?
    let onSignIn: () -> Void
    let onCancel: () -> Void

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        KSheetContainer(
            title: String.localizedStringWithFormat(
                NSLocalizedString("space.reauth_title", comment: ""),
                space.name
            ),
            onDismiss: onCancel
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                Text("space.reauth_body")
                    .koderaTextStyle(.body)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)

                if let noticeKey {
                    KBanner(NSLocalizedString(noticeKey, comment: ""), tone: .warn, announcesOnAppear: true)
                }

                VStack(spacing: KoderaTokens.Space.s2) {
                    KButton(
                        Text("signin.action"),
                        variant: .primary,
                        isEnabled: !isBusy,
                        fullWidth: true,
                        action: onSignIn
                    )
                    KButton(
                        Text("space.reauth_cancel"),
                        variant: .secondary,
                        fullWidth: true,
                        action: onCancel
                    )
                }
            }
        }
    }
}

/// Modal sheet for discovering and signing into an additional workspace while already signed in.
/// Cancelling cancels ONLY the additional sign-in attempt and keeps the active workspace untouched.
@MainActor
struct AddSpaceSheet: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @ObservedObject var session: AppSessionModel
    @StateObject private var entryModel: OrganisationEntryModel

    init(session: AppSessionModel) {
        self.session = session
        _entryModel = StateObject(wrappedValue: OrganisationEntryModel(configuration: session.configuration))
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("space.join_action", comment: ""),
            onDismiss: handleDismiss
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                KTextField(
                    text: $entryModel.slugInput,
                    accessibilityLabel: Text("organisation.label"),
                    prompt: Text("organisation.placeholder"),
                    clearLabel: Text("input.clear"),
                    onClear: { entryModel.reset() },
                    submitLabel: .search
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(session.isAddingSpace)

                KButton(
                    Text(entryModel.isLoading ? "discovery.cancel" : "discovery.action"),
                    variant: .secondary,
                    isEnabled: entryModel.isLoading || (entryModel.canSubmitSearch && !session.isAddingSpace),
                    fullWidth: true
                ) {
                    if entryModel.isLoading {
                        entryModel.cancelLookup()
                    } else {
                        entryModel.lookup()
                    }
                }

                if entryModel.presentation != .ready {
                    Text(LocalizedStringKey(entryModel.messageKey))
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(entryModel.isSearchFailure ? palette.badInk : palette.ink2)
                }

                if !entryModel.candidates.isEmpty {
                    KListGroup {
                        ForEach(Array(entryModel.candidates.enumerated()), id: \.element.organisationId) { index, candidate in
                            if index > 0 { KListDivider() }
                            KSettingsRow(
                                title: candidate.displayName,
                                value: candidate.organisationSlug,
                                accessory: .chevron
                            ) {
                                entryModel.select(organisationId: candidate.organisationId)
                            }
                        }
                    }
                }

                if let selected = entryModel.selected {
                    KCard {
                        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                            Text(verbatim: selected.displayName)
                                .koderaTextStyle(.headline)
                                .foregroundStyle(palette.ink)
                            if session.isAddingSpace {
                                KButton(
                                    Text("space.reauth_cancel"),
                                    variant: .secondary,
                                    fullWidth: true,
                                    action: session.cancelAdditionalSignIn
                                )
                            } else {
                                KButton(
                                    Text("signin.action"),
                                    variant: .primary,
                                    isEnabled: session.configuration.signIn != nil,
                                    fullWidth: true
                                ) {
                                    session.signInAdditionalSpace(
                                        issuer: selected.issuer,
                                        organisationId: selected.organisationId,
                                        organisationSlug: selected.organisationSlug
                                    )
                                }
                            }
                        }
                    }
                }

                if let noticeKey = session.addSpaceNoticeKey {
                    KBanner(NSLocalizedString(noticeKey, comment: ""), tone: .warn, announcesOnAppear: true)
                }
            }
        }
        .onAppear { entryModel.activate() }
        .onDisappear {
            entryModel.cancelLookup()
            entryModel.deactivate()
            if session.isAddingSpace {
                session.cancelAdditionalSignIn()
            }
        }
    }

    private func handleDismiss() {
        entryModel.cancelLookup()
        if session.isAddingSpace {
            session.cancelAdditionalSignIn()
        }
        session.isPresentingAddSpaceSheet = false
    }
}

/// Empty detail pane shown on iPad regular-width split view before a conversation is selected.
@MainActor
struct SplitViewEmptyDetailView: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        KEmptyState(
            icon: .chat,
            title: Text("split_view.empty_title"),
            message: Text("split_view.empty_body")
        )
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.page.ignoresSafeArea())
    }
}
