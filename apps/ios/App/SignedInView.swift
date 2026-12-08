import SwiftUI
import UIKit
import KoderaAuth
import KoderaClient
import KoderaDomain

/// The signed-in workspace shell: channels, `#proximity` and the member's profile, each in its own tab.
@MainActor
struct SignedInView: View {
    enum WorkspaceTab: Hashable {
        case channels
        case proximity
        case profile
    }

    @Environment(\.colorScheme) private var colorScheme
    @State private var lastAnnouncement: String? = nil
    @StateObject private var inviteCoordinator = ChannelInviteCoordinator()
    @State private var activeInviteScope: ChannelInviteScope?
    @State private var activeInviteContext: ChannelInviteContext?
    @State private var isPresentingInvite = false
    @State private var selectedTab: WorkspaceTab = .channels
    @ObservedObject var session: AppSessionModel

    private var palette: KoderaTokens.Palette {
        KoderaTokens.activePalette(for: colorScheme)
    }

    var body: some View {
        ZStack {
            if let activeConversation = session.activeConversation {
                ChannelConversationView(
                    model: activeConversation,
                    onBack: session.closeChannel
                )
            } else {
                workspaceShell
            }
        }
        // ZStack stays mounted across conversation opens and tab switches, so this runs only when leaving the shell.
        .onDisappear { session.leaveProximitySession() }
    }

    private var workspaceShell: some View {
        TabView(selection: $selectedTab) {
            channelsTab
                .tabItem { Label("workspace.tab_channels", systemImage: "bubble.left.and.bubble.right") }
                .tag(WorkspaceTab.channels)
            proximityTab
                .tabItem { Label("workspace.tab_proximity", systemImage: "dot.radiowaves.left.and.right") }
                .tag(WorkspaceTab.proximity)
            profileTab
                .tabItem { Label("workspace.tab_profile", systemImage: "person.crop.circle") }
                .tag(WorkspaceTab.profile)
        }
        .tint(palette.action)
        .toolbarBackground(palette.surface, for: .tabBar)
        .toolbarBackground(.visible, for: .tabBar)
        .sheet(isPresented: $isPresentingInvite, onDismiss: closeInviteSheet) {
            if let activeInviteScope {
                ChannelInviteSheet(
                    scope: activeInviteScope,
                    coordinator: inviteCoordinator,
                    context: activeInviteContext,
                    onDismiss: { isPresentingInvite = false }
                )
            }
        }
        .onAppear { announceStatus() }
        .onChange(of: announcementKey) { _ in announceStatus() }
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
        tabPage {
            workspaceHeader
            ProximityQuickCard(radio: session.proximityRadioSession, palette: palette) {
                selectedTab = .proximity
            }
            workspaceSection
        }
    }

    private var organisationName: String? {
        if case let .loaded(_, organisation) = session.member { organisation } else { nil }
    }

    private var workspaceHeader: some View {
        HStack(alignment: .center, spacing: KoderaTokens.Space.s3) {
            KoderaMonogram()
                .fill(palette.ink)
                .padding(KoderaTokens.Space.s2)
                .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
                .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                .overlay(
                    RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                        .strokeBorder(palette.border)
                )
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text("brand.name")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink3)
                if let organisationName {
                    Text(verbatim: organisationName)
                        .font(NativeTypography.heading)
                        .lineLimit(1)
                } else {
                    Text("workspace.title")
                        .font(NativeTypography.heading)
                        .lineLimit(1)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            Spacer(minLength: KoderaTokens.Space.s2)
            // Stable identity through /me and workspace progress; never replaced by the spinner/list.
            Button(action: session.retryChannels) {
                Image(systemName: "arrow.clockwise")
                    .font(NativeTypography.emphasis)
                    .foregroundStyle(palette.accentInk)
                    .frame(width: KoderaTokens.Space.s12, height: KoderaTokens.Space.s12)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(!session.canRetryChannels)
            .accessibilityLabel(Text("workspace.refresh"))
            .accessibilityHint(Text("workspace.retry_hint"))
        }
    }

    // MARK: Proximity

    private var proximityTab: some View {
        let textChannel = session.proximityTextChannel
        let audioChannel = session.proximityAudioChannel
        let openThread: ((DiscoveredProximityPeer) -> Void)? = textChannel == nil ? nil : { peer in
            session.openProximityThread(for: peer)
        }
        let startCall: ((DiscoveredProximityPeer) -> Void)? = audioChannel == nil ? nil : { peer in
            session.startProximityCall(for: peer)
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
                onOpenEphemeralThread: openThread,
                onStartDirectCall: startCall,
                textChannelLabel: textChannel.map { "#\($0.name.lowercased())" },
                audioChannelLabel: audioChannel?.name,
                clearsProvisioningOnDisappear: false
            )
        }
    }

    // MARK: Profile

    private var profileTab: some View {
        tabPage {
            Text("session.title")
                .font(NativeTypography.title)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            memberCard
            CommunityWorkspaceCard(organisationId: soundScope?.organisationId)
            VoiceCallDockCard(scope: voiceScope)
            PasskeyDeviceBindingCard(organisationId: soundScope?.organisationId)
            DocsWorkspaceCard(scope: docsScope)
            SoundPreferencesCard(scope: soundScope)
            ChannelPollCard(scope: pollScope)
            WorkspacePreferencesCard(scope: preferencesScope)
            Button(role: .destructive, action: session.signOut) {
                Label("session.sign_out", systemImage: "rectangle.portrait.and.arrow.right")
                    .font(NativeTypography.emphasis)
                    .foregroundStyle(palette.badInk)
                    .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.bordered)
            .accessibilityLabel(Text("session.sign_out"))
            .accessibilityHint(Text("session.sign_out_hint"))
        }
    }

    /// Current authenticated workspace metadata supplies context, never live-media authority.
    private var voiceScope: VoiceCallScope? {
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        guard let channel = channels.first(where: { $0.kind == .audio && $0.lifecycle == .active }) else { return nil }
        return try? VoiceCallScope(organisationId: snapshot.organisationId, channelId: channel.id)
    }

    /// Current workspace context is not a provisioned Docs session or document-access grant.
    private var docsScope: DocsWorkspaceScope? {
        guard case .signedIn = session.phase, case .loaded = session.member,
              case let .loaded(snapshot) = session.workspace else { return nil }
        let channels = snapshot.categories.flatMap(\.channels) + snapshot.uncategorisedChannels
        guard let channel = channels.first(where: { $0.kind == .text && $0.lifecycle == .active }) else { return nil }
        return try? DocsWorkspaceScope(organisationId: snapshot.organisationId, channelId: channel.id)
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

    @ViewBuilder
    private var memberCard: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            switch session.member {
            case .loading:
                ProgressView().accessibilityHidden(true)
                Text("session.loading").font(NativeTypography.body)
            case let .loaded(name, organisation):
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    Text("session.member")
                        .font(NativeTypography.caption)
                        .foregroundStyle(palette.ink3)
                    Text(verbatim: name).font(NativeTypography.heading)
                }
                .accessibilityElement(children: .combine)
                if let organisation {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                        Text("session.organisation")
                            .font(NativeTypography.caption)
                            .foregroundStyle(palette.ink3)
                        Text(verbatim: organisation).font(NativeTypography.emphasis)
                    }
                    .accessibilityElement(children: .combine)
                }
            case .unavailable(.coreUnavailable):
                Label("session.core_unavailable", systemImage: "exclamationmark.triangle")
                    .font(NativeTypography.body)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
                Button(action: session.reloadMember) {
                    // accentInk, not the action tint: action on surface is under 4.5:1 in the dark palettes.
                    Text("session.retry")
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.accentInk)
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.bordered)
                .accessibilityLabel(Text("session.retry"))
            case .unavailable(.noOrganisationYet):
                // A 403 is an answer, not an outage, and never a dead end: Check again, and sign-out below. An
                // owner's claim is finished on the web, never in the app; that changes Core's answer, so returning
                // to the foreground checks again too (see `body`). The app is a companion: it opens no page
                // outside sign-in, so it offers no link to the Console, where the organisation's commercial pages live.
                Label("session.no_organisation", systemImage: "person.crop.circle.badge.questionmark")
                    .font(NativeTypography.body)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
                Button(action: session.checkMemberAgain) {
                    // accentInk, not the action tint: action on surface is under 4.5:1 in the dark palettes.
                    Text("session.check_again")
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.accentInk)
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.bordered)
                .accessibilityLabel(Text("session.check_again"))
                .accessibilityHint(Text("session.check_again_hint"))
            }
        }
        .padding(KoderaTokens.Space.s5)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
    }

    private var workspaceStatusKey: String? {
        switch session.workspace {
        case .hidden: nil
        case .loading: "workspace.loading"
        case .targetUnavailable: "workspace.unavailable"
        case .loaded: "workspace.updated"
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
    /// The sole automatic status source: no list/spinner announcement or focus movement.
    private func announceStatus() {
        guard case .signedIn = session.phase, let key = announcementKey else { lastAnnouncement = nil; return }
        guard key != lastAnnouncement else { return }
        lastAnnouncement = key
        UIAccessibility.post(notification: .announcement, argument: NSLocalizedString(key, comment: ""))
    }

    private var workspaceSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            Text("workspace.title").font(NativeTypography.heading).accessibilityAddTraits(.isHeader)
            Text("workspace.open_channel_hint").font(NativeTypography.caption).foregroundStyle(palette.ink2)
            if session.workspace == .loading { ProgressView().accessibilityHidden(true) }
            if let key = workspaceStatusKey {
                Text(LocalizedStringKey(key)).foregroundStyle(palette.ink2)
            }
            if case let .loaded(snapshot) = session.workspace {
                switch snapshot.setup.state {
                case .pending: Text("workspace.setup_pending")
                case .running: Text("workspace.setup_running")
                case .failed: Text("workspace.setup_failed")
                case .ready: EmptyView()
                }
                if snapshot.state == .notInitialised {
                    Text("workspace.not_initialised")
                } else {
                    if snapshot.categories.allSatisfy({ $0.channels.isEmpty }) && snapshot.uncategorisedChannels.isEmpty {
                        Text("workspace.empty")
                    }
                    if !snapshot.uncategorisedChannels.isEmpty {
                        Text("workspace.uncategorised").font(NativeTypography.emphasis).accessibilityAddTraits(.isHeader)
                        ForEach(snapshot.uncategorisedChannels, id: \.id) { channel in
                            channelMetadata(channel, organisationId: snapshot.organisationId)
                        }
                    }
                    ForEach(snapshot.categories, id: \.id) { category in
                        let matchedBlueprint = CommunityWorkspaceBlueprint.matchCategory(
                            id: category.id,
                            name: category.name
                        )
                        HStack(alignment: .firstTextBaseline, spacing: KoderaTokens.Space.s2) {
                            Text(verbatim: category.name)
                                .font(NativeTypography.emphasis)
                                .accessibilityAddTraits(.isHeader)
                            if matchedBlueprint?.showsFederatedPartnerBadge == true {
                                Text("community.federated_badge")
                                    .font(NativeTypography.caption)
                                    .foregroundStyle(palette.tag1Fg)
                                    .padding(.horizontal, KoderaTokens.Space.s2)
                                    .padding(.vertical, KoderaTokens.Space.s1)
                                    .background(palette.tag1Bg, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.full))
                            }
                        }
                        if let matchedBlueprint {
                            Text(LocalizedStringKey(CommunityCategoryPresentation.audienceKey(for: matchedBlueprint.audience)))
                                .font(NativeTypography.caption)
                                .foregroundStyle(palette.ink3)
                        }
                        ForEach(category.channels, id: \.id) { channel in
                            channelMetadata(channel, organisationId: snapshot.organisationId)
                        }
                    }
                }
            }
        }
        .padding(KoderaTokens.Space.s5)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                .strokeBorder(palette.borderSoft)
        )
    }

    private func channelMetadata(_ channel: WorkspaceChannel, organisationId: String) -> some View {
        let inviteScope = CommunityCategoryPresentation.makeInviteScope(
            organisationId: organisationId,
            channelId: channel.id,
            channelName: channel.name
        )
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            HStack(alignment: .center, spacing: KoderaTokens.Space.s2) {
                if channel.lifecycle == .active {
                    Button {
                        session.openChannel(channel, organisationId: organisationId)
                    } label: {
                        HStack(spacing: KoderaTokens.Space.s2) {
                            Image(systemName: channel.kind == .audio ? "waveform" : "number")
                                .foregroundStyle(palette.accentInk)
                                .accessibilityHidden(true)
                            Text(verbatim: channel.name)
                                .font(NativeTypography.emphasis)
                                .foregroundStyle(palette.ink)
                            Spacer(minLength: KoderaTokens.Space.s2)
                            Text("workspace.open_channel_action")
                                .font(NativeTypography.caption)
                                .foregroundStyle(palette.accentInk)
                        }
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                } else {
                    Text(verbatim: channel.name).font(NativeTypography.body)
                    Spacer(minLength: KoderaTokens.Space.s2)
                }
                if channel.lifecycle == .active, let inviteScope {
                    Button {
                        presentInviteSheet(scope: inviteScope)
                    } label: {
                        Text("invite.open_button")
                            .font(NativeTypography.caption)
                            .foregroundStyle(palette.accentInk)
                            .frame(minHeight: KoderaTokens.Space.s10)
                    }
                    .buttonStyle(.bordered)
                }
            }
            Text(LocalizedStringKey(channel.kind == .text ? "workspace.channel_text" : "workspace.channel_audio"))
                .font(NativeTypography.caption).foregroundStyle(palette.ink2)
            Text(LocalizedStringKey(roomKey(channel.roomState))).font(NativeTypography.caption).foregroundStyle(palette.ink2)
            if channel.lifecycle == .archived { Text("workspace.channel_archived").font(NativeTypography.caption).foregroundStyle(palette.ink3) }
        }
        .padding(KoderaTokens.Space.s3)
        .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        .fixedSize(horizontal: false, vertical: true)
    }

    private func roomKey(_ state: WorkspaceChannelRoomState) -> String {
        switch state {
        case .pending: "workspace.room_pending"
        case .ready: "workspace.room_ready"
        case .failed: "workspace.room_failed"
        }
    }

    private func presentInviteSheet(scope: ChannelInviteScope) {
        guard let context = try? inviteCoordinator.openSheet(scope: scope) else { return }
        activeInviteScope = scope
        activeInviteContext = context
        isPresentingInvite = true
    }

    private func closeInviteSheet() {
        inviteCoordinator.dismissSheet(context: activeInviteContext)
        activeInviteContext = nil
        activeInviteScope = nil
    }
}

/// The `#proximity` entry on the channels tab. It observes the radio session itself, so its status
/// follows the session without the workspace model republishing.
struct ProximityQuickCard: View {
    @ObservedObject var radio: VoluntaryProximityRadioSession
    let palette: KoderaTokens.Palette
    let onOpen: () -> Void

    var body: some View {
        let active = radio.isSessionActive
        Button(action: onOpen) {
            HStack(spacing: KoderaTokens.Space.s3) {
                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(NativeTypography.heading)
                    .foregroundStyle(active ? palette.okInk : palette.accentInk)
                    .frame(width: KoderaTokens.Space.s12, height: KoderaTokens.Space.s12)
                    .background(active ? palette.okSoft : palette.accentSoft,
                                in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text("workspace.proximity_card_title")
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.ink)
                    Text(LocalizedStringKey(Self.subtitleKey(isSessionActive: active, peerCount: radio.peers.count)))
                        .font(NativeTypography.caption)
                        .foregroundStyle(palette.ink2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: KoderaTokens.Space.s2)
                if active && !radio.peers.isEmpty {
                    Text(verbatim: "\(radio.peers.count)")
                        .font(NativeTypography.monoCaption)
                        .foregroundStyle(palette.onInverse)
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.action, in: Capsule())
                        .accessibilityHidden(true)
                }
                Image(systemName: "chevron.right")
                    .foregroundStyle(palette.ink3)
                    .accessibilityHidden(true)
            }
            .padding(KoderaTokens.Space.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
            .overlay(
                RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                    .strokeBorder(active ? palette.okBorder : palette.borderSoft)
            )
            .contentShape(Rectangle())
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
