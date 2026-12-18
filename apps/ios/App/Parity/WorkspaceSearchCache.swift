import Foundation
import KoderaClient
import KoderaDomain

/// One searchable message with its NFD-folded haystack precomputed on cache insertion.
struct PrecomputedSearchMessage: Equatable, Sendable {
    let message: SearchableMessage
    let foldedHaystack: String

    init(message: SearchableMessage) {
        self.message = message
        let attachments = message.attachmentFilenames.joined(separator: "\n")
        self.foldedHaystack = MessageSearchMatcher.foldForSearch(
            "\(message.body)\n\(message.senderDisplayName)\n\(attachments)"
        )
    }
}

/// One cached ordinary-room timeline retained in memory for client-side workspace search.
struct CachedOrdinaryTimeline: Equatable, Sendable {
    let organisationId: String
    let roomKey: String
    let roomTitle: String
    let isDirect: Bool
    let isConfidential: Bool
    let messages: [PrecomputedSearchMessage]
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

/// Immutable snapshot passed off the MainActor to perform bounded client-side matching.
struct WorkspaceSearchSnapshot: Sendable {
    let revision: UInt64
    let channels: [WorkspaceChannel]
    let directs: [DirectSummary]
    let timelines: [CachedOrdinaryTimeline]
}

/// In-memory client-side search cache for ordinary conversations only.
///
/// Enforces fail-closed confidential/quarantine AND active-membership isolation:
/// - Refuses to cache any room whose `isConfidential != false` or that `ConfidentialBoundaryTracker` marks protected.
/// - Immediately evicts a room's cache whenever it transitions to confidential/quarantined, leaves `activeChannelIds`
///   or `joinedDirectRoomIds`, or loses authority.
/// - Requires positive membership in the current active channel / joined DM sets AND re-checks
///   `!entry.isConfidential && !boundary.isProtected(...)` at every search read.
/// - Precomputes folded haystacks on insert and executes search matching off the MainActor on immutable snapshots.
/// - Wiped completely on sign-out, workspace sign-out, account deletion, organisation switch, or authority loss.
@MainActor
final class WorkspaceSearchCache: ObservableObject {
    static let maxCachedRooms = 64
    private var entries: [String: CachedOrdinaryTimeline] = [:]
    private var lruOrder: [String] = []
    @Published private(set) var revision: UInt64 = 0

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
              boundary.quarantineReason(organisationId: organisationId, channelId: roomKey) == nil,
              boundary.unsupportedReason(organisationId: organisationId, channelId: roomKey) == nil else {
            evictRoom(organisationId: organisationId, roomKey: roomKey)
            return
        }
        let precomputed = messages.compactMap { message -> PrecomputedSearchMessage? in
            guard !message.isRedacted, message.deliveryStatus == .sent else { return nil }
            let searchable = SearchableMessage(
                id: message.key,
                eventId: message.eventId,
                body: message.body,
                senderDisplayName: message.senderDisplayName,
                attachmentFilenames: message.attachments.map(\.filename),
                originServerTs: message.originServerTs,
                isRedacted: message.isRedacted
            )
            return PrecomputedSearchMessage(message: searchable)
        }
        entries[key] = CachedOrdinaryTimeline(
            organisationId: organisationId,
            roomKey: roomKey,
            roomTitle: roomTitle,
            isDirect: isDirect,
            isConfidential: false,
            messages: precomputed
        )
        lruOrder.removeAll { $0 == key }
        lruOrder.append(key)
        while lruOrder.count > Self.maxCachedRooms {
            let oldest = lruOrder.removeFirst()
            entries.removeValue(forKey: oldest)
        }
        revision &+= 1
    }

    /// Reconciles cached rooms against authoritative active channel IDs and/or joined DM room IDs.
    /// Any cached channel missing from `activeChannelIds` or DM missing from `joinedDirectRoomIds` is evicted immediately.
    func reconcileActiveRooms(
        organisationId: String,
        activeChannelIds: Set<String>? = nil,
        joinedDirectRoomIds: Set<String>? = nil
    ) {
        var keysToRemove: [String] = []
        for (key, entry) in entries where entry.organisationId == organisationId {
            if !entry.isDirect, let activeChannelIds, !activeChannelIds.contains(entry.roomKey) {
                keysToRemove.append(key)
            } else if entry.isDirect, let joinedDirectRoomIds, !joinedDirectRoomIds.contains(entry.roomKey) {
                keysToRemove.append(key)
            }
        }
        guard !keysToRemove.isEmpty else { return }
        let removeSet = Set(keysToRemove)
        for key in keysToRemove {
            entries.removeValue(forKey: key)
        }
        lruOrder.removeAll { removeSet.contains($0) }
        revision &+= 1
    }

    /// Immediately evicts a room's cached timeline (e.g. when it becomes confidential, quarantined, left, or loses access).
    func evictRoom(organisationId: String, roomKey: String) {
        let key = compositeKey(organisationId: organisationId, roomKey: roomKey)
        let removed = entries.removeValue(forKey: key) != nil
        lruOrder.removeAll { $0 == key }
        if removed {
            revision &+= 1
        }
    }

    /// Evicts every room belonging to `organisationId`.
    func clearOrganisation(_ organisationId: String) {
        let prefix = "\(organisationId):"
        let before = entries.count
        entries = entries.filter { !$0.key.hasPrefix(prefix) }
        lruOrder.removeAll { $0.hasPrefix(prefix) }
        if entries.count != before {
            revision &+= 1
        }
    }

    /// Clears all cached timelines across all organisations (cross-account / sign-out / authority-loss boundary).
    func clearAll() {
        entries.removeAll()
        lruOrder.removeAll()
        revision &+= 1
    }

    /// For unit tests: number of cached rooms currently held in memory.
    var cachedRoomCount: Int { entries.count }

    /// Builds an immutable, security-checked & membership-reconciled search snapshot on the MainActor.
    ///
    /// - Requires explicit `channel.isConfidential == false` (treats `nil` / unknown as NOT ordinary/searchable).
    /// - Requires confirmed joined DM membership (`confirmedJoinedDirectRoomIds`) for DM timelines.
    func makeSearchSnapshot(
        organisationId: String,
        boundary: ConfidentialBoundaryTracker,
        channels: [WorkspaceChannel],
        directs: [DirectSummary],
        confirmedJoinedDirectRoomIds: Set<String>? = nil,
        isChannelConfidential: (String) -> Bool
    ) -> WorkspaceSearchSnapshot {
        let activeChannels = channels.filter { $0.lifecycle == .active }
        // Only channels explicitly confirmed ordinary (`isConfidential == false`) may expose cached messages.
        let ordinaryActiveChannelIds = Set(
            activeChannels
                .filter { $0.isConfidential == false }
                .map(\.id)
        )
        let allowedDirectRoomIds = confirmedJoinedDirectRoomIds ?? Set(directs.map(\.roomId))

        var eligibleTimelines: [CachedOrdinaryTimeline] = []
        var staleKeys: [String] = []
        for (key, entry) in entries {
            guard entry.organisationId == organisationId else { continue }
            let hasActiveOrdinaryMembership = entry.isDirect
                ? allowedDirectRoomIds.contains(entry.roomKey)
                : ordinaryActiveChannelIds.contains(entry.roomKey)
            let isProtected = entry.isConfidential
                || boundary.isProtected(organisationId: organisationId, channelId: entry.roomKey)
                || boundary.quarantineReason(organisationId: organisationId, channelId: entry.roomKey) != nil
                || boundary.unsupportedReason(organisationId: organisationId, channelId: entry.roomKey) != nil
                || isChannelConfidential(entry.roomKey)
            if !hasActiveOrdinaryMembership || isProtected {
                staleKeys.append(key)
                continue
            }
            eligibleTimelines.append(entry)
        }
        if !staleKeys.isEmpty {
            let removeSet = Set(staleKeys)
            for key in staleKeys {
                entries.removeValue(forKey: key)
            }
            lruOrder.removeAll { removeSet.contains($0) }
            revision &+= 1
        }
        return WorkspaceSearchSnapshot(
            revision: revision,
            channels: activeChannels,
            directs: directs.filter { allowedDirectRoomIds.contains($0.roomId) },
            timelines: eligibleTimelines
        )
    }

    /// Synchronous client-side search (strictly on-device, enforcing membership & confidential re-checks).
    func search(
        organisationId: String,
        query: String,
        boundary: ConfidentialBoundaryTracker,
        channels: [WorkspaceChannel],
        directs: [DirectSummary],
        confirmedJoinedDirectRoomIds: Set<String>? = nil,
        isChannelConfidential: (String) -> Bool
    ) -> WorkspaceSearchResults {
        let terms = MessageSearchMatcher.queryTerms(query)
        guard !terms.isEmpty else { return .empty }
        let snapshot = makeSearchSnapshot(
            organisationId: organisationId,
            boundary: boundary,
            channels: channels,
            directs: directs,
            confirmedJoinedDirectRoomIds: confirmedJoinedDirectRoomIds,
            isChannelConfidential: isChannelConfidential
        )
        return Self.executeSearch(snapshot: snapshot, terms: terms)
    }

    /// Off-MainActor cancellable client-side search over an immutable, membership-verified snapshot.
    /// Discards results if cancelled or if the cache revision changed (e.g. sign-out, eviction, authority loss).
    func searchAsync(
        organisationId: String,
        query: String,
        boundary: ConfidentialBoundaryTracker,
        channels: [WorkspaceChannel],
        directs: [DirectSummary],
        confirmedJoinedDirectRoomIds: Set<String>? = nil,
        isChannelConfidential: (String) -> Bool
    ) async -> WorkspaceSearchResults {
        let terms = MessageSearchMatcher.queryTerms(query)
        guard !terms.isEmpty else { return .empty }
        let snapshot = makeSearchSnapshot(
            organisationId: organisationId,
            boundary: boundary,
            channels: channels,
            directs: directs,
            confirmedJoinedDirectRoomIds: confirmedJoinedDirectRoomIds,
            isChannelConfidential: isChannelConfidential
        )
        let capturedRevision = snapshot.revision
        let computed = await Task.detached(priority: .userInitiated) {
            Self.executeSearch(snapshot: snapshot, terms: terms)
        }.value
        guard !Task.isCancelled, self.revision == capturedRevision else {
            return .empty
        }
        return computed
    }

    /// Pure matching engine running safely off the MainActor against precomputed haystacks.
    nonisolated static func executeSearch(
        snapshot: WorkspaceSearchSnapshot,
        terms: [String]
    ) -> WorkspaceSearchResults {
        guard !terms.isEmpty, !Task.isCancelled else { return .empty }

        let matchingChannels = snapshot.channels.filter { channel in
            let folded = MessageSearchMatcher.foldForSearch("\(channel.name)\n\(channel.topic)")
            return terms.allSatisfy { folded.contains($0) }
        }

        let matchingDirects = snapshot.directs.filter { summary in
            let folded = MessageSearchMatcher.foldForSearch(summary.name)
            return terms.allSatisfy { folded.contains($0) }
        }

        var messageHits: [WorkspaceMessageSearchHit] = []
        var hasMore = false
        let limit = MessageSearchMatcher.maxResults

        for timeline in snapshot.timelines {
            if Task.isCancelled { return .empty }
            var roomMatches: [SearchableMessage] = []
            for entry in timeline.messages where !entry.message.isRedacted {
                if terms.allSatisfy({ entry.foldedHaystack.contains($0) }) {
                    roomMatches.append(entry.message)
                }
            }
            if roomMatches.isEmpty { continue }
            roomMatches.sort { $0.originServerTs > $1.originServerTs }
            if roomMatches.count > limit {
                hasMore = true
                roomMatches = Array(roomMatches.prefix(limit))
            }
            for match in roomMatches {
                messageHits.append(WorkspaceMessageSearchHit(
                    organisationId: timeline.organisationId,
                    roomKey: timeline.roomKey,
                    roomTitle: timeline.roomTitle,
                    isDirect: timeline.isDirect,
                    message: match,
                    excerpt: MessageSearchMatcher.excerptOf(match.body)
                ))
            }
        }
        messageHits.sort { $0.message.originServerTs > $1.message.originServerTs }
        if messageHits.count > limit {
            messageHits = Array(messageHits.prefix(limit))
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
