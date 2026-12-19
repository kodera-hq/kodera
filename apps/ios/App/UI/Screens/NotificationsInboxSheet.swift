import KoderaClient
import SwiftUI

/// Both closures belong to the same signed-in owner and generation, including later retries.
struct NotificationsInboxActions: Identifiable {
    let id = UUID()
    let generation: UInt64
    let list: @MainActor (String?, Int) async -> Result<CoreNotificationPage, CoreSafetyError>
    let markRead: @MainActor ([String], String) async -> Result<Void, CoreSafetyError>
}

struct NotificationsInboxSheet: View {
    let actions: NotificationsInboxActions
    let onDismiss: () -> Void
    @State private var items: [CoreNotificationItem] = []
    @State private var readIDs: Set<String> = []
    @State private var nextCursor: String?
    @State private var hasMore = false
    @State private var loaded = false
    @State private var loading = true
    @State private var loadError: CoreSafetyError?
    @State private var readError: CoreSafetyError?
    @State private var marking = false
    @State private var readSucceeded = false
    @State private var intention: ReadIntention?

    private struct ReadIntention {
        struct Batch {
            let ids: [String]
            let key = UUID().uuidString.lowercased()
        }
        let batches: [Batch]
        var completed = 0
        var remainingIDs: [String] { batches.dropFirst(completed).flatMap(\.ids) }
    }

    private var unreadIDs: [String] { items.filter { $0.isUnread && !readIDs.contains($0.id) }.map(\.id) }
    private var canStartRead: Bool { !loading && !marking && intention == nil }

    var body: some View {
        KSheetContainer(title: String(localized: "notifications.title"), onDismiss: marking ? nil : onDismiss) {
            if loaded {
                KCard {
                    Text(verbatim: String(localized: "notifications.unread_count") + " " + unreadIDs.count.formatted())
                        .font(NativeTypography.emphasis)
                        .fixedSize(horizontal: false, vertical: true)
                    KButton(Text("notifications.mark_all"), variant: .secondary, isLoading: marking,
                            isEnabled: canStartRead && !unreadIDs.isEmpty, fullWidth: true) {
                        startRead(ids: unreadIDs)
                    }
                    .accessibilityHint(Text("notifications.mark_all_hint"))
                }
            }
            if let readError {
                errorBanner(readError)
                if readError.isRetryable, intention != nil {
                    KButton(Text("session.retry"), isEnabled: !loading && !marking, fullWidth: true) { marking = true }
                }
            }
            if readSucceeded {
                KBanner(String(localized: "notifications.marked"), tone: .info, announcesOnAppear: true)
            }
            if loaded && items.isEmpty && !(hasMore && nextCursor != nil) {
                KBanner(Text("notifications.empty"), tone: .info)
            }
            if !items.isEmpty {
                KListGroup {
                    ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                        if index > 0 { KListDivider() }
                        notificationRow(item)
                    }
                }
            }
            if loading {
                ProgressView { Text("notifications.loading").font(NativeTypography.body) }
                    .frame(maxWidth: .infinity)
            }
            if let loadError {
                errorBanner(loadError)
                if loadError.isRetryable {
                    KButton(Text("session.retry"), isEnabled: !loading && !marking && intention == nil, fullWidth: true) { loading = true }
                }
            } else if hasMore && nextCursor != nil {
                KButton(Text("notifications.load_more"), variant: .secondary,
                        isEnabled: !loading && !marking && intention == nil, fullWidth: true) { loading = true }
            }
        }
        .kSheetChrome(detents: [.large])
        .interactiveDismissDisabled(marking)
        .task(id: loading) { if loading { await loadPage() } }
        .task(id: marking) { if marking { await submitRead() } }
    }

    private func notificationRow(_ item: CoreNotificationItem) -> some View {
        let unread = item.isUnread && !readIDs.contains(item.id)
        let status = unread ? String(localized: "notifications.unread") : String(localized: "notifications.read")
        return KSettingsRow(title: title(item.kind), subtitle: subtitle(item.kind) + "\n" + status,
                            value: item.createdAt.formatted(date: .abbreviated, time: .shortened),
                            isEnabled: !unread || canStartRead,
                            action: unread ? { startRead(ids: [item.id]) } : nil)
            .accessibilityHint(unread ? Text("notifications.mark_hint") : Text(""))
    }

    private func errorBanner(_ error: CoreSafetyError) -> some View {
        let message: String
        switch error {
        case .signedOut: message = String(localized: "safety.error.signed_out")
        case .signedOutNotWiped: message = String(localized: "session.not_wiped")
        case .forbidden: message = String(localized: "safety.error.forbidden")
        case .notFound: message = String(localized: "safety.error.missing")
        case .rejected, .conflict, .invalidInput: message = String(localized: "safety.error.refused")
        case .protocolViolation: message = String(localized: "safety.error.response")
        case .unavailable, .identityUnavailable, .transport: message = String(localized: "notifications.error")
        }
        return KBanner(message, tone: .warn, announcesOnAppear: true)
    }

    @MainActor private func loadPage() async {
        loadError = nil
        let result = await actions.list(nextCursor, 50)
        guard !Task.isCancelled else { return }
        loading = false
        switch result {
        case let .success(page):
            var seen = Set(items.map(\.id))
            items.append(contentsOf: page.items.filter { seen.insert($0.id).inserted })
            nextCursor = page.nextCursor
            hasMore = page.hasMore
            loaded = true
            loadError = nil
        case let .failure(error): loadError = error
        }
    }

    private func startRead(ids: [String]) {
        guard canStartRead, !ids.isEmpty else { return }
        let batches = stride(from: 0, to: ids.count, by: 200).map {
            ReadIntention.Batch(ids: Array(ids[$0..<min($0 + 200, ids.count)]))
        }
        intention = ReadIntention(batches: batches)
        readSucceeded = false
        marking = true
    }

    @MainActor private func submitRead() async {
        guard var pending = intention else { marking = false; return }
        readError = nil
        readIDs.formUnion(pending.remainingIDs)
        while pending.completed < pending.batches.count {
            let batch = pending.batches[pending.completed]
            let result = await actions.markRead(batch.ids, batch.key)
            guard !Task.isCancelled else { return }
            switch result {
            case .success:
                pending.completed += 1
                intention = pending
            case let .failure(error):
                // Keep successful batches read; roll back only the unconfirmed part of this intention.
                readIDs.subtract(pending.remainingIDs)
                readError = error
                intention = error.isRetryable ? pending : nil
                marking = false
                return
            }
        }
        intention = nil
        marking = false
        readSucceeded = true
    }

    private func title(_ kind: CoreNotificationKind) -> String {
        switch kind {
        case .mention: String(localized: "notifications.mention.title")
        case .invitation: String(localized: "notifications.invitation.title")
        case .moderation: String(localized: "notifications.moderation.title")
        case .document: String(localized: "notifications.document.title")
        case .reminder: String(localized: "notifications.reminder.title")
        }
    }

    private func subtitle(_ kind: CoreNotificationKind) -> String {
        switch kind {
        case .mention: String(localized: "notifications.mention.subtitle")
        case .invitation: String(localized: "notifications.invitation.subtitle")
        case .moderation: String(localized: "notifications.moderation.subtitle")
        case .document: String(localized: "notifications.document.subtitle")
        case .reminder: String(localized: "notifications.reminder.subtitle")
        }
    }
}
