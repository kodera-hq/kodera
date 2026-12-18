import SwiftUI
import KoderaClient
import KoderaDomain

/// On-device workspace search sheet (`B7`) searching channels, direct messages, and cached ordinary timelines.
/// Never queries any server search endpoint, runs matching off the MainActor per query revision,
/// and re-checks confidential/quarantine and active-membership boundaries on every read.
@MainActor
struct WorkspaceSearchSheet: View {
    /// Changes whenever search cache, workspace membership/confidentiality, or DM membership changes
    /// so already-displayed results immediately recompute or clear.
    let invalidationToken: String
    let search: @MainActor (String) async -> WorkspaceSearchResults
    let onSelectChannel: (WorkspaceChannel) -> Void
    let onSelectDirect: (DirectSummary) -> Void
    let onSelectMessageHit: (WorkspaceMessageSearchHit) -> Void
    let onDismiss: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @State private var query = ""
    @State private var results: WorkspaceSearchResults = .empty

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var trimmedLength: Int {
        MessageSearchMatcher.foldForSearch(query).trimmingCharacters(in: CharacterSet(charactersIn: " ")).count
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("search.workspace_title", comment: ""),
            onDismiss: onDismiss
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                KTextField(
                    text: $query,
                    accessibilityLabel: Text("search.workspace_placeholder"),
                    prompt: Text("search.workspace_placeholder"),
                    clearLabel: Text("input.clear"),
                    onClear: {
                        query = ""
                        results = .empty
                    },
                    submitLabel: .search,
                    focusOnAppear: true
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()

                if trimmedLength < MessageSearchMatcher.minQueryLength {
                    Text("search.min_chars_hint")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                } else if results.channels.isEmpty && results.directs.isEmpty && results.messages.isEmpty {
                    KEmptyState(
                        icon: .search,
                        title: Text("search.no_results_title"),
                        message: Text("search.no_results_body")
                    )
                } else {
                    if !results.channels.isEmpty {
                        KSectionHeader(NSLocalizedString("workspace.tab_channels", comment: ""))
                        ForEach(results.channels, id: \.id) { channel in
                            Button {
                                onDismiss()
                                onSelectChannel(channel)
                            } label: {
                                HStack(spacing: KoderaTokens.Space.s2) {
                                    KIcon(channel.isConfidential == true ? .lock : (channel.kind == .audio ? .voice : .hash), size: .sm)
                                        .foregroundStyle(palette.ink3)
                                    Text(verbatim: channel.name)
                                        .koderaTextStyle(.bodyCompact)
                                        .foregroundStyle(palette.ink)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    KIcon(.chevronRight, size: .sm)
                                        .foregroundStyle(palette.ink3)
                                }
                                .padding(.horizontal, KoderaTokens.Space.s3)
                                .padding(.vertical, KoderaTokens.Space.s2)
                                .kHitTarget()
                                .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    if !results.directs.isEmpty {
                        KSectionHeader(NSLocalizedString("workspace.tab_messages", comment: ""))
                        ForEach(results.directs) { summary in
                            Button {
                                onDismiss()
                                onSelectDirect(summary)
                            } label: {
                                HStack(spacing: KoderaTokens.Space.s2) {
                                    KAvatar(name: summary.name, identity: summary.userIds.first ?? summary.roomId, size: .sm, isDecorative: true)
                                    Text(verbatim: summary.name)
                                        .koderaTextStyle(.bodyCompact)
                                        .foregroundStyle(palette.ink)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    KIcon(.chevronRight, size: .sm)
                                        .foregroundStyle(palette.ink3)
                                }
                                .padding(.horizontal, KoderaTokens.Space.s3)
                                .padding(.vertical, KoderaTokens.Space.s2)
                                .kHitTarget()
                                .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    if !results.messages.isEmpty {
                        KSectionHeader(NSLocalizedString("search.section_messages", comment: ""))
                        ForEach(results.messages) { hit in
                            Button {
                                onDismiss()
                                onSelectMessageHit(hit)
                            } label: {
                                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                                    HStack(spacing: KoderaTokens.Space.s2) {
                                        Text(verbatim: hit.isDirect ? hit.roomTitle : "#\(hit.roomTitle)")
                                            .koderaTextStyle(.caption)
                                            .foregroundStyle(palette.accentInk)
                                        Text(verbatim: hit.message.senderDisplayName)
                                            .koderaTextStyle(.caption)
                                            .foregroundStyle(palette.ink2)
                                    }
                                    Text(verbatim: hit.excerpt)
                                        .koderaTextStyle(.bodyCompact)
                                        .foregroundStyle(palette.ink)
                                        .lineLimit(2)
                                        .multilineTextAlignment(.leading)
                                }
                                .padding(KoderaTokens.Space.s3)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .kHitTarget()
                                .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                            }
                            .buttonStyle(.plain)
                        }
                        if results.hasMoreMessages {
                            Text("search.more_results_hint")
                                .koderaTextStyle(.caption)
                                .foregroundStyle(palette.ink3)
                        }
                    }
                }
            }
        }
        .onChange(of: invalidationToken) { _ in
            // Synchronously hide stale/evicted/confidential hits before async recomputation runs.
            results = .empty
        }
        .task(id: "\(query)|\(invalidationToken)") {
            results = .empty
            if trimmedLength < MessageSearchMatcher.minQueryLength {
                return
            }
            let computed = await search(query)
            guard !Task.isCancelled else { return }
            results = computed
        }
    }
}
