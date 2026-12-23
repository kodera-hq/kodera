import SwiftUI
import UIKit
import KoderaAuth
import KoderaClient
import KoderaDomain

/// The signed-in workspace shell: channels, direct messages, `#proximity`, and the member's profile.
@MainActor
struct SignedInView: View {
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.locale) private var locale
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @State private var lastAnnouncement: String? = nil
    @State private var isShowingWorkspaceSearch = false
    @State private var activeInviteTarget: InviteTarget? = nil
#if DEBUG
    @State private var isShowingDiagnostics = false
    @State private var presentedKeyBackup: KeyBackupModel? = nil
#endif
    @ObservedObject var session: AppSessionModel
    @ObservedObject private var router: AppRouter
    @ObservedObject private var voiceCallSession: VoiceCallSession
    @ObservedObject private var invitationsController: InvitationsController
    @ObservedObject private var directMessagesController: DirectMessagesController
    @ObservedObject private var workspaceSearchCache: WorkspaceSearchCache

    private struct InviteTarget: Equatable, Identifiable {
        let organisationId: String
        let channelId: String?
        let channelName: String?
        let roomId: String?
        var id: String { "\(organisationId):\(channelId ?? "workspace")" }
    }

    init(session: AppSessionModel) {
        self.session = session
        self.router = session.router
        self.voiceCallSession = session.voiceCallSession
        self.invitationsController = session.invitationsController
        self.directMessagesController = session.directMessagesController
        self.workspaceSearchCache = session.workspaceSearchCache
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        ZStack {
            if !session.showsWorkspaceShell {
                BlockingStateContainer(member: session.member, workspace: session.workspace,
                                       readAttemptID: session.readAttemptID,
                                       onRetry: session.retryChannels, onRetrySlow: session.retrySlowChannels,
                                       onSignOut: session.signOut)
            } else {
                workspaceShell
            }
        }
        .safeAreaInset(edge: .top) {
            VStack(spacing: KoderaTokens.Space.s2) {
                SignOutFinishingBanner(session: session)
                if let key = router.deepLinkNoticeKey {
                    KBanner(NSLocalizedString(key, comment: ""), tone: .info,
                            actionLabel: Text("kit.sheet.close"), announcesOnAppear: true,
                            onAction: router.dismissDeepLinkNotice)
                }
                if !session.isPresentingVoiceCallSheet,
                   let failure = voiceCallSession.errorBanner {
                    KBanner(
                        Text(LocalizedStringKey(VoiceCallSheet.errorKey(for: failure))),
                        tone: .warn,
                        actionLabel: Text("kit.sheet.close"),
                        announcesOnAppear: true,
                        onAction: voiceCallSession.dismissError
                    )
                }
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if voiceCallSession.isActive {
                VoiceCallBar(
                    callSession: voiceCallSession,
                    onExpand: session.openActiveVoiceSheet,
                    onOpenRoutePicker: session.openActiveVoiceSheet
                )
                .background {
                    VoiceCallPiPSourceHost(
                        callSession: voiceCallSession,
                        registry: session.voiceVideoTrackRegistry,
                        onRestoreCallSheet: session.openActiveVoiceSheet
                    )
                    .id(voiceCallSession.activeCallId)
                    .frame(width: 1, height: 1)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                }
            }
        }
        // The shell stays mounted across channel pushes and tab switches.
        .onDisappear { session.leaveProximitySession() }
        .sheet(isPresented: $session.isPresentingVoiceCallSheet) {
            VoiceCallSheet(
                callSession: voiceCallSession,
                videoTrackRegistry: session.voiceVideoTrackRegistry
            )
            .kSheetChrome(detents: [.medium, .large])
        }
        .sheet(item: $session.confidentialUnsupportedPrompt) { prompt in
            ConfidentialUnsupportedSheet(reason: prompt.reason, channelName: prompt.channelName)
                .kSheetChrome()
        }
        // Incoming invite deep links render whenever signed in, even before any workspace is joined!
        .sheet(item: Binding(
            get: { invitationsController.pendingIncomingInvite },
            set: { if $0 == nil { invitationsController.dismissIncomingInvite() } }
        )) { _ in
            IncomingInviteSheet(
                controller: invitationsController,
                onConfirm: { await session.confirmIncomingInvite() },
                onDismiss: { invitationsController.dismissIncomingInvite() }
            )
            .onAppear {
                invitationsController.loadIncomingPreviewIfNeeded(client: session.makeInvitationsClient())
            }
            .kSheetChrome(detents: [.medium, .large])
        }
        .sheet(isPresented: $isShowingWorkspaceSearch) {
            WorkspaceSearchSheet(
                invalidationToken: "\(workspaceSearchCache.revision):\(session.searchInvalidationRevision):\(directMessagesController.membershipRevision)",
                search: { query in await session.searchWorkspaceAsync(query: query) },
                onSelectChannel: { channel in
                    if case let .loaded(snapshot) = session.workspace {
                        router.openChannel(channel, organisationId: snapshot.organisationId)
                    }
                },
                onSelectDirect: { summary in
                    if case let .loaded(snapshot) = session.workspace {
                        router.openDirectMessage(
                            roomId: summary.roomId,
                            title: summary.name,
                            organisationId: snapshot.organisationId
                        )
                    }
                },
                onSelectMessageHit: { hit in
                    if hit.isDirect {
                        router.openDirectMessage(
                            roomId: hit.roomKey,
                            title: hit.roomTitle,
                            organisationId: hit.organisationId,
                            highlightEventId: hit.message.eventId
                        )
                    } else if case let .loaded(snapshot) = session.workspace,
                              let channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                                .first(where: { $0.id == hit.roomKey }) {
                        router.openChannel(channel, organisationId: hit.organisationId, highlightEventId: hit.message.eventId)
                    }
                },
                onDismiss: { isShowingWorkspaceSearch = false }
            )
            .kSheetChrome(detents: [.medium, .large])
        }
        .sheet(item: $activeInviteTarget, onDismiss: {
            invitationsController.clearLastCreatedLink()
        }) { target in
            let liveCanInvite = target.channelId.map {
                session.liveCanInvite(organisationId: target.organisationId, channelId: $0)
            } ?? session.liveWorkspaceCanInvite(organisationId: target.organisationId)
            let liveCanManage = session.liveCanManageWorkspace(organisationId: target.organisationId)
            let inviteLocale = locale.language.languageCode?.identifier == "fr" ? "fr" : "en"
            InviteSheet(
                controller: invitationsController,
                organisationId: target.organisationId,
                channelId: target.channelId,
                channelName: target.channelName,
                loadedRoomId: target.roomId,
                liveCanInvite: liveCanInvite,
                liveCanManageWorkspace: liveCanManage,
                onLoad: {
                    invitationsController.loadManagementLists(
                        organisationId: target.organisationId,
                        includeOrganisationInvitations: liveCanManage,
                        client: session.makeInvitationsClient()
                    )
                },
                onCreateLink: { hours, maxUses in
                    await invitationsController.createWorkspaceLink(
                        organisationId: target.organisationId,
                        channelId: target.channelId,
                        expiresInHours: hours,
                        maxUses: maxUses,
                        client: session.makeInvitationsClient()
                    )
                },
                onRevokeLink: { linkId in
                    await invitationsController.revokeWorkspaceLink(
                        organisationId: target.organisationId,
                        linkId: linkId,
                        client: session.makeInvitationsClient()
                    )
                },
                onSendEmail: { email, role in
                    await invitationsController.sendEmailInvitation(
                        organisationId: target.organisationId,
                        email: email,
                        role: role,
                        locale: inviteLocale,
                        client: session.makeInvitationsClient()
                    )
                },
                onResendEmail: { invitationId in
                    await invitationsController.resendOrganisationInvitation(
                        invitationId: invitationId,
                        client: session.makeInvitationsClient()
                    )
                },
                onRevokeEmail: { invitationId in
                    await invitationsController.revokeOrganisationInvitation(
                        invitationId: invitationId,
                        client: session.makeInvitationsClient()
                    )
                },
                onInviteMemberToChannel: target.roomId == nil ? nil : { userId in
                    await invitationsController.inviteMemberToChannel(
                        roomId: target.roomId,
                        userId: userId,
                        transport: await session.resolveSharedDirectMessagesTransport(organisationId: target.organisationId)
                    )
                },
                onDismiss: {
                    invitationsController.clearLastCreatedLink()
                    activeInviteTarget = nil
                }
            )
            .onChange(of: target.id) { _ in
                invitationsController.clearLastCreatedLink()
            }
            .kSheetChrome(detents: [.medium, .large])
        }
        .sheet(item: $session.pendingLeaveCallSwitch) { pending in
            LeaveCallGuardSheet(
                pending: pending,
                onConfirm: session.confirmLeaveCallAndContinue,
                onCancel: session.cancelLeaveCallSwitch
            )
            .kSheetChrome()
        }
        .sheet(isPresented: $session.isPresentingAddSpaceSheet) {
            AddSpaceSheet(session: session)
                .kSheetChrome(detents: [.medium, .large])
        }
        .sheet(item: $session.pendingReauthSpace) { space in
            SpaceReauthSheet(
                space: space,
                isBusy: session.isAddingSpace,
                noticeKey: session.addSpaceNoticeKey,
                onSignIn: {
                    session.signInAdditionalSpace(
                        issuer: space.issuer,
                        organisationId: space.organisationId,
                        organisationSlug: space.slug
                    )
                },
                onCancel: {
                    if session.isAddingSpace { session.cancelAdditionalSignIn() }
                    session.pendingReauthSpace = nil
                }
            )
            .kSheetChrome()
        }
    }

    @ViewBuilder
    private var workspaceShell: some View {
        if horizontalSizeClass == .regular {
            regularWorkspaceShell
        } else {
            compactWorkspaceShell
        }
    }

    /// iPad 3-pane layout (`F7`): fixed 64pt Space Rail + `NavigationSplitView` (sidebar 280..380pt + detail).
    private var regularWorkspaceShell: some View {
        HStack(spacing: 0) {
            SpaceRailView(
                spaces: session.knownSpaces,
                activeSpaceKey: session.activeSpaceKey,
                onSelectSpace: { session.switchToSpace($0) },
                onAddSpace: session.configuration.signIn != nil ? { session.requestAddSpace() } : nil
            )
            NavigationSplitView(columnVisibility: .constant(.all)) {
                regularSidebar
                    .toolbar(.hidden, for: .navigationBar)
                    .navigationSplitViewColumnWidth(
                        min: SpaceRailMetrics.sidebarMinWidth,
                        ideal: SpaceRailMetrics.sidebarIdealWidth,
                        max: SpaceRailMetrics.sidebarMaxWidth
                    )
            } detail: {
                regularDetail
                    .toolbar(.hidden, for: .navigationBar)
            }
            .navigationSplitViewStyle(.balanced)
        }
        .tint(palette.action)
        .onAppear { announceStatus() }
        .onChange(of: announcementKey) { _ in announceStatus() }
        .onChange(of: router.tab) { tab in
            if tab == .messages {
                session.refreshDirectMessages(allowsSignInPrompt: false)
            }
        }
    }

    private var regularSidebar: some View {
        VStack(spacing: 0) {
            regularTabSelector
            switch router.tab {
            case .channels, .aroundMe, .you:
                channelsTab
            case .messages:
                messagesTab
            }
        }
        .background(palette.page.ignoresSafeArea())
    }

    private var regularTabSelector: some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            regularTabButton(.channels, icon: .chat, labelKey: "workspace.tab_channels")
            regularTabButton(.messages, icon: .chat, labelKey: "workspace.tab_messages")
            regularTabButton(.aroundMe, icon: .aroundMe, labelKey: "workspace.tab_proximity")
            regularTabButton(.you, icon: .person, labelKey: "workspace.tab_profile")
        }
        .padding(.horizontal, KoderaTokens.Space.s2)
        .padding(.vertical, KoderaTokens.Space.s2)
        .background(palette.surface)
    }

    private func regularTabButton(_ tab: AppTab, icon: KIconName, labelKey: LocalizedStringKey) -> some View {
        let selected = router.tab == tab
        return Button {
            router.tab = tab
        } label: {
            VStack(spacing: KoderaTokens.Space.s1 / 2) {
                KIcon(icon, size: .sm)
                Text(labelKey)
                    .koderaTextStyle(.caption)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .foregroundStyle(selected ? palette.accentInk : palette.ink2)
            .frame(maxWidth: .infinity)
            .padding(.vertical, KoderaTokens.Space.s1)
            .background(
                selected ? palette.accentSoft : Color.clear,
                in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm, style: .continuous)
            )
            .kHitTarget()
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
    }

    @ViewBuilder
    private var regularDetail: some View {
        switch router.tab {
        case .aroundMe:
            proximityTab
        case .you:
            profileTab
        case .channels, .messages:
            if let route = router.activeDetailRoute {
                switch route {
                case .channel:
                    channelDestination(route)
                case .directMessage:
                    directMessageDestination(route)
                }
            } else {
                SplitViewEmptyDetailView()
            }
        }
    }

    private var compactWorkspaceShell: some View {
        TabView(selection: $router.tab) {
            NavigationStack(path: $router.channelsPath) {
                channelsTab
                    .toolbar(.hidden, for: .navigationBar)
                    .navigationDestination(for: AppRoute.self) { route in
                        channelDestination(route)
                    }
            }
                .tabItem { Label("workspace.tab_channels", systemImage: "bubble.left.and.bubble.right") }
                .tag(AppTab.channels)
            NavigationStack(path: $router.messagesPath) {
                messagesTab
                    .toolbar(.hidden, for: .navigationBar)
                    .navigationDestination(for: AppRoute.self) { route in
                        directMessageDestination(route)
                    }
            }
                .tabItem { Label("workspace.tab_messages", systemImage: "message") }
                .tag(AppTab.messages)
            NavigationStack {
                proximityTab
                    .toolbar(.hidden, for: .navigationBar)
            }
                .tabItem { Label("workspace.tab_proximity", systemImage: "dot.radiowaves.left.and.right") }
                .tag(AppTab.aroundMe)
            NavigationStack(path: $router.youPath) {
                profileTab
                    .toolbar(.hidden, for: .navigationBar)
            }
                .tabItem { Label("workspace.tab_profile", systemImage: "person.crop.circle") }
                .tag(AppTab.you)
        }
        .tint(palette.action)
        .toolbarBackground(palette.surface, for: .tabBar)
        .toolbarBackground(.visible, for: .tabBar)
        .onAppear { announceStatus() }
        .onChange(of: announcementKey) { _ in announceStatus() }
        .onChange(of: router.tab) { tab in
            if tab == .messages {
                session.refreshDirectMessages(allowsSignInPrompt: false)
            }
        }
    }

    @ViewBuilder
    private func channelDestination(_ route: AppRoute) -> some View {
        if case let .channel(ref) = route {
            if let confidential = session.activeConfidentialConversation,
               confidential.scope.organisationId == ref.organisationId,
               confidential.scope.channelId == ref.channelId {
                ConfidentialConversationView(model: confidential, onBack: router.popChannel)
                    .background(ChannelBackGesture())
                    .toolbar(.hidden, for: .navigationBar)
                    .toolbar(.hidden, for: .tabBar)
            } else if let conversation = session.activeConversation,
                      conversation.scope.organisationId == ref.organisationId,
                      conversation.scope.channelId == ref.channelId {
                let liveCanInvite = session.liveCanInvite(
                    organisationId: ref.organisationId,
                    channelId: ref.channelId
                )
                ChannelConversationView(
                    model: conversation,
                    onBack: router.popChannel,
                    liveCanInvite: liveCanInvite,
                    onOpenInvite: {
                        activeInviteTarget = InviteTarget(
                            organisationId: ref.organisationId,
                            channelId: ref.channelId,
                            channelName: conversation.scope.channelName,
                            roomId: conversation.loadedRoomId
                        )
                    },
                    initialHighlightEventId: session.activeConversationHighlightEventId
                )
                    .environment(\.safetyReportActions, SafetyReportActions(
                        revision: session.reportSendersRevision,
                        submission: { [weak session] message in
                            session?.reportSubmission(for: message)
                        },
                        prepare: { [weak session] message in
                            session?.resolveReportSenderIfNeeded(for: message)
                        },
                        block: { [weak session] message in
                            session?.blockSubmission(for: message)
                        }
                    ))
                    .background(ChannelBackGesture())
                    .toolbar(.hidden, for: .navigationBar)
                    .toolbar(.hidden, for: .tabBar)
            }
        }
    }

    @ViewBuilder
    private func directMessageDestination(_ route: AppRoute) -> some View {
        if case let .directMessage(ref) = route {
            if let confidential = session.activeConfidentialConversation,
               confidential.scope.organisationId == ref.organisationId,
               confidential.scope.directRoomId == ref.roomId {
                ConfidentialConversationView(model: confidential, onBack: router.popDirectMessage)
                    .background(ChannelBackGesture())
                    .toolbar(.hidden, for: .navigationBar)
                    .toolbar(.hidden, for: .tabBar)
            } else if let conversation = session.activeConversation,
                      conversation.scope.organisationId == ref.organisationId,
                      conversation.scope.directRoomId == ref.roomId {
                ChannelConversationView(
                    model: conversation,
                    onBack: router.popDirectMessage,
                    initialHighlightEventId: session.activeConversationHighlightEventId
                )
                    .background(ChannelBackGesture())
                    .toolbar(.hidden, for: .navigationBar)
                    .toolbar(.hidden, for: .tabBar)
            }
        }
    }

    private func tabPage<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s6) {
                content()
            }
            .font(NativeTypography.body)
            .foregroundStyle(palette.ink)
            .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
            .padding(.horizontal, KoderaTokens.Space.s5)
            .padding(.vertical, KoderaTokens.Space.s6)
            .frame(maxWidth: .infinity)
        }
        .background(palette.page.ignoresSafeArea())
    }

    // MARK: Channels

    private var channelsTab: some View {
        let snapshot = session.presentationWorkspace
        let liveWorkspaceCanInvite = snapshot.map {
            session.liveWorkspaceCanInvite(organisationId: $0.organisationId)
        } ?? false
        return ChannelListScreen(
            organisationName: session.presentationOrganisationName,
            snapshot: snapshot,
            isWorkspaceLoaded: session.workspace == snapshot.map(OrganisationChannelsLoader.Workspace.loaded),
            isRefreshing: isRefreshingWorkspace,
            failureKey: hasWorkspaceFailure ? workspaceStatusKey : nil,
            workspaceSignOutNotice: session.workspaceSignOutNotice,
            canRetryChannels: session.canRetryChannels,
            proximityRadioSession: session.proximityRadioSession,
            onRefresh: session.retryChannels,
            onOpenProximity: { router.tab = .aroundMe },
            onSignOutWorkspace: session.signOutWorkspace,
            onOpenChannel: { channel, orgId in router.openChannel(channel, organisationId: orgId) },
            onEnterVoiceChannel: session.enterVoiceChannel,
            activeVoiceChannelId: voiceCallSession.isActive ? voiceCallSession.target?.channelId : nil,
            confidentialChannelIds: snapshot.map(session.confidentialOrQuarantinedChannelIds(in:)) ?? [],
            canInviteWorkspace: liveWorkspaceCanInvite,
            onOpenWorkspaceInvite: snapshot.map { snap in
                {
                    activeInviteTarget = InviteTarget(
                        organisationId: snap.organisationId,
                        channelId: nil,
                        channelName: nil,
                        roomId: nil
                    )
                }
            },
            onOpenWorkspaceSearch: { isShowingWorkspaceSearch = true },
            knownSpaces: session.knownSpaces,
            activeSpaceKey: session.activeSpaceKey,
            onSelectSpace: { session.switchToSpace($0) },
            onAddSpace: session.configuration.signIn != nil ? { session.requestAddSpace() } : nil
        )
        .id(snapshot?.organisationId)
    }

    // MARK: Messages

    private var messagesTab: some View {
        let orgId = session.presentationWorkspace?.organisationId
        return DirectMessagesView(
            controller: session.directMessagesController,
            organisationId: orgId,
            onRefresh: { session.refreshDirectMessages(allowsSignInPrompt: true) },
            onOpenSearch: { isShowingWorkspaceSearch = true },
            onOpenDirect: { summary in
                guard let orgId else { return }
                router.openDirectMessage(roomId: summary.roomId, title: summary.name, organisationId: orgId)
            },
            onStartDirect: { invitees in
                await session.startDirectConversation(invitees: invitees)
            },
            onAcceptInvite: { invite in
                await session.acceptDirectInvite(invite)
            },
            onDeclineInvite: { invite in
                await session.declineDirectInvite(invite)
            },
            onSearchDirectory: { query in
                session.searchDirectDirectory(query: query)
            },
            onClearDirectory: {
                session.directMessagesController.clearDirectorySearch()
            }
        )
    }

    // MARK: Proximity

    private var proximityTab: some View {
        let openProximity: (() -> Void)? = session.proximityTextChannel == nil ? nil : {
            session.openProximityChannel()
        }
        return tabPage {
            ProximityVoluntaryCheckInView(
                session: session.proximityRadioSession,
                onPrepare: session.prepareProximity,
                onActivate: session.activateProximity,
                onLeave: session.leaveProximitySession,
                isPreparing: session.isPreparingProximity,
                canPrepare: session.canActivateProximity,
                preparationErrorKey: session.proximityPreparationErrorKey,
                statusNoteIsShared: true,
                onOpenProximity: openProximity,
                clearsProvisioningOnDisappear: false
            )
        }
    }

    // MARK: Profile

    private var profileTab: some View {
        let hasLoadedWorkspace: Bool
        if case .loaded = session.workspace {
            hasLoadedWorkspace = true
        } else {
            hasLoadedWorkspace = false
        }
        let screen = YouScreen(
            member: session.member,
            hasLoadedWorkspace: hasLoadedWorkspace,
            workspaceSignOutNotice: session.workspaceSignOutNotice,
            onReloadMember: session.reloadMember,
            onCheckMemberAgain: session.checkMemberAgain,
            onSignOutWorkspace: session.signOutWorkspace,
            onSignOut: session.signOut,
            onRequestAccountDeletion: { reason, key in
                await session.requestAccountDeletion(reason: reason, idempotencyKey: key)
            },
            notificationsActions: session.notificationsActions,
            blockedUsersActions: hasLoadedWorkspace ? session.blockedUsersActions : nil
        )
#if DEBUG
        return diagnosticsEntry(screen).id(session.notificationSessionGeneration)
#else
        return screen.id(session.notificationSessionGeneration)
#endif
    }

#if DEBUG
    private func diagnosticsEntry(_ screen: YouScreen) -> some View {
        var screen = screen
        screen.onOpenDiagnostics = { isShowingDiagnostics = true }
        if YouScreen.isKeyBackupEntryEnabled() {
            screen.onOpenKeyBackup = {
                presentedKeyBackup = KeyBackupModel(service: session.makeKeyBackupService())
            }
        }
        return screen
            .fullScreenCover(isPresented: $isShowingDiagnostics) {
                DeveloperDiagnosticsView(
                    voiceScope: voiceScope,
                    passkeyOrganisationId: soundScope?.organisationId,
                    docsScope: docsScope,
                    confidentialDocsChannelName: confidentialDocsChannelName,
                    soundScope: soundScope,
                    pollScope: pollScope,
                    preferencesScope: preferencesScope,
                    onBack: { isShowingDiagnostics = false }
                )
            }
            .sheet(item: $presentedKeyBackup, onDismiss: {
                presentedKeyBackup?.handleDismiss()
                presentedKeyBackup = nil
            }) { model in
                KeyBackupSheet(model: model, onDismiss: {
                    presentedKeyBackup?.handleDismiss()
                    presentedKeyBackup = nil
                })
            }
            .onChange(of: session.phase) { phase in
                if case .signedIn = phase { return }
                presentedKeyBackup?.handleSignOut()
                presentedKeyBackup = nil
            }
            .onChange(of: session.notificationSessionGeneration) { _ in
                presentedKeyBackup?.handleNavigationAway()
                presentedKeyBackup = nil
            }
    }

    /// Current authenticated workspace metadata supplies context, never live-media authority.
    /// Excludes confidential/quarantined channels (D-G5: never start an unencrypted call).
    private var voiceScope: VoiceCallScope? {
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        guard let channel = channels.first(where: {
            $0.kind == .audio && $0.lifecycle == .active && $0.isConfidential == false
                && !session.isChannelConfidentialOrQuarantined(organisationId: snapshot.organisationId, channelId: $0.id)
        }) else { return nil }
        return try? VoiceCallScope(organisationId: snapshot.organisationId, channelId: channel.id)
    }

    /// Current workspace context is not a provisioned Docs session or document-access grant.
    /// Excludes confidential/quarantined channels (KDE1 / D-G5: never open a plaintext Page).
    private var docsScope: DocsWorkspaceScope? {
        guard session.activeConfidentialConversation == nil else { return nil }
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        guard let channel = channels.first(where: {
            $0.kind == .text && $0.lifecycle == .active && $0.isConfidential == false
                && !session.isChannelConfidentialOrQuarantined(organisationId: snapshot.organisationId, channelId: $0.id)
        }) else { return nil }
        return try? DocsWorkspaceScope(organisationId: snapshot.organisationId, channelId: channel.id)
    }

    /// Names the confidential channel when Pages/Docs is blocked by D-G5 so the clean refusal sheet can present.
    private var confidentialDocsChannelName: String? {
        if let activeConfidential = session.activeConfidentialConversation {
            return activeConfidential.scope.channelName
        }
        guard docsScope == nil,
              case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        return channels.first(where: {
            $0.kind == .text && $0.lifecycle == .active
                && ($0.isConfidential == true
                    || session.isChannelConfidentialOrQuarantined(organisationId: snapshot.organisationId, channelId: $0.id))
        })?.name
    }

    /// Current workspace metadata supplies local preference scope, never audio-hardware authority.
    private var soundScope: SoundPreferencesScope? {
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        return try? SoundPreferencesScope(organisationId: snapshot.organisationId)
    }

    /// Active text-channel metadata supplies local context, not remote voting authority.
    private var pollScope: ChannelPollScope? {
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        guard let channel = channels.first(where: { $0.kind == .text && $0.lifecycle == .active }) else { return nil }
        return try? ChannelPollScope(organisationId: snapshot.organisationId, channelId: channel.id)
    }

    private var preferencesScope: WorkspacePreferencesScope? {
        guard let scope = pollScope else { return nil }
        return try? WorkspacePreferencesScope(organisationId: scope.organisationId, channelId: scope.channelId)
    }
#endif

    private var workspaceStatusKey: String? {
        if session.member == .unavailable(.coreUnavailable) { return "shell.blocked.unavailable_title" }
        return switch session.workspace {
        case .hidden: "workspace.loading"
        case .loading: "workspace.loading"
        case .targetUnavailable: "workspace.unavailable"
        case .loaded: nil
        case let .unavailable(failure):
            switch failure {
            case .forbidden, .notFound: "workspace.unavailable"
            case .protocolViolation: "workspace.invalid_response"
            case .serviceUnavailable, .identityUnavailable: "workspace.service_unavailable"
            case .transport: "workspace.connection_unavailable"
            }
        }
    }
    private var announcementKey: String? {
        switch session.member {
        case .loading: "session.loading"
        case .unavailable(.coreUnavailable): "session.core_unavailable"
        case .unavailable(.noOrganisationYet): "session.no_organisation"
        case .loaded: workspaceStatusKey
        }
    }
    /// Announces member and workspace status without moving focus.
    private func announceStatus() {
        guard case .signedIn = session.phase, let key = announcementKey else { lastAnnouncement = nil; return }
        guard key != lastAnnouncement else { return }
        lastAnnouncement = key
        UIAccessibility.post(notification: .announcement, argument: NSLocalizedString(key, comment: ""))
    }

    private var isRefreshingWorkspace: Bool { session.member == .loading || session.workspace == .loading }
    private var hasWorkspaceFailure: Bool {
        if session.member == .unavailable(.coreUnavailable) { return true }
        switch session.workspace {
        case .unavailable, .targetUnavailable: return true
        default: return false
        }
    }
}

/// Keep the navigation controller's own edge gesture available behind the custom channel header.
private struct ChannelBackGesture: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> Controller { Controller() }
    func updateUIViewController(_ controller: Controller, context: Context) {}

    final class Controller: UIViewController, UIGestureRecognizerDelegate {
        private weak var gesture: UIGestureRecognizer?
        private weak var previousDelegate: (any UIGestureRecognizerDelegate)?

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = nil
            view.isUserInteractionEnabled = false
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            guard let gesture = navigationController?.interactivePopGestureRecognizer,
                  gesture.delegate !== self else { return }
            self.gesture = gesture
            previousDelegate = (gesture.delegate as? Controller)?.previousDelegate ?? gesture.delegate
            gesture.delegate = self
            gesture.isEnabled = true
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            if gesture?.delegate === self { gesture?.delegate = previousDelegate }
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            guard let navigationController else { return false }
            return navigationController.viewControllers.count > 1 && navigationController.transitionCoordinator == nil
        }
    }
}

/// The sections of the You tab in display order, with development controls below the account actions.
enum ProfileLayout {
    enum Section: Hashable {
        case title
        case member
        case preferences
        case signOut
        case diagnostics
    }

    static func sections(isDebug: Bool) -> [Section] {
        let sections: [Section] = [.title, .member, .preferences, .signOut]
        return isDebug ? sections + [.diagnostics] : sections
    }

#if DEBUG
    static let current = sections(isDebug: true)
#else
    static let current = sections(isDebug: false)
#endif
}

/// What the channel list shows, in order, built only from the caller's workspace view. The server already
/// filters that view by channel policy, so the app shows exactly what it receives: a category header is the
/// category's own name, and nothing (subtitle, badge, invite) is derived from a channel or category name.
enum ChannelListEntry: Equatable, Identifiable {
    case uncategorisedHeader
    case categoryHeader(id: String, title: String)
    case channel(WorkspaceChannel)

    var id: String {
        switch self {
        case .uncategorisedHeader: "uncategorised"
        case let .categoryHeader(id, _): "category:" + id
        case let .channel(channel): "channel:" + channel.id
        }
    }

    static func entries(for snapshot: WorkspaceSnapshot) -> [ChannelListEntry] {
        var entries: [ChannelListEntry] = []
        if !snapshot.uncategorisedChannels.isEmpty {
            entries.append(.uncategorisedHeader)
            entries += snapshot.uncategorisedChannels.map(ChannelListEntry.channel)
        }
        for category in snapshot.categories {
            entries.append(.categoryHeader(id: category.id, title: category.name))
            entries += category.channels.map(ChannelListEntry.channel)
        }
        return entries
    }
}

/// The `#proximity` entry on the channels tab. It observes the radio session itself, so its status
/// follows the session without the workspace model republishing.
struct ProximityQuickCard: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ObservedObject var radio: VoluntaryProximityRadioSession
    let palette: KoderaTokens.Palette
    let onOpen: () -> Void

    var body: some View {
        let active = radio.isSessionActive
        Button(action: onOpen) {
            HStack(spacing: KoderaTokens.Space.s2) {
                KIcon(.aroundMe, size: .lg)
                    .foregroundStyle(active ? palette.okInk : palette.accentInk)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                    Text("workspace.proximity_card_title")
                        .koderaTextStyle(.bodyCompact)
                        .foregroundStyle(palette.ink)
                    Text(LocalizedStringKey(Self.subtitleKey(isSessionActive: active, peerCount: radio.peers.count)))
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                }
                .fixedSize(horizontal: false, vertical: true)
                .multilineTextAlignment(.leading)

                Spacer(minLength: 0)

                if active && !radio.peers.isEmpty {
                    Text(radio.peers.count.formatted())
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.onInverse)
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.action, in: Capsule())
                        .accessibilityHidden(true)
                }

                KIcon(.chevronRight, size: .sm)
                    .foregroundStyle(palette.ink3)
            }
            .padding(.horizontal, KoderaTokens.Space.s3)
            .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? KoderaTokens.Space.s2 : 0)
            .kHitTarget()
            .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityHint(Text("workspace.proximity_card_hint"))
    }

    static func subtitleKey(isSessionActive: Bool, peerCount: Int) -> String {
        guard isSessionActive else { return "workspace.proximity_card_idle" }
        return peerCount > 0 ? "workspace.proximity_card_peers" : "workspace.proximity_card_active"
    }
}
