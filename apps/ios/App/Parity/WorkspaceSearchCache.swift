import Foundation
import KoderaClient
import KoderaDomain

/// One cached ordinary-room timeline retained in memory for client-side workspace search.
struct CachedOrdinaryTimeline: Equatable, Sendable {
    let organisationId: String
    let roomKey: String
    let roomTitle: String
    let isDirect: Bool
    let isConfidential: Bool
    let messages: [SearchableMessage]
}

/// One client-side message hit returned by `WorkspaceSearchCache`.
struct WorkspaceMessageSearchHit: Equatable, Identifiable, Sendable {
    let organisationId: String
    let roomKey: String
    let roomTitle: String
    let isDirect: Bool
    let message: SearchableMessage
    let excerpt: String

    var id: String { "\(organisationId):\(roomKey):\(message.id)" }
}

/// Combined client-side search hits across channels, direct conversations, and cached ordinary timelines.
struct WorkspaceSearchResults: Equatable, Sendable {
    let channels: [WorkspaceChannel]
    let directs: [DirectSummary]
    let messages: [WorkspaceMessageSearchHit]
    let hasMoreMessages: Bool

    static let empty = WorkspaceSearchResults(channels: [], directs: [], messages: [], hasMoreMessages: false)
}

/// In-memory client-side search cache for ordinary conversations only.
///
/// Enforces fail-closed confidential/quarantine isolation:
/// - Refuses to cache any room whose `isConfidential != false` or that `ConfidentialBoundaryTracker` marks protected.
/// - Immediately evicts a room's cache whenever it transitions to confidential or quarantined.
/// - Re-checks `!entry.isConfidential && !boundary.isProtected(...)` at every search read.
/// - Wiped completely on sign-out, workspace sign-out, account deletion, organisation switch, or authority loss.
@MainActor
final class WorkspaceSearchCache {
    static let maxCachedRooms = 64
    private var entries: [String: CachedOrdinaryTimeline] = [:]
    private var lruOrder: [String] = []

    private func compositeKey(organisationId: String, roomKey: String) -> String {
        "\(organisationId):\(roomKey)"
    }

    /// Stores ordinary timeline messages for client-side search, or immediately evicts if protected/confidential.
    func recordOrdinaryMessages(
        organisationId: String,
        roomKey: String,
        roomTitle: String,
        isDirect: Bool,
        isConfidential: Bool?,
        boundary: ConfidentialBoundaryTracker,
        messages: [MatrixTimelineMessage]
    ) {
        let key = compositeKey(organisationId: organisationId, roomKey: roomKey)
        guard isConfidential == false,
              !boundary.isProtected(organisationId: organisationId, channelId: roomKey),
              boundary.quarantineReason(organisationId: organisationId, channelId: roomKey) == nil else {
            evictRoom(organisationId: organisationId, roomKey: roomKey)
            return
        }
        let searchable = messages.compactMap { message -> SearchableMessage? in
            guard !message.isRedacted, message.deliveryStatus == .sent else { return nil }
            return SearchableMessage(
                id: message.key,
                eventId: message.eventId,
                body: message.body,
                senderDisplayName: message.senderDisplayName,
                attachmentFilenames: message.attachments.map(\.filename),
                originServerTs: message.originServerTs,
                isRedacted: message.isRedacted
            )
        }
        entries[key] = CachedOrdinaryTimeline(
            organisationId: organisationId,
            roomKey: roomKey,
            roomTitle: roomTitle,
            isDirect: isDirect,
            isConfidential: false,
            messages: searchable
        )
        lruOrder.removeAll { $0 == key }
        lruOrder.append(key)
        while lruOrder.count > Self.maxCachedRooms {
            let oldest = lruOrder.removeFirst()
            entries.removeValue(forKey: oldest)
        }
    }

    /// Immediately evicts a room's cached timeline (e.g. when it becomes confidential or quarantined).
    func evictRoom(organisationId: String, roomKey: String) {
        let key = compositeKey(organisationId: organisationId, roomKey: roomKey)
        entries.removeValue(forKey: key)
        lruOrder.removeAll { $0 == key }
    }

    /// Evicts every room belonging to `organisationId`.
    func clearOrganisation(_ organisationId: String) {
        let prefix = "\(organisationId):"
        entries = entries.filter { !$0.key.hasPrefix(prefix) }
        lruOrder.removeAll { $0.hasPrefix(prefix) }
    }

    /// Clears all cached timelines across all organisations (cross-account / sign-out boundary).
    func clearAll() {
        entries.removeAll()
        lruOrder.removeAll()
    }

    /// For unit tests: number of cached rooms currently held in memory.
    var cachedRoomCount: Int { entries.count }

    /// Searches channels, direct conversations, and cached ordinary timelines strictly on-device.
    /// Re-checks `!isConfidential && !boundary.isProtected(...)` at read time before inspecting any message.
    func search(
        organisationId: String,
        query: String,
        boundary: ConfidentialBoundaryTracker,
        channels: [WorkspaceChannel],
        directs: [DirectSummary],
        isChannelConfidential: (String) -> Bool
    ) -> WorkspaceSearchResults {
        let terms = MessageSearchMatcher.queryTerms(query)
        guard !terms.isEmpty else { return .empty }

        let matchingChannels = channels.filter { channel in
            guard channel.lifecycle == .active else { return false }
            let folded = MessageSearchMatcher.foldForSearch("\(channel.name)\n\(channel.topic)")
            return terms.allSatisfy { folded.contains($0) }
        }

        let matchingDirects = directs.filter { summary in
            let folded = MessageSearchMatcher.foldForSearch(summary.name)
            return terms.allSatisfy { folded.contains($0) }
        }

        var messageHits: [WorkspaceMessageSearchHit] = []
        var hasMore = false
        for (_, entry) in entries {
            guard entry.organisationId == organisationId else { continue }
            // Re-check confidentiality and sticky boundary at read time; evict if newly protected.
            if entry.isConfidential
                || boundary.isProtected(organisationId: organisationId, channelId: entry.roomKey)
                || boundary.quarantineReason(organisationId: organisationId, channelId: entry.roomKey) != nil
                || isChannelConfidential(entry.roomKey) {
                evictRoom(organisationId: organisationId, roomKey: entry.roomKey)
                continue
            }
            let result = MessageSearchMatcher.searchMessages(
                entry.messages,
                query: query,
                limit: MessageSearchMatcher.maxResults
            )
            if result.hasMore { hasMore = true }
            for match in result.matches {
                messageHits.append(WorkspaceMessageSearchHit(
                    organisationId: organisationId,
                    roomKey: entry.roomKey,
                    roomTitle: entry.roomTitle,
                    isDirect: entry.isDirect,
                    message: match,
                    excerpt: MessageSearchMatcher.excerptOf(match.body)
                ))
            }
        }
        messageHits.sort { $0.message.originServerTs > $1.message.originServerTs }
        if messageHits.count > MessageSearchMatcher.maxResults {
            messageHits = Array(messageHits.prefix(MessageSearchMatcher.maxResults))
            hasMore = true
        }
        return WorkspaceSearchResults(
            channels: matchingChannels,
            directs: matchingDirects,
            messages: messageHits,
            hasMoreMessages: hasMore
        )
    }
}
