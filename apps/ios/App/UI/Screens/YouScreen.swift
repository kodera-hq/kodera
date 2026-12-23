import SwiftUI
import KoderaClient

struct YouScreen: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @AppStorage(ThemePreference.storageKey) private var themePreference: ThemePreference = .defaultPreference
    @State private var showsAppearance = false
    @State private var showsAccountDeletion = false
    @State private var presentedNotifications: NotificationsInboxActions? = nil
    @State private var presentedBlockedUsers: BlockedUsersActions? = nil

    let member: OrganisationChannelsLoader.Member
    let hasLoadedWorkspace: Bool
    let workspaceSignOutNotice: String?
    let onReloadMember: () -> Void
    let onCheckMemberAgain: () -> Void
    let onSignOutWorkspace: () -> Void
    let onSignOut: () -> Void
    var onRequestAccountDeletion: ((String?, UUID) async -> Result<AccountDeletionReceipt, CoreSafetyError>)? = nil
    var notificationsActions: NotificationsInboxActions? = nil
    var blockedUsersActions: BlockedUsersActions? = nil
#if DEBUG
    var onOpenDiagnostics: (() -> Void)? = nil
    var onOpenKeyBackup: (() -> Void)? = nil
#endif

    static func isKeyBackupEntryEnabled(
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate()
    ) -> Bool {
        #if DEBUG
        return featureGate.isEnabled
        #else
        _ = featureGate
        return false
        #endif
    }

    private var palette: KoderaTokens.Palette { kodera.resolvedPalette(for: colorScheme) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                ForEach(ProfileLayout.current, id: \.self) { section in
                    switch section {
                    case .title:
                        Text("session.title")
                            .font(NativeTypography.title)
                            .fixedSize(horizontal: false, vertical: true)
                            .accessibilityAddTraits(.isHeader)
                    case .member:
                        memberCard
                    case .preferences:
                        preferencesGroup
                    case .signOut:
                        accountGroup
                    case .diagnostics:
#if DEBUG
                        if let onOpenDiagnostics {
                            KListGroup {
                                KSettingsRow(
                                    title: NSLocalizedString("diagnostics.open", comment: "Developer diagnostics entry"),
                                    accessory: .chevron,
                                    action: onOpenDiagnostics
                                )
                            }
                        }
#else
                        EmptyView()
#endif
                    }
                }
            }
            .foregroundStyle(palette.ink)
            .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth, alignment: .leading)
            .padding(.horizontal, KoderaTokens.Space.s5)
            .padding(.vertical, KoderaTokens.Space.s4)
            .frame(maxWidth: .infinity)
        }
        .background(palette.page.ignoresSafeArea())
        .sheet(isPresented: $showsAppearance) {
            AppearanceScreen()
        }
        .sheet(isPresented: $showsAccountDeletion) {
            if let onRequestAccountDeletion {
                AccountDeletionSheet(onSubmit: onRequestAccountDeletion, onDismiss: { showsAccountDeletion = false })
            }
        }
        .sheet(item: $presentedNotifications) { actions in
            NotificationsInboxSheet(actions: actions, onDismiss: { presentedNotifications = nil })
                .id(actions.generation)
        }
        .sheet(item: $presentedBlockedUsers) { actions in
            BlockedUsersSheet(actions: actions, onDismiss: { presentedBlockedUsers = nil })
                .id(actions.generation)
        }
    }

    private var memberCard: some View {
        KCard {
            switch member {
            case .loading:
                KSkeleton(width: KoderaTokens.Mobile.Avatar.xl, height: KoderaTokens.Mobile.Avatar.xl,
                          cornerRadius: KoderaTokens.Radius.full)
                Text("session.loading")
                    .font(NativeTypography.body)
                    .fixedSize(horizontal: false, vertical: true)
            case let .loaded(name, organisation):
                identity(name: name, organisation: organisation)
            case .unavailable(.coreUnavailable):
                KBanner(Text("session.core_unavailable"), tone: .warn)
                KButton(Text("session.retry"), variant: .secondary, fullWidth: true, action: onReloadMember)
            case .unavailable(.noOrganisationYet):
                KBanner(Text("session.no_organisation"), tone: .info)
                KButton(Text("session.check_again"), variant: .secondary, fullWidth: true, action: onCheckMemberAgain)
                    .accessibilityHint(Text("session.check_again_hint"))
            }
        }
    }

    private func identity(name: String, organisation: String?) -> some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s3))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s3))
        return layout {
            KAvatar(name: name, identity: name, size: .xl, isDecorative: true)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: name)
                    .koderaTextStyle(.headline)
                if let organisation {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                        Text("session.organisation")
                            .koderaTextStyle(.caption)
                        Text(verbatim: organisation)
                            .koderaTextStyle(.footnote)
                    }
                    .foregroundStyle(palette.ink2)
                    .accessibilityElement(children: .combine)
                }
            }
            .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var preferencesGroup: some View {
        KListGroup(header: NSLocalizedString("you.preferences", comment: "Preferences section")) {
            if let notificationsActions {
                KSettingsRow(title: String(localized: "notifications.title"), accessory: .chevron) {
                    presentedNotifications = notificationsActions
                }
                KListDivider()
            }
            if let blockedUsersActions {
                KSettingsRow(title: String(localized: "safety.blocked.title"), accessory: .chevron) {
                    presentedBlockedUsers = blockedUsersActions
                }
                .accessibilityHint(Text("safety.blocked.hint"))
                KListDivider()
            }
            KSettingsRow(
                title: NSLocalizedString("appearance.title", comment: "Appearance settings"),
                value: NSLocalizedString(themePreference.displayLabelKey, comment: "Selected theme"),
                icon: .settings,
                accessory: .chevron
            ) {
                showsAppearance = true
            }
#if DEBUG
            if let onOpenKeyBackup {
                KListDivider()
                KSettingsRow(
                    title: NSLocalizedString("backup.entry.title", comment: "Key backup and recovery entry"),
                    icon: .lock,
                    accessory: .chevron,
                    action: onOpenKeyBackup
                )
            }
#endif
        }
    }

    private var accountGroup: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            KListGroup(header: NSLocalizedString("you.workspace_account", comment: "Workspace and account section")) {
                if let workspaceSignOutRow {
                    workspaceSignOutRow
                    KListDivider()
                }
                signOutRow
                    .accessibilityHint(Text("session.sign_out_hint"))
                if onRequestAccountDeletion != nil {
                    KListDivider()
                    KSettingsRow(title: String(localized: "safety.delete.title"), role: .destructive) {
                        showsAccountDeletion = true
                    }
                    .accessibilityHint(Text("safety.delete.hint"))
                }
            }
            if hasLoadedWorkspace, let workspaceSignOutNotice {
                KBanner(
                    Text(LocalizedStringKey(workspaceSignOutNotice)),
                    tone: .info,
                    announcementText: NSLocalizedString(workspaceSignOutNotice, comment: "Workspace sign-out notice"),
                    announcesOnAppear: true
                )
            }
        }
    }

    var workspaceSignOutRow: KSettingsRow? {
        guard hasLoadedWorkspace else { return nil }
        return KSettingsRow(
            title: NSLocalizedString("session.workspace_sign_out", comment: "Sign out of the active workspace"),
            role: .destructive,
            action: onSignOutWorkspace
        )
    }

    var signOutRow: KSettingsRow {
        KSettingsRow(
            title: NSLocalizedString("session.sign_out_all_workspaces", comment: "Sign out everywhere"),
            role: .destructive,
            action: onSignOut
        )
    }
}
