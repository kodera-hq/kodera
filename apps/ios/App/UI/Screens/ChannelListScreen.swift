import KoderaAuth
import SwiftUI
import KoderaClient

struct ChannelListScreen: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var isSearchVisible = false
    @State private var searchQuery = ""
    @State private var collapsedSections: Set<String> = []
    @State private var presentedSheet: Sheet?

    let organisationName: String?
    let snapshot: WorkspaceSnapshot?
    let isWorkspaceLoaded: Bool
    let isRefreshing: Bool
    let failureKey: String?
    let workspaceSignOutNotice: String?
    let canRetryChannels: Bool
    let proximityRadioSession: VoluntaryProximityRadioSession
    let onRefresh: () -> Void
    let onOpenProximity: () -> Void
    let onSignOutWorkspace: () -> Void
    let onOpenChannel: (WorkspaceChannel, String) -> Void
    var onEnterVoiceChannel: (WorkspaceChannel, String) -> Void = { _, _ in }
    var activeVoiceChannelId: String? = nil
    var confidentialChannelIds: Set<String> = []
    var canInviteWorkspace: Bool = false
    var onOpenWorkspaceInvite: (() -> Void)? = nil
    var onOpenWorkspaceSearch: (() -> Void)? = nil
    var knownSpaces: [KnownSpace] = []
    var activeSpaceKey: String? = nil
    var onSelectSpace: ((KnownSpace) -> Void)? = nil
    var onAddSpace: (() -> Void)? = nil
    var collapseStore = ChannelSectionCollapseStore()

    private enum Sheet: Hashable, Identifiable {
        case workspaceMenu
        case confidentialCallsRefused(channelName: String)

        var id: Self { self }
    }

    private var workspaceName: String {
        organisationName ?? NSLocalizedString("workspace.title", comment: "")
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        VStack(spacing: dynamicTypeSize.isAccessibilitySize ? KoderaTokens.Space.s2 : 0) {
            VStack(spacing: dynamicTypeSize.isAccessibilitySize ? KoderaTokens.Space.s1 : 0) {
                workspaceBar
                if isSearchVisible {
                    searchField
                        .padding(.vertical, KoderaTokens.Space.s1)
                }
                ProximityQuickCard(radio: proximityRadioSession, palette: palette, onOpen: onOpenProximity)
                if let workspaceSignOutNotice {
                    KBanner(
                        NSLocalizedString(workspaceSignOutNotice, comment: ""),
                        tone: .info,
                        announcesOnAppear: true
                    )
                    .padding(.top, KoderaTokens.Space.s1)
                }
            }
            .padding(.horizontal, KoderaTokens.Space.s2)

            ScrollView {
                LazyVStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    if let failureKey {
                        KBanner(
                            Text(LocalizedStringKey(failureKey)),
                            tone: .warn,
                            actionLabel: Text("session.retry"),
                            isActionEnabled: canRetryChannels,
                            announcesOnAppear: false,
                            onAction: onRefresh
                        )
                    }
                    if let snapshot {
                        if isRefreshing && failureKey == nil {
                            KBanner(Text("workspace.loading"))
                        }
                        workspaceContents(snapshot)
                    } else if isRefreshing {
                        loadingRows
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, KoderaTokens.Space.s2)
            }
            .scrollDismissesKeyboard(.interactively)
            .refreshable {
                if canRetryChannels { onRefresh() }
            }
        }
        .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
        .frame(maxWidth: .infinity)
        .background(palette.page.ignoresSafeArea())
        .onAppear(perform: restoreCollapsedSections)
        .onChange(of: snapshot?.organisationId) { _ in
            restoreCollapsedSections()
        }
        .sheet(item: $presentedSheet) { sheet in
            Group {
                switch sheet {
                case .workspaceMenu:
                    WorkspaceMenuSheet(
                        workspaceName: workspaceName,
                        channelCount: snapshot.map { snapshot in
                            snapshot.categories.reduce(snapshot.uncategorisedChannels.count) { $0 + $1.channels.count }
                        },
                        canRetryChannels: canRetryChannels,
                        isWorkspaceLoaded: isWorkspaceLoaded,
                        onRefresh: onRefresh,
                        onOpenProximity: onOpenProximity,
                        onSignOutWorkspace: onSignOutWorkspace,
                        canInvite: canInviteWorkspace,
                        onOpenInvite: onOpenWorkspaceInvite,
                        onOpenSearch: onOpenWorkspaceSearch,
                        knownSpaces: knownSpaces,
                        activeSpaceKey: activeSpaceKey,
                        onSelectSpace: onSelectSpace,
                        onAddSpace: onAddSpace
                    )
                case let .confidentialCallsRefused(channelName):
                    ConfidentialUnsupportedSheet(reason: .confidentialCalls, channelName: channelName)
                }
            }
            .kSheetChrome()
        }
    }

    private var workspaceBar: some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            Button {
                presentedSheet = .workspaceMenu
            } label: {
                HStack(spacing: KoderaTokens.Space.s2) {
                    KMarkTile(size: .sm)
                    Text(verbatim: workspaceName)
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                        .multilineTextAlignment(.leading)
                    KIcon(.chevronDown, size: .sm)
                        .foregroundStyle(palette.ink3)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, KoderaTokens.Space.s1)
                .kHitTarget()
            }
            .buttonStyle(.plain)
            .accessibilityAddTraits(.isHeader)
            .accessibilityLabel(Text(verbatim: workspaceName))
            .accessibilityHint(Text("workspace.menu_hint"))

            if canInviteWorkspace, let onOpenWorkspaceInvite {
                KIconButton(
                    .personPlus,
                    accessibilityLabel: Text("invite.open_action"),
                    action: onOpenWorkspaceInvite
                )
            }
            KIconButton(
                .search,
                accessibilityLabel: Text("channels.search_placeholder"),
                isSelected: isSearchVisible
            ) {
                isSearchVisible.toggle()
                if !isSearchVisible { searchQuery = "" }
            }
            KIconButton(
                .refresh,
                accessibilityLabel: Text("workspace.refresh"),
                isEnabled: canRetryChannels,
                action: onRefresh
            )
            .accessibilityHint(Text("workspace.retry_hint"))
        }
    }

    private var searchField: some View {
        KTextField(
            text: $searchQuery,
            accessibilityLabel: Text("channels.search_placeholder"),
            prompt: Text("channels.search_placeholder"),
            clearLabel: Text("input.clear"),
            onClear: { searchQuery = "" },
            submitLabel: .search,
            focusOnAppear: true
        )
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    }

    private var loadingRows: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
            ForEach(0..<5) { _ in
                HStack(spacing: KoderaTokens.Space.s2) {
                    KSkeleton(width: KoderaTokens.Mobile.Icon.md)
                    KSkeleton(width: KoderaTokens.Space.s8 * 4)
                }
                .padding(.horizontal, KoderaTokens.Space.s3)
                .frame(minHeight: kodera.metrics.hitTargetMinimum)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text("workspace.loading"))
    }

    @ViewBuilder
    private func workspaceContents(_ snapshot: WorkspaceSnapshot) -> some View {
        switch snapshot.setup.state {
        case .pending: KBanner(Text("workspace.setup_pending"))
        case .running: KBanner(Text("workspace.setup_running"))
        case .failed: KBanner(NSLocalizedString("workspace.setup_failed", comment: ""), tone: .warn)
        case .ready: EmptyView()
        }

        if snapshot.state == .notInitialised {
            if snapshot.setup.state == .ready {
                KBanner(Text("workspace.not_initialised"))
            }
        } else {
            channelSections(snapshot)
        }
    }

    @ViewBuilder
    private func channelSections(_ snapshot: WorkspaceSnapshot) -> some View {
        let results = ChannelListFilter(snapshot: snapshot, query: searchQuery)
        if results.showsNoMatches {
            KEmptyState(icon: .search, title: Text("channels.no_matches"), message: Text("channels.try_another_search"))
        } else if results.sections.allSatisfy(\.channels.isEmpty) {
            KEmptyState(icon: .chat, title: Text("workspace.empty"))
        } else {
            ForEach(results.sections) { section in
                if results.isSearching {
                    KSectionHeader(section.title)
                } else {
                    KSectionHeader(section.title, isCollapsed: collapsedSections.contains(section.id)) {
                        toggleSection(section.id, organisationId: snapshot.organisationId)
                    }
                }
                if results.isSearching || !collapsedSections.contains(section.id) {
                    ForEach(section.channels, id: \.id) { channel in
                        channelRow(channel, organisationId: snapshot.organisationId)
                    }
                }
            }
        }
    }

    func isConfidentialChannel(_ channel: WorkspaceChannel) -> Bool {
        channel.isConfidential == true || confidentialChannelIds.contains(channel.id)
    }

    func channelRow(_ channel: WorkspaceChannel, organisationId: String) -> KChannelRow {
        let archived = channel.lifecycle == .archived
        let isVoice = channel.kind == .audio
        let confidential = isConfidentialChannel(channel)
        let isConnectedVoice = isVoice && !archived && !confidential && activeVoiceChannelId == channel.id
        let action = channelAction(for: channel, organisationId: organisationId) { selected in
            if confidential {
                presentedSheet = .confidentialCallsRefused(channelName: selected.name)
            } else {
                onEnterVoiceChannel(selected, organisationId)
            }
        }
        let rowKind: KChannelKind = isVoice ? .voice : (confidential ? .confidential : .text)
        let badgeText: String?
        if confidential && !archived {
            badgeText = NSLocalizedString("confidential.badge_short", comment: "")
        } else if isConnectedVoice {
            badgeText = NSLocalizedString("voice.badge_connected", comment: "")
        } else {
            badgeText = nil
        }
        return KChannelRow(
            title: channel.name,
            subtitle: channelSubtitle(for: channel),
            kind: rowKind,
            isConfidential: confidential,
            isSelected: isConnectedVoice,
            isArchived: archived,
            isVoiceSoon: false,
            trailingBadgeText: badgeText,
            action: action
        )
    }

    private func channelSubtitle(for channel: WorkspaceChannel) -> String? {
        if channel.lifecycle == .archived {
            return NSLocalizedString("workspace.channel_archived", comment: "")
        }
        // Never display plaintext excerpts or room-state previews on confidential/quarantined rows.
        if isConfidentialChannel(channel) {
            return nil
        }
        guard channel.kind == .text else { return nil }
        return switch channel.roomState {
        case .pending: NSLocalizedString("workspace.room_pending", comment: "")
        case .failed: NSLocalizedString("workspace.room_failed", comment: "")
        case .ready: nil
        }
    }

    func channelAction(
        for channel: WorkspaceChannel,
        organisationId: String,
        onSelectVoice: @escaping (WorkspaceChannel) -> Void
    ) -> (() -> Void)? {
        guard channel.lifecycle == .active else { return nil }
        switch channel.kind {
        case .audio:
            return { onSelectVoice(channel) }
        case .text:
            guard isWorkspaceLoaded, !isRefreshing, failureKey == nil, snapshot?.setup.state == .ready else {
                return nil
            }
            return { onOpenChannel(channel, organisationId) }
        }
    }

    private func restoreCollapsedSections() {
        collapsedSections = snapshot.map { collapseStore.collapsedSections(for: $0.organisationId) } ?? []
    }

    private func toggleSection(_ id: String, organisationId: String) {
        collapsedSections = collapseStore.toggle(id, for: organisationId)
    }
}

struct ChannelListFilter {
    struct Section: Identifiable {
        let id: String
        let title: String
        var channels: [WorkspaceChannel] = []
    }

    let sections: [Section]
    let isSearching: Bool
    var showsNoMatches: Bool { isSearching && sections.isEmpty }

    init(snapshot: WorkspaceSnapshot, query: String) {
        let query = query.trimmingCharacters(in: .whitespacesAndNewlines)
        isSearching = !query.isEmpty

        var sections: [Section] = []
        for entry in ChannelListEntry.entries(for: snapshot) {
            switch entry {
            case .uncategorisedHeader:
                sections.append(Section(id: entry.id, title: NSLocalizedString("workspace.uncategorised", comment: "")))
            case let .categoryHeader(_, title):
                sections.append(Section(id: entry.id, title: title))
            case let .channel(channel):
                if let last = sections.indices.last { sections[last].channels.append(channel) }
            }
        }

        self.sections = query.isEmpty ? sections : sections.compactMap { section in
            var section = section
            if !section.title.localizedStandardContains(query) {
                section.channels = section.channels.filter { $0.name.localizedStandardContains(query) }
            }
            return section.channels.isEmpty ? nil : section
        }
    }
}

struct ChannelSectionCollapseStore {
    var defaults: UserDefaults = .standard

    func collapsedSections(for organisationId: String) -> Set<String> {
        Set(defaults.stringArray(forKey: key(for: organisationId)) ?? [])
    }

    func toggle(_ sectionId: String, for organisationId: String) -> Set<String> {
        var sections = collapsedSections(for: organisationId)
        if !sections.insert(sectionId).inserted {
            sections.remove(sectionId)
        }
        defaults.set(sections.sorted(), forKey: key(for: organisationId))
        return sections
    }

    private func key(for organisationId: String) -> String {
        "kodera.channels.collapsedSections." + organisationId
    }
}
