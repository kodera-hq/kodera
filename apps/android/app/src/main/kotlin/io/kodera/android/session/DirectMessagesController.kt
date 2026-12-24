package io.kodera.android.session

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.R
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.MatrixDirectSyncSnapshot
import io.kodera.android.client.MatrixDirectoryUser
import io.kodera.android.client.MembershipsOutcome
import io.kodera.android.client.SessionFence
import io.kodera.android.client.WorkspaceMemberDirectoryEntry
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectMap
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.MessageSearchMatcher
import io.kodera.android.domain.PendingDirectInvite
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Session-fenced controller for the `Messages` tab (`B6`):
 * - Syncs `m.direct` account data, pending `is_direct` DM invitations, and joined DM summaries
 * - Accepts (`join` + atomic fail-closed `m.direct` RMW) or declines (`leave`) pending DM invites
 * - Searches the Matrix user directory (`/_matrix/client/v3/user_directory/search`) plus known DM peers
 *   so starting a DM always uses verified Matrix user IDs
 */
class DirectMessagesController internal constructor(
    val organisationId: String,
    private val transportProvider: () -> ChannelConversationTransport?,
    private val fetchDirectory: (String) -> MembershipsOutcome = { MembershipsOutcome.Unavailable(io.kodera.android.client.MembershipsFailure.ServiceUnavailable) },
    private val mainExecutor: Executor = Executor { it.run() },
    private val workerExecutor: Executor = Executor { it.run() },
    private val fence: SessionFence = SessionFence(),
    private val onEncryptedRoomsObserved: ((Set<String>) -> Unit)? = null,
) {
    private val lock = Any()
    private var sinceToken: String? = null
    private var directMap: DirectMap = emptyMap()
    private var encryptedRoomIds: Set<String> = emptySet()
    private val directorySearchSequence = AtomicLong(0L)
    @Volatile private var closed = false

    /** The conversations and the invitations of one moment: a room is never in both, nor lost between them. */
    private data class DirectOverview(
        val directs: List<DirectSummary> = emptyList(),
        val invites: List<PendingDirectInvite> = emptyList(),
    )

    /**
     * What the server said; [directs] and [pendingInvites] are what this person may see of it.
     * Replaced as a whole, and only while holding [lock].
     */
    private var overview by mutableStateOf(DirectOverview())

    /** Grows with each invitation answered or conversation created: a refresh begun before one is out of date. */
    private var mutationRevision = 0L
    private var hiddenSenders by mutableStateOf<Set<String>>(emptySet())

    /** A conversation with a blocked person stays listed, so it can be reopened, but shows none of their words. */
    val directs: List<DirectSummary>
        get() {
            val loaded = overview.directs
            val hidden = hiddenSenders
            if (hidden.isEmpty()) return loaded
            return loaded.map { dm ->
                when {
                    dm.userIds.isNotEmpty() && dm.userIds.all { it in hidden } -> dm.withoutPreview().copy(unread = 0)
                    // A group can hold people its list of peers does not name.
                    dm.lastPreviewSender in hidden || dm.userIds.any { it in hidden } -> dm.withoutPreview()
                    else -> dm
                }
            }
        }

    val pendingInvites: List<PendingDirectInvite>
        get() {
            val loaded = overview.invites
            val hidden = hiddenSenders
            return if (hidden.isEmpty()) loaded else loaded.filterNot { it.inviterUserId in hidden }
        }

    /**
     * Hides these Matrix users' previews and invitations at once; restores those of anyone no longer listed.
     * Recorded whether or not this controller is active, so that no change is lost.
     */
    internal fun hideSenders(senders: Set<String>) {
        hiddenSenders = senders
    }

    var directoryMembers by mutableStateOf<List<WorkspaceMemberDirectoryEntry>>(emptyList())
        private set

    var directoryUsers by mutableStateOf<List<MatrixDirectoryUser>>(emptyList())
        private set

    var isLoading by mutableStateOf(false)
        private set

    /** True once at least one DM sync attempt has completed (distinguishes uninitialized vs loaded-empty). */
    var hasLoadedOnce by mutableStateOf(false)
        private set

    var isLoadingDirectory by mutableStateOf(false)
        private set

    var isSearchingDirectory by mutableStateOf(false)
        private set

    var isMutating by mutableStateOf(false)
        private set

    @get:StringRes
    var errorRes by mutableStateOf<Int?>(null)
        private set

    val isActive: Boolean get() = !closed && !fence.isInvalidated

    /** Immediately scrubs cached plaintext preview and flags [roomId] as encrypted/protected. */
    fun markRoomProtected(roomId: String) {
        if (!isActive) return
        synchronized(lock) {
            encryptedRoomIds = encryptedRoomIds + roomId
            overview = overview.copy(directs = overview.directs.map(::withoutProtectedPreview))
        }
    }

    /** Call while holding [lock]. */
    private fun withoutProtectedPreview(dm: DirectSummary): DirectSummary =
        if (dm.roomId in encryptedRoomIds) dm.withoutPreview() else dm

    /** [overview] once [snapshot] is applied to it. Call while holding [lock], after [directMap] and [encryptedRoomIds]. */
    private fun overviewWith(snapshot: MatrixDirectSyncSnapshot, wasInitialSync: Boolean): DirectOverview {
        val activeDirectRoomIds = snapshot.directMap?.let { DirectConversations.directRooms(directMap).keys }
        fun isListed(roomId: String) =
            roomId !in snapshot.leftRoomIds && (activeDirectRoomIds == null || roomId in activeDirectRoomIds)

        val byRoom = LinkedHashMap<String, DirectSummary>()
        for (dm in overview.directs + snapshot.joinedDirects) {
            if (isListed(dm.roomId)) byRoom[dm.roomId] = withoutProtectedPreview(dm)
        }
        // An initial sync names every pending invitation; a later one names only the new ones.
        val known = if (wasInitialSync) emptyList() else overview.invites
        val invites = LinkedHashMap<String, PendingDirectInvite>()
        for (invite in known + snapshot.pendingInvites) {
            if (invite.isDirect && invite.roomId !in byRoom && invite.roomId !in snapshot.leftRoomIds) {
                invites[invite.roomId] = invite
            }
        }
        return DirectOverview(
            directs = byRoom.values.sortedByDescending { it.lastTimestampMs ?: 0L },
            invites = invites.values.toList(),
        )
    }

    fun refresh() {
        if (!isActive || isLoading) return
        val transport = transportProvider() ?: run {
            hasLoadedOnce = true
            errorRes = R.string.direct_messages_load_error
            return
        }
        isLoading = true
        errorRes = null
        val (since, currentMap, revision) = synchronized(lock) { Triple(sinceToken, directMap, mutationRevision) }
        val notifiedEncrypted = HashSet<String>()
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                transport.syncDirectOverview(
                    since = since,
                    existingDirectMap = currentMap,
                    syncFence = fence,
                    onEncryptedRoomsObserved = { observedEncrypted ->
                        if (observedEncrypted.isNotEmpty()) {
                            mainExecutor.execute {
                                if (!isActive) return@execute
                                val fresh = synchronized(lock) {
                                    observedEncrypted.filterTo(LinkedHashSet()) { notifiedEncrypted.add(it) }
                                }
                                if (fresh.isNotEmpty()) {
                                    fresh.forEach(::markRoomProtected)
                                    this@DirectMessagesController.onEncryptedRoomsObserved?.invoke(fresh)
                                }
                            }
                        }
                    },
                )
            }
            mainExecutor.execute {
                if (!isActive) return@execute
                isLoading = false
                result.onSuccess { snapshot ->
                    val (isOutdated, remainingEncrypted) = synchronized(lock) {
                        // A room once seen encrypted stays protected, however old the answer that said so.
                        encryptedRoomIds = encryptedRoomIds + snapshot.encryptedRoomIds
                        val outdated = mutationRevision != revision
                        if (outdated) {
                            overview = overview.copy(directs = overview.directs.map(::withoutProtectedPreview))
                        } else {
                            sinceToken = snapshot.nextBatch
                            snapshot.directMap?.let { directMap = it }
                            overview = overviewWith(snapshot, wasInitialSync = since == null)
                        }
                        outdated to snapshot.encryptedRoomIds.filterTo(LinkedHashSet()) { notifiedEncrypted.add(it) }
                    }
                    if (!isOutdated) {
                        hasLoadedOnce = true
                        errorRes = null
                    }
                    if (remainingEncrypted.isNotEmpty()) {
                        this@DirectMessagesController.onEncryptedRoomsObserved?.invoke(remainingEncrypted)
                    }
                    // The sync token did not move, so reading again misses nothing the dropped answer said.
                    if (isOutdated) refresh()
                }.onFailure {
                    hasLoadedOnce = true
                    errorRes = R.string.direct_messages_load_error
                }
            }
        }
    }

    fun loadDirectory() {
        if (!isActive || isLoadingDirectory) return
        isLoadingDirectory = true
        directoryUsers = knownRosterPeers("")
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { fetchDirectory(organisationId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isLoadingDirectory = false
                if (outcome is MembershipsOutcome.Loaded) {
                    directoryMembers = outcome.page.members.filter { it.state == "active" }
                }
            }
        }
    }

    /**
     * Searches the Matrix user directory combined with known peers from existing DMs.
     * Every returned [MatrixDirectoryUser.userId] is a validated `@localpart:server` Matrix ID.
     */
    fun searchDirectory(query: String) {
        if (!isActive) return
        val seq = directorySearchSequence.incrementAndGet()
        val trimmed = query.trim()
        val localPeers = knownRosterPeers(trimmed)
        directoryUsers = localPeers
        if (trimmed.length < 2) {
            isSearchingDirectory = false
            return
        }
        val transport = transportProvider() ?: run {
            isSearchingDirectory = false
            return
        }
        isSearchingDirectory = true
        workerExecutor.execute {
            if (!isActive || directorySearchSequence.get() != seq) return@execute
            val remote = runCatching { transport.searchUserDirectory(trimmed, limit = 30) }.getOrDefault(emptyList())
            mainExecutor.execute {
                if (!isActive || directorySearchSequence.get() != seq) return@execute
                isSearchingDirectory = false
                val combined = LinkedHashMap<String, MatrixDirectoryUser>()
                for (user in remote) {
                    combined[user.userId] = user
                }
                for (peer in localPeers) {
                    combined.putIfAbsent(peer.userId, peer)
                }
                directoryUsers = combined.values.toList()
            }
        }
    }

    private fun knownRosterPeers(query: String): List<MatrixDirectoryUser> {
        val folded = MessageSearchMatcher.foldForSearch(query).trim()
        val seen = LinkedHashMap<String, MatrixDirectoryUser>()
        for (dm in overview.directs) {
            for (peerId in dm.userIds) {
                if (!DirectConversations.isMatrixUserId(peerId)) continue
                val displayName = if (dm.userIds.size == 1) dm.name else peerId.removePrefix("@").substringBefore(":")
                seen.putIfAbsent(
                    peerId,
                    MatrixDirectoryUser(userId = peerId, displayName = displayName, avatarUrl = dm.avatarMxc),
                )
            }
        }
        if (folded.isEmpty()) return seen.values.toList()
        return seen.values.filter { user ->
            val hay = MessageSearchMatcher.foldForSearch(listOfNotNull(user.displayName, user.userId).joinToString(" "))
            hay.contains(folded)
        }
    }

    fun acceptInvite(invite: PendingDirectInvite, onAccepted: ((DirectSummary) -> Unit)? = null) {
        if (!isActive || isMutating || !invite.isDirect) return
        val transport = transportProvider() ?: return
        isMutating = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                transport.joinRoom(invite.roomId)
                transport.updateDirectAccountData { current ->
                    DirectConversations.withDirect(current, invite.roomId, listOf(invite.inviterUserId))
                }
            }
            mainExecutor.execute {
                if (!isActive) return@execute
                isMutating = false
                result.onSuccess { updatedMap ->
                    val summary = DirectSummary(
                        roomId = invite.roomId,
                        userIds = listOf(invite.inviterUserId),
                        name = invite.inviterDisplayName ?: invite.roomName ?: invite.inviterUserId.removePrefix("@").substringBefore(":"),
                        unread = 0,
                    )
                    synchronized(lock) {
                        mutationRevision++
                        directMap = updatedMap
                        val known = overview.directs
                        overview = DirectOverview(
                            directs = if (known.any { it.roomId == summary.roomId }) known else listOf(summary) + known,
                            invites = overview.invites.filterNot { it.roomId == invite.roomId },
                        )
                    }
                    onAccepted?.invoke(summary)
                }.onFailure {
                    errorRes = R.string.direct_messages_load_error
                }
            }
        }
    }

    fun declineInvite(invite: PendingDirectInvite) {
        if (!isActive || isMutating) return
        val transport = transportProvider() ?: return
        isMutating = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                transport.leaveRoom(invite.roomId)
            }
            mainExecutor.execute {
                if (!isActive) return@execute
                isMutating = false
                result.onSuccess {
                    synchronized(lock) {
                        mutationRevision++
                        overview = overview.copy(invites = overview.invites.filterNot { it.roomId == invite.roomId })
                    }
                }.onFailure {
                    errorRes = R.string.direct_messages_load_error
                }
            }
        }
    }

    fun startConversation(
        peerUserIds: List<String>,
        displayNameHint: String? = null,
        onReady: (DirectSummary) -> Unit,
    ) {
        if (!isActive || isMutating) return
        val transport = transportProvider() ?: run {
            errorRes = R.string.direct_messages_create_error
            return
        }
        val peers = try {
            DirectConversations.directPeople(peerUserIds, transport.ownUserId)
        } catch (_: IllegalArgumentException) {
            errorRes = R.string.direct_messages_create_error
            return
        }
        val (knownMap, knownDirects) = synchronized(lock) { directMap to overview.directs }
        val roomsById = DirectConversations.directRooms(knownMap)
        val joinedIds = knownDirects.map { it.roomId }.toSet()
        val existingRoomId = DirectConversations.existingDirect(roomsById, peers) { it in joinedIds }
        if (existingRoomId != null) {
            val existing = knownDirects.firstOrNull { it.roomId == existingRoomId }
                ?: DirectSummary(
                    roomId = existingRoomId,
                    userIds = peers,
                    name = displayNameHint ?: peers.joinToString(", ") { it.removePrefix("@").substringBefore(":") },
                )
            onReady(existing)
            return
        }

        isMutating = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                val roomId = transport.createDirectRoom(peers)
                val updated = transport.updateDirectAccountData { current ->
                    DirectConversations.withDirect(current, roomId, peers)
                }
                roomId to updated
            }
            mainExecutor.execute {
                if (!isActive) return@execute
                isMutating = false
                result.onSuccess { (roomId, updatedMap) ->
                    val summary = DirectSummary(
                        roomId = roomId,
                        userIds = peers,
                        name = displayNameHint?.takeIf { it.isNotBlank() }
                            ?: peers.joinToString(", ") { it.removePrefix("@").substringBefore(":") },
                        unread = 0,
                    )
                    synchronized(lock) {
                        mutationRevision++
                        directMap = updatedMap
                        overview = overview.copy(
                            directs = listOf(summary) + overview.directs.filterNot { it.roomId == roomId },
                        )
                    }
                    onReady(summary)
                }.onFailure {
                    errorRes = R.string.direct_messages_create_error
                }
            }
        }
    }

    internal fun seedForTest(
        items: List<DirectSummary>,
        invites: List<PendingDirectInvite> = emptyList(),
        members: List<WorkspaceMemberDirectoryEntry> = emptyList(),
        users: List<MatrixDirectoryUser> = emptyList(),
    ) {
        synchronized(lock) { overview = DirectOverview(items, invites) }
        directoryMembers = members
        directoryUsers = users
        hasLoadedOnce = true
    }

    fun close() {
        closed = true
        fence.invalidate()
        synchronized(lock) {
            sinceToken = null
            directMap = emptyMap()
            encryptedRoomIds = emptySet()
            overview = DirectOverview()
        }
        directorySearchSequence.incrementAndGet()
        hiddenSenders = emptySet()
        directoryMembers = emptyList()
        directoryUsers = emptyList()
        isLoading = false
        hasLoadedOnce = false
        isLoadingDirectory = false
        isSearchingDirectory = false
        isMutating = false
        errorRes = null
    }
}
