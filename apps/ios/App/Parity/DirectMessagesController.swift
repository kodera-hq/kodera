import Foundation
import KoderaClient
import KoderaDomain

/// Session-fenced Direct Messages controller for the Messages tab (`B6`).
///
/// Reuses the workspace's single `MatrixChannelConversationTransport` so refresh-token rotations
/// never race, filters rooms strictly to `m.direct`, preserves unchanged pending invites across
/// incremental syncs, prunes rooms removed from `m.direct` or `rooms.leave`, enforces
/// `ConfidentialBoundaryTracker` on DM overview previews, and wipes cleanly on every account
/// or workspace boundary.
@MainActor
final class DirectMessagesController: ObservableObject {
    @Published private(set) var summaries: [DirectSummary] = []
    @Published private(set) var pendingInvites: [PendingDirectInvite] = []
    @Published private(set) var knownRoster: [MatrixDirectoryUser] = []
    @Published private(set) var directoryResults: [MatrixDirectoryUser] = []
    @Published private(set) var isRefreshing = false
    @Published private(set) var isSearchingDirectory = false
    @Published private(set) var isMutating = false
    @Published private(set) var errorKey: String?

    private var activeOrganisationId: String?
    private var directMap: [String: [String]] = [:]
    private var roomSnapshots: [String: MatrixDirectRoomSnapshot] = [:]
    private var invitesByRoomId: [String: PendingDirectInvite] = [:]
    private var invitesSince: String?
    private var roomsSince: String?
    private var rosterByUserId: [String: MatrixDirectoryUser] = [:]
    private var syncTask: Task<Void, Never>?
    private var directoryTask: Task<Void, Never>?
    private var generation: UInt64 = 0

    /// Resets all direct-message state, invites, roster caches, and cancels in-flight work.
    func resetAll() {
        generation &+= 1
        syncTask?.cancel()
        syncTask = nil
        directoryTask?.cancel()
        directoryTask = nil
        activeOrganisationId = nil
        directMap.removeAll()
        roomSnapshots.removeAll()
        invitesByRoomId.removeAll()
        invitesSince = nil
        roomsSince = nil
        rosterByUserId.removeAll()
        summaries = []
        pendingInvites = []
        knownRoster = []
        directoryResults = []
        isRefreshing = false
        isSearchingDirectory = false
        isMutating = false
        errorKey = nil
    }

    /// Synchronizes direct conversations and pending `is_direct == true` invites for `organisationId`.
    func refresh(
        organisationId: String,
        transport: MatrixChannelConversationTransport?,
        allowsSignInPrompt: Bool = false,
        onObserveConfidentialRoom: @escaping @MainActor (String, String, Bool, String?) -> Bool
    ) {
        if activeOrganisationId != organisationId {
            resetAll()
            activeOrganisationId = organisationId
        }
        guard let transport else { return }
        syncTask?.cancel()
        let currentGen = generation
        isRefreshing = true
        errorKey = nil
        syncTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generation == currentGen {
                    self.isRefreshing = false
                }
            }
            do throws(MatrixClientFailure) {
                // Step 1: On initial sync, read authoritative `m.direct` account data first.
                if self.invitesSince == nil {
                    let fetched = try await transport.getDirectAccountData(allowsSignInPrompt: allowsSignInPrompt)
                    guard self.generation == currentGen, !Task.isCancelled else { return }
                    self.directMap = DirectConversations.sanitizeDirectMap(fetched)
                }

                // Step 2: Sync invites + incremental `m.direct` + left rooms (ultra-bounded payload).
                let inviteSync = try await transport.syncDirectInvites(
                    since: self.invitesSince,
                    allowsSignInPrompt: allowsSignInPrompt
                )
                guard self.generation == currentGen, !Task.isCancelled else { return }
                let wasInitialInvites = (self.invitesSince == nil)
                self.invitesSince = inviteSync.nextBatch
                if let updatedMap = inviteSync.directMap {
                    self.directMap = DirectConversations.sanitizeDirectMap(updatedMap)
                }
                self.mergeInvites(
                    inviteSync.pendingInvites,
                    leftRoomIds: inviteSync.leftRoomIds,
                    replaceAll: wasInitialInvites
                )
                for leftRoom in inviteSync.leftRoomIds {
                    self.roomSnapshots.removeValue(forKey: leftRoom)
                    self.directMap = DirectConversations.withoutDirect(self.directMap, roomId: leftRoom)
                }

                // Step 3: Sync ONLY rooms currently listed in `m.direct` (bounded `lazy_load_members` + `limit: 1`).
                let listedRooms = Array(DirectConversations.directRooms(from: self.directMap).keys).sorted()
                let listedSet = Set(listedRooms)
                // Prune any cached room removed from `m.direct`.
                self.roomSnapshots = self.roomSnapshots.filter { listedSet.contains($0.key) }
                if !listedRooms.isEmpty {
                    let roomSync = try await transport.syncDirectRooms(
                        directRoomIds: listedRooms,
                        since: self.roomsSince,
                        allowsSignInPrompt: allowsSignInPrompt
                    )
                    guard self.generation == currentGen, !Task.isCancelled else { return }
                    self.roomsSince = roomSync.nextBatch
                    if let updatedMap = roomSync.directMap {
                        self.directMap = DirectConversations.sanitizeDirectMap(updatedMap)
                    }
                    for leftRoom in roomSync.leftRoomIds {
                        self.roomSnapshots.removeValue(forKey: leftRoom)
                        self.invitesByRoomId.removeValue(forKey: leftRoom)
                    }
                    for (roomId, snap) in roomSync.joinedRooms {
                        let protected = onObserveConfidentialRoom(
                            organisationId,
                            roomId,
                            snap.isConfidential,
                            snap.encryptionAlgorithm
                        )
                        self.mergeRoomSnapshot(snap, forceConfidential: protected)
                    }
                }
                self.rebuildPublishedState(
                    organisationId: organisationId,
                    ownUserId: transport.ownUserId,
                    isConfidential: { roomId in
                        onObserveConfidentialRoom(organisationId, roomId, false, nil)
                    }
                )
            } catch {
                guard self.generation == currentGen, !Task.isCancelled else { return }
                self.errorKey = "directs.error_load"
            }
        }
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
            directoryResults = []
            isSearchingDirectory = false
            return
        }
        let currentGen = generation
        isSearchingDirectory = true
        directoryTask = Task { @MainActor [weak self] in
            guard let self else { return }
            try? await Task.sleep(for: .milliseconds(250))
            guard self.generation == currentGen, !Task.isCancelled else { return }
            defer {
                if self.generation == currentGen {
                    self.isSearchingDirectory = false
                }
            }
            do {
                let users = try await transport.searchUserDirectory(query: trimmed, limit: 30)
                guard self.generation == currentGen, !Task.isCancelled else { return }
                self.directoryResults = users
            } catch {
                guard self.generation == currentGen, !Task.isCancelled else { return }
                self.directoryResults = []
            }
        }
    }

    func clearDirectorySearch() {
        directoryTask?.cancel()
        directoryResults = []
        isSearchingDirectory = false
    }

    /// Opens an existing joined DM with `invitees` or creates a new Synapse-policy-compliant DM room.
    func startDirectConversation(
        organisationId: String,
        invitees: [String],
        transport: MatrixChannelConversationTransport?
    ) async -> Result<(roomId: String, title: String), MatrixClientFailure> {
        guard let transport else { return .failure(.serviceUnavailable) }
        let currentGen = generation
        isMutating = true
        errorKey = nil
        defer {
            if generation == currentGen { isMutating = false }
        }
        do throws(MatrixClientFailure) {
            let knownJoined = Set(roomSnapshots.keys)
            let roomId = try await transport.openOrCreateDirectRoom(
                invitees: invitees,
                knownJoinedRoomIds: knownJoined
            )
            guard generation == currentGen else { return .failure(.signedOut) }
            let people = (try? DirectConversations.directPeople(invitees, ownUserId: transport.ownUserId)) ?? invitees
            directMap = DirectConversations.withDirect(directMap, roomId: roomId, people: people)
            let title = displayTitle(for: people, roomSnapshot: roomSnapshots[roomId])
            rebuildPublishedState(organisationId: organisationId, ownUserId: transport.ownUserId, isConfidential: { _ in false })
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
        transport: MatrixChannelConversationTransport?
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
            directMap = DirectConversations.withDirect(directMap, roomId: invite.roomId, people: [invite.inviterUserId])
            rebuildPublishedState(organisationId: organisationId, ownUserId: transport.ownUserId, isConfidential: { _ in false })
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
        transport: MatrixChannelConversationTransport?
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
            directMap = DirectConversations.withoutDirect(directMap, roomId: invite.roomId)
            rebuildPublishedState(organisationId: organisationId, ownUserId: transport.ownUserId, isConfidential: { _ in false })
        } catch {
            if generation == currentGen { errorKey = "directs.error_invite_action" }
        }
    }

    /// Test & local injection seam for seeding deterministic direct state.
    func applySyncSnapshotForTesting(
        organisationId: String,
        directMap: [String: [String]],
        roomSnapshots: [String: MatrixDirectRoomSnapshot],
        pendingInvites: [PendingDirectInvite],
        ownUserId: String,
        isConfidential: (String) -> Bool = { _ in false }
    ) {
        activeOrganisationId = organisationId
        self.directMap = DirectConversations.sanitizeDirectMap(directMap)
        self.roomSnapshots = roomSnapshots
        self.invitesByRoomId = Dictionary(uniqueKeysWithValues: pendingInvites.filter(\.isDirect).map { ($0.roomId, $0) })
        rebuildPublishedState(organisationId: organisationId, ownUserId: ownUserId, isConfidential: isConfidential)
    }

    /// Incremental merge helper exposed for unit testing incremental invite preservation and pruning.
    func applyIncrementalDirectUpdate(
        organisationId: String,
        ownUserId: String,
        updatedDirectMap: [String: [String]]?,
        newPendingInvites: [PendingDirectInvite],
        leftRoomIds: Set<String>,
        joinedRooms: [String: MatrixDirectRoomSnapshot],
        isConfidential: (String) -> Bool = { _ in false }
    ) {
        activeOrganisationId = organisationId
        if let updatedDirectMap {
            directMap = DirectConversations.sanitizeDirectMap(updatedDirectMap)
        }
        mergeInvites(newPendingInvites, leftRoomIds: leftRoomIds, replaceAll: false)
        for left in leftRoomIds {
            roomSnapshots.removeValue(forKey: left)
            directMap = DirectConversations.withoutDirect(directMap, roomId: left)
        }
        let listedSet = Set(DirectConversations.directRooms(from: directMap).keys)
        roomSnapshots = roomSnapshots.filter { listedSet.contains($0.key) }
        for (_, snap) in joinedRooms where listedSet.contains(snap.roomId) {
            mergeRoomSnapshot(snap, forceConfidential: isConfidential(snap.roomId))
        }
        rebuildPublishedState(organisationId: organisationId, ownUserId: ownUserId, isConfidential: isConfidential)
    }

    // MARK: - Private Merging

    private func mergeInvites(_ incoming: [PendingDirectInvite], leftRoomIds: Set<String>, replaceAll: Bool) {
        if replaceAll {
            invitesByRoomId.removeAll()
        }
        for left in leftRoomIds {
            invitesByRoomId.removeValue(forKey: left)
        }
        // Any room already listed in `m.direct` and joined is no longer a pending invite.
        for joinedRoom in roomSnapshots.keys {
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
        roomSnapshots[incoming.roomId] = MatrixDirectRoomSnapshot(
            roomId: incoming.roomId,
            memberDisplayNames: mergedNames,
            memberAvatarUrls: mergedAvatars,
            unreadCount: incoming.unreadCount,
            lastMessageBody: confidential ? nil : (incoming.lastMessageBody ?? existing?.lastMessageBody),
            lastMessageSender: confidential ? nil : (incoming.lastMessageSender ?? existing?.lastMessageSender),
            lastMessageTimestampMs: incoming.lastMessageTimestampMs ?? existing?.lastMessageTimestampMs,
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
            let excerpt: String?
            if !confidential, let body = snap?.lastMessageBody, !body.isEmpty {
                excerpt = MessageSearchMatcher.excerptOf(body, maxLength: 80)
            } else {
                excerpt = nil
            }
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
            .filter { !rooms.keys.contains($0.roomId) }
            .sorted { $0.inviterDisplayName.localizedStandardCompare($1.inviterDisplayName) == .orderedAscending }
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
