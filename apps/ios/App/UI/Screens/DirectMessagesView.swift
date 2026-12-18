import SwiftUI
import KoderaClient
import KoderaDomain

/// Direct Messages screen powering the `Messages` tab (`AppTab.messages`, Phase 4 / `B6`).
@MainActor
struct DirectMessagesView: View {
    @ObservedObject var controller: DirectMessagesController
    let organisationId: String?
    let onRefresh: () -> Void
    let onOpenSearch: () -> Void
    let onOpenDirect: (DirectSummary) -> Void
    let onStartDirect: ([String]) async -> Result<(roomId: String, title: String), MatrixClientFailure>
    let onAcceptInvite: (PendingDirectInvite) async -> Void
    let onDeclineInvite: (PendingDirectInvite) async -> Void
    let onSearchDirectory: (String) -> Void
    let onClearDirectory: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var isShowingNewMessage = false

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        VStack(spacing: 0) {
            headerBar
                .padding(.horizontal, KoderaTokens.Space.s2)

            ScrollView {
                LazyVStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                    if let errorKey = controller.errorKey {
                        KBanner(
                            Text(LocalizedStringKey(errorKey)),
                            tone: .warn,
                            actionLabel: Text("session.retry"),
                            isActionEnabled: !controller.isRefreshing,
                            onAction: onRefresh
                        )
                    }

                    if !controller.pendingInvites.isEmpty {
                        pendingInvitesSection
                    }

                    if controller.summaries.isEmpty && controller.pendingInvites.isEmpty {
                        if controller.isRefreshing {
                            loadingRows
                        } else {
                            KEmptyState(
                                icon: .chat,
                                title: Text("directs.empty_title"),
                                message: Text("directs.empty_body"),
                                actionLabel: Text("directs.new_action"),
                                onAction: { isShowingNewMessage = true }
                            )
                        }
                    } else if !controller.summaries.isEmpty {
                        KSectionHeader(NSLocalizedString("directs.section_conversations", comment: ""))
                        ForEach(controller.summaries) { summary in
                            directRow(summary)
                        }
                    }
                }
                .padding(.horizontal, KoderaTokens.Space.s2)
                .padding(.vertical, KoderaTokens.Space.s2)
                .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
                .frame(maxWidth: .infinity)
            }
            .refreshable { onRefresh() }
        }
        .background(palette.page.ignoresSafeArea())
        .sheet(isPresented: $isShowingNewMessage, onDismiss: onClearDirectory) {
            NewDirectMessageSheet(
                controller: controller,
                onSearchDirectory: onSearchDirectory,
                onStartDirect: { people in
                    let result = await onStartDirect(people)
                    if case .success = result {
                        isShowingNewMessage = false
                    }
                    return result
                },
                onDismiss: { isShowingNewMessage = false }
            )
            .kSheetChrome(detents: [.medium, .large])
        }
    }

    private var headerBar: some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            Text("workspace.tab_messages")
                .koderaTextStyle(.headline)
                .foregroundStyle(palette.ink)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, KoderaTokens.Space.s2)
                .accessibilityAddTraits(.isHeader)

            KIconButton(.search, accessibilityLabel: Text("search.workspace_title"), action: onOpenSearch)
            KIconButton(.refresh, accessibilityLabel: Text("workspace.refresh"), isEnabled: !controller.isRefreshing, action: onRefresh)
            KIconButton(.add, accessibilityLabel: Text("directs.new_action"), isEnabled: organisationId != nil) {
                isShowingNewMessage = true
            }
        }
        .padding(.vertical, KoderaTokens.Space.s1)
    }

    private var pendingInvitesSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            KSectionHeader(NSLocalizedString("directs.section_pending_invites", comment: ""))
            ForEach(controller.pendingInvites) { invite in
                KCard {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                        HStack(spacing: KoderaTokens.Space.s2) {
                            KAvatar(name: invite.inviterDisplayName, identity: invite.inviterUserId, size: .sm, isDecorative: true)
                            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                                Text(verbatim: invite.roomName ?? invite.inviterDisplayName)
                                    .koderaTextStyle(.bodyCompact)
                                    .foregroundStyle(palette.ink)
                                Text("directs.pending_invite_subtitle")
                                    .koderaTextStyle(.footnote)
                                    .foregroundStyle(palette.ink2)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        HStack(spacing: KoderaTokens.Space.s2) {
                            KButton(
                                Text("directs.invite_accept"),
                                variant: .primary,
                                size: .sm,
                                isEnabled: !controller.isMutating,
                                fullWidth: true
                            ) {
                                Task { await onAcceptInvite(invite) }
                            }
                            KButton(
                                Text("directs.invite_decline"),
                                variant: .secondary,
                                size: .sm,
                                isEnabled: !controller.isMutating,
                                fullWidth: true
                            ) {
                                Task { await onDeclineInvite(invite) }
                            }
                        }
                    }
                }
            }
        }
    }

    private func directRow(_ summary: DirectSummary) -> some View {
        Button {
            onOpenDirect(summary)
        } label: {
            HStack(spacing: KoderaTokens.Space.s3) {
                KAvatar(
                    name: summary.name,
                    identity: summary.userIds.first ?? summary.roomId,
                    size: .md,
                    isDecorative: true
                )
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                    HStack(spacing: KoderaTokens.Space.s1) {
                        Text(verbatim: summary.name)
                            .koderaTextStyle(.bodyCompact)
                            .foregroundStyle(palette.ink)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                        if summary.isConfidential {
                            KIcon(.lock, size: .sm)
                                .foregroundStyle(palette.ink3)
                        }
                    }
                    if let excerpt = summary.lastMessageExcerpt, !summary.isConfidential {
                        Text(verbatim: excerpt)
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                            .lineLimit(1)
                    } else if summary.isConfidential {
                        Text("confidential.badge_short")
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink3)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                if summary.unread > 0 {
                    KMentionBadge(count: summary.unread)
                }
                KIcon(.chevronRight, size: .sm)
                    .foregroundStyle(palette.ink3)
            }
            .padding(.horizontal, KoderaTokens.Space.s3)
            .padding(.vertical, KoderaTokens.Space.s2)
            .kHitTarget()
            .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
    }

    private var loadingRows: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            ForEach(0..<4, id: \.self) { _ in
                HStack(spacing: KoderaTokens.Space.s2) {
                    KSkeleton(width: KoderaTokens.Mobile.Avatar.md, height: KoderaTokens.Mobile.Avatar.md, cornerRadius: KoderaTokens.Radius.full)
                    KSkeleton(width: KoderaTokens.Space.s8 * 4)
                }
                .padding(.horizontal, KoderaTokens.Space.s3)
                .frame(minHeight: kodera.metrics.hitTargetMinimum)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text("workspace.loading"))
    }
}

/// Real member picker for starting a 1:1 or group direct conversation (up to 8 people).
@MainActor
struct NewDirectMessageSheet: View {
    @ObservedObject var controller: DirectMessagesController
    let onSearchDirectory: (String) -> Void
    let onStartDirect: ([String]) async -> Result<(roomId: String, title: String), MatrixClientFailure>
    let onDismiss: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @State private var searchQuery = ""
    @State private var selectedUserIds: [String] = []
    @State private var manualHandle = ""
    @State private var problemKey: String?
    @State private var isOpening = false

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var combinedMembers: [MatrixDirectoryUser] {
        let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        var byId: [String: MatrixDirectoryUser] = [:]
        for member in controller.knownRoster {
            if trimmed.isEmpty {
                byId[member.userId] = member
            } else {
                let hay = MessageSearchMatcher.foldForSearch("\(member.displayName ?? "") \(member.userId)")
                let terms = MessageSearchMatcher.queryTerms(trimmed)
                if terms.isEmpty || terms.allSatisfy({ hay.contains($0) }) {
                    byId[member.userId] = member
                }
            }
        }
        for member in controller.directoryResults where byId[member.userId] == nil {
            byId[member.userId] = member
        }
        return byId.values.sorted {
            ($0.displayName ?? $0.userId).localizedStandardCompare($1.displayName ?? $1.userId) == .orderedAscending
        }
    }

    private var manualEntries: [String] {
        manualHandle
            .split(whereSeparator: { $0.isWhitespace || $0 == "," || $0 == ";" })
            .map(String.init)
            .filter { !$0.isEmpty }
    }

    private var allSelected: [String] {
        var result = selectedUserIds
        for entry in manualEntries where !result.contains(entry) {
            result.append(entry)
        }
        return result
    }

    private var tooManySelected: Bool {
        allSelected.count > DirectConversations.maxDirectPeople
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("directs.new_title", comment: ""),
            onDismiss: onDismiss
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                KTextField(
                    text: $searchQuery,
                    accessibilityLabel: Text("directs.picker_search_placeholder"),
                    prompt: Text("directs.picker_search_placeholder"),
                    clearLabel: Text("input.clear"),
                    onClear: { searchQuery = "" },
                    submitLabel: .search
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .onChange(of: searchQuery) { value in
                    onSearchDirectory(value)
                }

                if controller.isSearchingDirectory {
                    ProgressView()
                        .tint(palette.action)
                }

                if combinedMembers.isEmpty {
                    Text(LocalizedStringKey(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                            ? "directs.picker_empty_roster"
                                            : "directs.picker_no_results"))
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                } else {
                    VStack(spacing: KoderaTokens.Space.s1) {
                        ForEach(combinedMembers) { member in
                            let isSelected = selectedUserIds.contains(member.userId)
                            Button {
                                toggleSelection(member.userId)
                            } label: {
                                HStack(spacing: KoderaTokens.Space.s3) {
                                    KAvatar(
                                        name: member.displayName ?? MatrixTimelineReducer.displayName(fromSender: member.userId),
                                        identity: member.userId,
                                        size: .sm,
                                        isDecorative: true
                                    )
                                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                                        Text(verbatim: member.displayName ?? MatrixTimelineReducer.displayName(fromSender: member.userId))
                                            .koderaTextStyle(.bodyCompact)
                                            .foregroundStyle(palette.ink)
                                        Text(verbatim: member.userId)
                                            .koderaTextStyle(.monoCaption)
                                            .foregroundStyle(palette.ink3)
                                            .lineLimit(1)
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    if isSelected {
                                        KIcon(.check, size: .sm)
                                            .foregroundStyle(palette.accentInk)
                                    }
                                }
                                .padding(.horizontal, KoderaTokens.Space.s3)
                                .padding(.vertical, KoderaTokens.Space.s2)
                                .kHitTarget()
                                .background(
                                    isSelected ? palette.accentSoft : palette.surface,
                                    in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    Text("directs.picker_manual_label")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                    KTextField(
                        text: $manualHandle,
                        accessibilityLabel: Text("directs.picker_manual_label"),
                        prompt: Text("directs.picker_manual_placeholder"),
                        clearLabel: Text("input.clear"),
                        onClear: { manualHandle = "" },
                        submitLabel: .done
                    )
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }

                if let problemKey {
                    KBanner(Text(LocalizedStringKey(problemKey)), tone: .warn)
                } else if tooManySelected {
                    KBanner(Text("directs.error_too_many"), tone: .warn)
                }

                KButton(
                    Text("directs.start_action"),
                    variant: .primary,
                    isLoading: isOpening,
                    isEnabled: !isOpening && !allSelected.isEmpty && !tooManySelected,
                    fullWidth: true
                ) {
                    startConversation()
                }
            }
        }
    }

    private func toggleSelection(_ userId: String) {
        problemKey = nil
        if let idx = selectedUserIds.firstIndex(of: userId) {
            selectedUserIds.remove(at: idx)
        } else if selectedUserIds.count < DirectConversations.maxDirectPeople {
            selectedUserIds.append(userId)
        }
    }

    private func startConversation() {
        let targets = allSelected
        guard !targets.isEmpty, !tooManySelected else { return }
        if targets.contains(where: { !DirectConversations.isMatrixUserId($0) || DirectConversations.isServiceUserId($0) }) {
            problemKey = "directs.error_invalid_handle"
            return
        }
        problemKey = nil
        isOpening = true
        Task {
            let outcome = await onStartDirect(targets)
            isOpening = false
            if case .failure = outcome {
                problemKey = "directs.error_open"
            }
        }
    }
}
