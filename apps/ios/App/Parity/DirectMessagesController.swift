import Foundation
import KoderaClient
import KoderaDomain

/// Session-fenced Direct Messages controller for the Messages tab (`B6`).
///
/// Reuses the workspace's single `MatrixChannelConversationTransport` so refresh-token rotations
/// never race, maintains independent `since` cursors per 50-room chunk, tracks confirmed joined DM
/// rooms strictly from `rooms.join` / create / join outcomes, accumulates `rooms.leave` across all
/// chunks before final pruning, enforces `ConfidentialBoundaryTracker` read-only on DM overview
/// previews (never calling `observeChannel(..., isConfidential: false)` on DMs), and wipes cleanly
/// on every account or workspace boundary.
@MainActor
final class DirectMessagesController: ObservableObject {
    static let maxRoomsPerSyncChunk = 50

    @Published private(set) var summaries: [DirectSummary] = []
    @Published private(set) var pendingInvites: [PendingDirectInvite] = []
    @Published private(set) var knownRoster: [MatrixDirectoryUser] = []
    @Published private(set) var directoryResults: [MatrixDirectoryUser] = []
    @Published private(set) var isRefreshing = false
    @Published private(set) var hasLoadedOnce = false
    @Published private(set) var isSearchingDirectory = false
    @Published private(set) var isMutating = false
    @Published private(set) var errorKey: String?
    /// Monotonically incremented whenever confirmed DM membership or confidentiality changes.
    @Published private(set) var membershipRevision: UInt64 = 0

    private var activeOrganisationId: String?
    private var directMap: [String: [String]] = [:]
    private var roomSnapshots: [String: MatrixDirectRoomSnapshot] = [:]
    /// Rooms with confirmed joined membership (populated ONLY from `rooms.join`, `createDirectRoom`, or `joinRoom`).
    private var confirmedJoinedDirectRoomIds: Set<String> = []
    /// Independent `since` cursor per stable sorted 50-room chunk key.
    private var chunkSinceByKey: [String: String] = [:]
    private var invitesByRoomId: [String: PendingDirectInvite] = [:]
    private var invitesSince: String?
    private var rosterByUserId: [String: MatrixDirectoryUser] = [:]
    private var blockedSenders: Set<String> = []
    private var syncTask: Task<Void, Never>?
    private var activeSyncTaskId: UUID?
    private var directoryTask: Task<Void, Never>?
    private var activeDirectoryTaskId: UUID?
    private var generation: UInt64 = 0

    /// Strictly confirmed joined direct room IDs (never inferred solely from `m.direct`) for search-cache authorization.
    var activeDirectRoomIds: Set<String> {
        confirmedJoinedDirectRoomIds
    }

    /// Resets all direct-message state, invites, roster caches, and cancels in-flight work.
    func resetAll() {
        generation &+= 1
        activeSyncTaskId = nil
        activeDirectoryTaskId = nil
        syncTask?.cancel()
        syncTask = nil
        directoryTask?.cancel()
        directoryTask = nil
        activeOrganisationId = nil
        directMap.removeAll()
        roomSnapshots.removeAll()
        confirmedJoinedDirectRoomIds.removeAll()
        chunkSinceByKey.removeAll()
        invitesByRoomId.removeAll()
        invitesSince = nil
        rosterByUserId.removeAll()
        summaries = []
        pendingInvites = []
        knownRoster = []
        directoryResults = []
        isRefreshing = false
        hasLoadedOnce = false
        isSearchingDirectory = false
        isMutating = false
        errorKey = nil
        membershipRevision &+= 1
    }

    /// Synchronizes direct conversations and pending `is_direct == true` invites for `organisationId`.
    ///
    /// - Parameters:
    ///   - onObserveEncryptedRoom: Called ONLY when Matrix evidence confirms encryption/confidentiality
    ///     on a DM room (`(organisationId, roomId, algorithm)`). Never called for unencrypted DMs.
    ///   - isRoomConfidential: Pure read-only lookup (`isProtected || quarantineReason != nil || unsupportedReason != nil`).
    ///   - onDirectRoomsChanged: Called after sync with `(organisationId, confirmedJoinedDirectRoomIds, leftRoomIds)`
    ///     so the workspace search cache reconciles membership immediately.
    @discardableResult
    func refresh(
        organisationId: String,
        transport: MatrixChannelConversationTransport?,
        allowsSignInPrompt: Bool = false,
        onObserveEncryptedRoom: @escaping @MainActor (String, String, String?) -> Void,
        isRoomConfidential: @escaping @MainActor (String, String) -> Bool,
        onDirectRoomsChanged: (@MainActor (String, Set<String>, Set<String>) -> Void)? = nil
    ) -> Task<Void, Never>? {
        if activeOrganisationId != organisationId {
            resetAll()
            activeOrganisationId = organisationId
        }
        guard let transport else { return nil }
        syncTask?.cancel()
        let currentGen = generation
        let taskId = UUID()
        activeSyncTaskId = taskId
        isRefreshing = true
        errorKey = nil
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generation == currentGen && self.activeSyncTaskId == taskId {
                    self.isRefreshing = false
                    self.activeSyncTaskId = nil
                }
            }
            do throws(MatrixClientFailure) {
                // Step 1: On initial sync, read authoritative `m.direct` account data first.
                if self.invitesSince == nil {
                    let fetched = try await transport.getDirectAccountData(allowsSignInPrompt: allowsSignInPrompt)
                    guard self.generation == currentGen, self.activeSyncTaskId == taskId, !Task.isCancelled else { return }
                    self.directMap = DirectConversations.sanitizeDirectMap(fetched)
                }

                // Step 2: Sync invites + incremental `m.direct` + left rooms (ultra-bounded payload).
                let inviteSync = try await transport.syncDirectInvites(
                    since: self.invitesSince,
                    allowsSignInPrompt: allowsSignInPrompt
                )
                guard self.generation == currentGen, self.activeSyncTaskId == taskId, !Task.isCancelled else { return }
                let wasInitialInvites = (self.invitesSince == nil)
                self.invitesSince = inviteSync.nextBatch
                var accumulatedLeftRooms = inviteSync.leftRoomIds
                self.applyDirectSyncDelta(
                    organisationId: organisationId,
                    ownUserId: transport.ownUserId,
                    updatedDirectMap: inviteSync.directMap,
                    pendingInvites: inviteSync.pendingInvites,
                    replaceAllInvites: wasInitialInvites,
                    leftRoomIds: accumulatedLeftRooms,
                    joinedRooms: [:],
                    onObserveEncryptedRoom: onObserveEncryptedRoom,
                    isRoomConfidential: isRoomConfidential
                )

                // Step 3: Sync ONLY rooms currently listed in `m.direct`, chunked to 50 rooms per request,
                // each chunk maintaining its own independent `since` cursor and accumulating leaves across all chunks.
                let listedRooms = Array(DirectConversations.directRooms(from: self.directMap).keys).sorted()
                var activeChunkKeys: Set<String> = []
                if !listedRooms.isEmpty {
                    var offset = 0
                    while offset < listedRooms.count {
                        let end = min(offset + Self.maxRoomsPerSyncChunk, listedRooms.count)
                        let chunk = Array(listedRooms[offset..<end])
                        offset = end
                        let chunkKey = chunk.joined(separator: "\n")
                        activeChunkKeys.insert(chunkKey)
                        let chunkSince = self.chunkSinceByKey[chunkKey]

                        let roomSync = try await transport.syncDirectRooms(
                            directRoomIds: chunk,
                            since: chunkSince,
                            allowsSignInPrompt: allowsSignInPrompt
                        )
                        guard self.generation == currentGen, self.activeSyncTaskId == taskId, !Task.isCancelled else { return }
                        self.chunkSinceByKey[chunkKey] = roomSync.nextBatch
                        accumulatedLeftRooms.formUnion(roomSync.leftRoomIds)

                        // Apply each chunk immediately with ALL leaves accumulated so far so a later chunk's
                        // `m.direct` can never reintroduce a room pruned by an earlier chunk.
                        self.applyDirectSyncDelta(
                            organisationId: organisationId,
                            ownUserId: transport.ownUserId,
                            updatedDirectMap: roomSync.directMap,
                            pendingInvites: roomSync.pendingInvites,
                            replaceAllInvites: false,
                            leftRoomIds: accumulatedLeftRooms,
                            joinedRooms: roomSync.joinedRooms,
                            onObserveEncryptedRoom: onObserveEncryptedRoom,
                            isRoomConfidential: isRoomConfidential
                        )
                    }
                    // Drop cursors for obsolete chunk partitions and re-enforce accumulated leaves across all chunks.
                    self.chunkSinceByKey = self.chunkSinceByKey.filter { activeChunkKeys.contains($0.key) }
                    if !accumulatedLeftRooms.isEmpty {
                        self.applyDirectSyncDelta(
                            organisationId: organisationId,
                            ownUserId: transport.ownUserId,
                            updatedDirectMap: nil,
                            pendingInvites: [],
                            replaceAllInvites: false,
                            leftRoomIds: accumulatedLeftRooms,
                            joinedRooms: [:],
                            onObserveEncryptedRoom: onObserveEncryptedRoom,
                            isRoomConfidential: isRoomConfidential
                        )
                    }
                } else {
                    self.chunkSinceByKey.removeAll()
                }
                self.hasLoadedOnce = true
                onDirectRoomsChanged?(organisationId, self.confirmedJoinedDirectRoomIds, accumulatedLeftRooms)
            } catch {
                guard self.generation == currentGen, self.activeSyncTaskId == taskId, !Task.isCancelled else { return }
                self.errorKey = "directs.error_load"
            }
        }
        syncTask = task
        return task
    }

    /// Enriches the member picker roster from a joined room's member list.
    func ingestRoomRoster(organisationId: String, roomId: String, transport: MatrixChannelConversationTransport?) {
        guard activeOrganisationId == organisationId, let transport else { return }
        let currentGen = generation
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let members = try? await transport.fetchJoinedMembers(roomId: roomId),
                  self.generation == currentGen, !Task.isCancelled else { return }
            self.mergeRosterUsers(members, ownUserId: transport.ownUserId)
        }
    }

    /// Queries the homeserver user directory for real Matrix user IDs.
    func searchDirectory(query: String, transport: MatrixChannelConversationTransport?) {
        directoryTask?.cancel()
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2, let transport else {
            activeDirectoryTaskId = nil
            directoryResults = []
            isSearchingDirectory = false
            return
        }
        let currentGen = generation
        let taskId = UUID()
        activeDirectoryTaskId = taskId
        isSearchingDirectory = true
        directoryTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generation == currentGen && self.activeDirectoryTaskId == taskId {
                    self.isSearchingDirectory = false
                    self.activeDirectoryTaskId = nil
                }
            }
            try? await Task.sleep(for: .milliseconds(250))
            guard self.generation == currentGen, self.activeDirectoryTaskId == taskId, !Task.isCancelled else { return }
            do {
                let users = try await transport.searchUserDirectory(query: trimmed, limit: 30)
                guard self.generation == currentGen, self.activeDirectoryTaskId == taskId, !Task.isCancelled else { return }
                self.directoryResults = users
            } catch {
                guard self.generation == currentGen, self.activeDirectoryTaskId == taskId, !Task.isCancelled else { return }
                self.directoryResults = []
            }
        }
    }

    func clearDirectorySearch() {
        activeDirectoryTaskId = nil
        directoryTask?.cancel()
        directoryTask = nil
        directoryResults = []
        isSearchingDirectory = false
    }

    /// Opens an existing joined DM with `invitees` or creates a new Synapse-policy-compliant DM room.
    func startDirectConversation(
        organisationId: String,
        invitees: [String],
        transport: MatrixChannelConversationTransport?,
        isRoomConfidential: @escaping @MainActor (String, String) -> Bool = { _, _ in false }
    ) async -> Result<(roomId: String, title: String), MatrixClientFailure> {
        guard let transport else { return .failure(.serviceUnavailable) }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        do throws(MatrixClientFailure) {
            let roomId = try await transport.openOrCreateDirectRoom(
                invitees: invitees,
                knownJoinedRoomIds: confirmedJoinedDirectRoomIds
            )
            guard generation == currentGen else { return .failure(.signedOut) }
            let people = (try? DirectConversations.directPeople(invitees, ownUserId: transport.ownUserId)) ?? invitees
            confirmedJoinedDirectRoomIds.insert(roomId)
            directMap = DirectConversations.withDirect(directMap, roomId: roomId, people: people)
            let title = displayTitle(for: people, roomSnapshot: roomSnapshots[roomId])
            rebuildPublishedState(
                organisationId: organisationId,
                ownUserId: transport.ownUserId,
                isConfidential: { isRoomConfidential(organisationId, $0) }
            )
            return .success((roomId, title))
        } catch {
            if generation == currentGen { errorKey = "directs.error_open" }
            return .failure(error)
        }
    }

    /// Accepts a pending direct-message invitation (`join` + serialized `m.direct` update).
    func acceptInvite(
        _ invite: PendingDirectInvite,
        organisationId: String,
        transport: MatrixChannelConversationTransport?,
        isRoomConfidential: @escaping @MainActor (String, String) -> Bool = { _, _ in false }
    ) async -> Result<String, MatrixClientFailure> {
        guard let transport else { return .failure(.serviceUnavailable) }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        do throws(MatrixClientFailure) {
            try await transport.acceptDirectInvite(roomId: invite.roomId, inviterUserId: invite.inviterUserId)
            guard generation == currentGen else { return .failure(.signedOut) }
            invitesByRoomId.removeValue(forKey: invite.roomId)
            confirmedJoinedDirectRoomIds.insert(invite.roomId)
            directMap = DirectConversations.withDirect(directMap, roomId: invite.roomId, people: [invite.inviterUserId])
            rebuildPublishedState(
                organisationId: organisationId,
                ownUserId: transport.ownUserId,
                isConfidential: { isRoomConfidential(organisationId, $0) }
            )
            return .success(invite.roomId)
        } catch {
            if generation == currentGen { errorKey = "directs.error_invite_action" }
            return .failure(error)
        }
    }

    /// Declines a pending direct-message invitation (`leave` + `m.direct` cleanup).
    func declineInvite(
        _ invite: PendingDirectInvite,
        organisationId: String,
        transport: MatrixChannelConversationTransport?,
        isRoomConfidential: @escaping @MainActor (String, String) -> Bool = { _, _ in false },
        onDirectRoomsChanged: (@MainActor (String, Set<String>, Set<String>) -> Void)? = nil
    ) async {
        guard let transport else { return }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        do {
            try await transport.declineOrLeaveDirectRoom(roomId: invite.roomId)
            guard generation == currentGen else { return }
            invitesByRoomId.removeValue(forKey: invite.roomId)
            roomSnapshots.removeValue(forKey: invite.roomId)
            confirmedJoinedDirectRoomIds.remove(invite.roomId)
            directMap = DirectConversations.withoutDirect(directMap, roomId: invite.roomId)
            rebuildPublishedState(
                organisationId: organisationId,
                ownUserId: transport.ownUserId,
                isConfidential: { isRoomConfidential(organisationId, $0) }
            )
            onDirectRoomsChanged?(organisationId, confirmedJoinedDirectRoomIds, [invite.roomId])
        } catch {
            if generation == currentGen { errorKey = "directs.error_invite_action" }
        }
    }

    /// Shared reducer used by BOTH production sync chunks and unit tests.
    ///
    /// - Preserves unchanged pending invites on incremental updates (`replaceAllInvites == false`).
    /// - Prunes every `rooms.leave` entry from `directMap`, `roomSnapshots`, `confirmedJoinedDirectRoomIds`, and `invitesByRoomId`.
    /// - Populates `confirmedJoinedDirectRoomIds` strictly from actual `rooms.join` snapshots (never from `m.direct` alone).
    /// - Reports ONLY positive encryption evidence via `onObserveEncryptedRoom` and performs PURE read-only
    ///   confidential lookups via `isRoomConfidential` when rebuilding published summaries.
    func applyDirectSyncDelta(
        organisationId: String,
        ownUserId: String,
        updatedDirectMap: [String: [String]]?,
        pendingInvites incomingInvites: [PendingDirectInvite],
        replaceAllInvites: Bool,
        leftRoomIds: Set<String>,
        joinedRooms: [String: MatrixDirectRoomSnapshot],
        onObserveEncryptedRoom: @MainActor (String, String, String?) -> Void = { _, _, _ in },
        isRoomConfidential: @MainActor (String, String) -> Bool = { _, _ in false }
    ) {
        activeOrganisationId = organisationId
        if let updatedDirectMap {
            directMap = DirectConversations.sanitizeDirectMap(updatedDirectMap)
        }
        mergeInvites(incomingInvites, leftRoomIds: leftRoomIds, replaceAll: replaceAllInvites)
        for leftRoom in leftRoomIds {
            roomSnapshots.removeValue(forKey: leftRoom)
            confirmedJoinedDirectRoomIds.remove(leftRoom)
            invitesByRoomId.removeValue(forKey: leftRoom)
            directMap = DirectConversations.withoutDirect(directMap, roomId: leftRoom)
        }
        let listedSet = Set(DirectConversations.directRooms(from: directMap).keys)
        roomSnapshots = roomSnapshots.filter { listedSet.contains($0.key) }
        confirmedJoinedDirectRoomIds = confirmedJoinedDirectRoomIds.intersection(listedSet)
        for (roomId, snap) in joinedRooms where listedSet.contains(roomId) && !leftRoomIds.contains(roomId) {
            confirmedJoinedDirectRoomIds.insert(roomId)
            if snap.isConfidential {
                onObserveEncryptedRoom(organisationId, roomId, snap.encryptionAlgorithm)
            }
            let protected = snap.isConfidential || isRoomConfidential(organisationId, roomId)
            mergeRoomSnapshot(snap, forceConfidential: protected)
        }
        rebuildPublishedState(
            organisationId: organisationId,
            ownUserId: ownUserId,
            isConfidential: { isRoomConfidential(organisationId, $0) }
        )
    }

    /// Test & local injection seam for seeding deterministic direct state through the shared reducer.
    func applySyncSnapshotForTesting(
        organisationId: String,
        directMap: [String: [String]],
        roomSnapshots: [String: MatrixDirectRoomSnapshot],
        pendingInvites: [PendingDirectInvite],
        ownUserId: String,
        isConfidential: (String) -> Bool = { _ in false }
    ) {
        applyDirectSyncDelta(
            organisationId: organisationId,
            ownUserId: ownUserId,
            updatedDirectMap: directMap,
            pendingInvites: pendingInvites,
            replaceAllInvites: true,
            leftRoomIds: [],
            joinedRooms: roomSnapshots,
            onObserveEncryptedRoom: { _, _, _ in },
            isRoomConfidential: { _, roomId in isConfidential(roomId) }
        )
    }

    /// Incremental merge helper delegating directly to the shared production reducer.
    func applyIncrementalDirectUpdate(
        organisationId: String,
        ownUserId: String,
        updatedDirectMap: [String: [String]]?,
        newPendingInvites: [PendingDirectInvite],
        leftRoomIds: Set<String>,
        joinedRooms: [String: MatrixDirectRoomSnapshot],
        isConfidential: (String) -> Bool = { _ in false }
    ) {
        applyDirectSyncDelta(
            organisationId: organisationId,
            ownUserId: ownUserId,
            updatedDirectMap: updatedDirectMap,
            pendingInvites: newPendingInvites,
            replaceAllInvites: false,
            leftRoomIds: leftRoomIds,
            joinedRooms: joinedRooms,
            onObserveEncryptedRoom: { _, _, _ in },
            isRoomConfidential: { _, roomId in isConfidential(roomId) }
        )
    }

    // MARK: - Private Merging

    private func mergeInvites(_ incoming: [PendingDirectInvite], leftRoomIds: Set<String>, replaceAll: Bool) {
        if replaceAll {
            invitesByRoomId.removeAll()
        }
        for left in leftRoomIds {
            invitesByRoomId.removeValue(forKey: left)
        }
        // Any room already confirmed joined is no longer a pending invite.
        for joinedRoom in confirmedJoinedDirectRoomIds {
            invitesByRoomId.removeValue(forKey: joinedRoom)
        }
        for invite in incoming where invite.isDirect && !leftRoomIds.contains(invite.roomId) {
            invitesByRoomId[invite.roomId] = invite
        }
        pendingInvites = invitesByRoomId.values.sorted { $0.inviterDisplayName.localizedStandardCompare($1.inviterDisplayName) == .orderedAscending }
    }

    private func mergeRoomSnapshot(_ incoming: MatrixDirectRoomSnapshot, forceConfidential: Bool) {
        let existing = roomSnapshots[incoming.roomId]
        let confidential = (existing?.isConfidential == true) || incoming.isConfidential || forceConfidential
        var mergedNames = existing?.memberDisplayNames ?? [:]
        for (uid, name) in incoming.memberDisplayNames { mergedNames[uid] = name }
        var mergedAvatars = existing?.memberAvatarUrls ?? [:]
        for (uid, url) in incoming.memberAvatarUrls { mergedAvatars[uid] = url }
        // Text, sender and time describe one message and are taken together: a new message without text must not
        // inherit the text of the previous sender, who may be blocked.
        let hasNewMessage = incoming.lastMessageBody != nil || incoming.lastMessageSender != nil
            || incoming.lastMessageTimestampMs != nil
        let lastMessage = hasNewMessage ? incoming : existing
        roomSnapshots[incoming.roomId] = MatrixDirectRoomSnapshot(
            roomId: incoming.roomId,
            memberDisplayNames: mergedNames,
            memberAvatarUrls: mergedAvatars,
            unreadCount: incoming.unreadCount,
            lastMessageBody: confidential ? nil : lastMessage?.lastMessageBody,
            lastMessageSender: confidential ? nil : lastMessage?.lastMessageSender,
            lastMessageTimestampMs: lastMessage?.lastMessageTimestampMs,
            isConfidential: confidential,
            encryptionAlgorithm: incoming.encryptionAlgorithm ?? existing?.encryptionAlgorithm
        )
    }

    private func mergeRosterUsers(_ users: [MatrixDirectoryUser], ownUserId: String) {
        for user in users where user.userId != ownUserId
            && DirectConversations.isMatrixUserId(user.userId)
            && !DirectConversations.isServiceUserId(user.userId) {
            if let existing = rosterByUserId[user.userId] {
                rosterByUserId[user.userId] = MatrixDirectoryUser(
                    userId: user.userId,
                    displayName: user.displayName ?? existing.displayName,
                    avatarUrl: user.avatarUrl ?? existing.avatarUrl
                )
            } else {
                rosterByUserId[user.userId] = user
            }
        }
        knownRoster = rosterByUserId.values.sorted {
            ($0.displayName ?? $0.userId).localizedStandardCompare($1.displayName ?? $1.userId) == .orderedAscending
        }
    }

    private func rebuildPublishedState(
        organisationId: String,
        ownUserId: String,
        isConfidential: (String) -> Bool
    ) {
        let rooms = DirectConversations.directRooms(from: directMap)
        var built: [DirectSummary] = []
        var rosterUpdates: [MatrixDirectoryUser] = []

        for (roomId, people) in rooms {
            let snap = roomSnapshots[roomId]
            let confidential = (snap?.isConfidential == true) || isConfidential(roomId)
            for userId in people where userId != ownUserId {
                rosterUpdates.append(MatrixDirectoryUser(
                    userId: userId,
                    displayName: snap?.memberDisplayNames[userId],
                    avatarUrl: snap?.memberAvatarUrls[userId]
                ))
            }
            let title = displayTitle(for: people, roomSnapshot: snap)
            let avatar = people.count == 1 ? snap?.memberAvatarUrls[people[0]] : nil
            let excerpt = lastMessageExcerpt(roomId: roomId, isConfidential: confidential)
            built.append(DirectSummary(
                roomId: roomId,
                userIds: people,
                name: title,
                unread: snap?.unreadCount ?? 0,
                avatarMxc: avatar,
                lastMessageExcerpt: excerpt,
                lastMessageTimestampMs: snap?.lastMessageTimestampMs,
                isConfidential: confidential
            ))
        }
        mergeRosterUsers(rosterUpdates, ownUserId: ownUserId)
        built.sort { lhs, rhs in
            if lhs.lastMessageTimestampMs != rhs.lastMessageTimestampMs {
                return (lhs.lastMessageTimestampMs ?? 0) > (rhs.lastMessageTimestampMs ?? 0)
            }
            return lhs.name.localizedStandardCompare(rhs.name) == .orderedAscending
        }
        summaries = built
        pendingInvites = invitesByRoomId.values
            .filter { !confirmedJoinedDirectRoomIds.contains($0.roomId) }
            .sorted { $0.inviterDisplayName.localizedStandardCompare($1.inviterDisplayName) == .orderedAscending }
        membershipRevision &+= 1
    }

    private func lastMessageExcerpt(roomId: String, isConfidential: Bool) -> String? {
        guard !isConfidential, let snap = roomSnapshots[roomId],
              let body = snap.lastMessageBody, !body.isEmpty,
              !(snap.lastMessageSender.map(blockedSenders.contains) ?? false) else { return nil }
        // A reply can repeat what it answers, and so the text of a blocked sender.
        let text = MatrixTimelineReducer.stripReplyFallback(body)
        return text.isEmpty ? nil : MessageSearchMatcher.excerptOf(text, maxLength: 80)
    }

    /// Hides the last message of a conversation when a blocked sender wrote it, and shows it again once unblocked.
    /// The session owns the blocks and clears them itself, so `resetAll()` leaves them alone.
    func setBlockedSenders(_ senders: Set<String>) {
        guard blockedSenders != senders else { return }
        blockedSenders = senders
        summaries = summaries.map { summary in
            DirectSummary(
                roomId: summary.roomId,
                userIds: summary.userIds,
                name: summary.name,
                unread: summary.unread,
                avatarMxc: summary.avatarMxc,
                lastMessageExcerpt: lastMessageExcerpt(roomId: summary.roomId, isConfidential: summary.isConfidential),
                lastMessageTimestampMs: summary.lastMessageTimestampMs,
                isConfidential: summary.isConfidential
            )
        }
    }

    private func displayTitle(for people: [String], roomSnapshot: MatrixDirectRoomSnapshot?) -> String {
        let names = people.map { userId in
            if let displayName = roomSnapshot?.memberDisplayNames[userId], !displayName.isEmpty {
                return displayName
            }
            if let rosterName = rosterByUserId[userId]?.displayName, !rosterName.isEmpty {
                return rosterName
            }
            return MatrixTimelineReducer.displayName(fromSender: userId)
        }
        return names.joined(separator: ", ")
    }
}
