package io.kodera.android.session

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.R
import io.kodera.android.client.ChannelConversationTransport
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

    var directs by mutableStateOf<List<DirectSummary>>(emptyList())
        private set

    var pendingInvites by mutableStateOf<List<PendingDirectInvite>>(emptyList())
        private set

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
        }
        directs = directs.map { dm ->
            if (dm.roomId == roomId) dm.copy(lastPreview = null) else dm
        }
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
        val (since, currentMap) = synchronized(lock) { sinceToken to directMap }
        val wasInitialSync = since == null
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
                hasLoadedOnce = true
                result.onSuccess { snapshot ->
                    val mergedDirects = synchronized(lock) {
                        sinceToken = snapshot.nextBatch
                        snapshot.directMap?.let { directMap = it }
                        if (snapshot.encryptedRoomIds.isNotEmpty()) {
                            encryptedRoomIds = encryptedRoomIds + snapshot.encryptedRoomIds
                        }
                        val activeDirectRoomIds = if (snapshot.directMap != null) {
                            DirectConversations.directRooms(directMap).keys
                        } else {
                            null
                        }
                        val byRoom = LinkedHashMap<String, DirectSummary>()
                        for (existing in directs) {
                            val removedFromDirectMap = activeDirectRoomIds != null && existing.roomId !in activeDirectRoomIds
                            if (existing.roomId !in snapshot.leftRoomIds && !removedFromDirectMap) {
                                byRoom[existing.roomId] = if (existing.roomId in encryptedRoomIds) {
                                    existing.copy(lastPreview = null)
                                } else {
                                    existing
                                }
                            }
                        }
                        for (updated in snapshot.joinedDirects) {
                            if (updated.roomId !in snapshot.leftRoomIds &&
                                (activeDirectRoomIds == null || updated.roomId in activeDirectRoomIds)
                            ) {
                                byRoom[updated.roomId] = if (updated.roomId in encryptedRoomIds) {
                                    updated.copy(lastPreview = null)
                                } else {
                                    updated
                                }
                            }
                        }
                        byRoom.values.sortedByDescending { it.lastTimestampMs ?: 0L }
                    }
                    val remainingEncrypted = synchronized(lock) {
                        snapshot.encryptedRoomIds.filterTo(LinkedHashSet()) { notifiedEncrypted.add(it) }
                    }
                    if (remainingEncrypted.isNotEmpty()) {
                        this@DirectMessagesController.onEncryptedRoomsObserved?.invoke(remainingEncrypted)
                    }
                    directs = mergedDirects
                    val joinedIds = mergedDirects.map { it.roomId }.toSet()
                    val freshInvites = snapshot.pendingInvites.filter {
                        it.isDirect && it.roomId !in joinedIds && it.roomId !in snapshot.leftRoomIds
                    }
                    pendingInvites = if (wasInitialSync) {
                        freshInvites
                    } else {
                        val merged = LinkedHashMap<String, PendingDirectInvite>()
                        for (existing in pendingInvites) {
                            if (existing.isDirect && existing.roomId !in joinedIds && existing.roomId !in snapshot.leftRoomIds) {
                                merged[existing.roomId] = existing
                            }
                        }
                        for (incoming in freshInvites) {
                            merged[incoming.roomId] = incoming
                        }
                        merged.values.toList()
                    }
                    errorRes = null
                }.onFailure {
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
        for (dm in directs) {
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
                    synchronized(lock) { directMap = updatedMap }
                    pendingInvites = pendingInvites.filterNot { it.roomId == invite.roomId }
                    val summary = DirectSummary(
                        roomId = invite.roomId,
                        userIds = listOf(invite.inviterUserId),
                        name = invite.inviterDisplayName ?: invite.roomName ?: invite.inviterUserId.removePrefix("@").substringBefore(":"),
                        unread = 0,
                    )
                    if (directs.none { it.roomId == summary.roomId }) {
                        directs = listOf(summary) + directs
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
                    pendingInvites = pendingInvites.filterNot { it.roomId == invite.roomId }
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
        val roomsById = DirectConversations.directRooms(synchronized(lock) { directMap })
        val joinedIds = directs.map { it.roomId }.toSet()
        val existingRoomId = DirectConversations.existingDirect(roomsById, peers) { it in joinedIds }
        if (existingRoomId != null) {
            val existing = directs.firstOrNull { it.roomId == existingRoomId }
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
                    synchronized(lock) { directMap = updatedMap }
                    val summary = DirectSummary(
                        roomId = roomId,
                        userIds = peers,
                        name = displayNameHint?.takeIf { it.isNotBlank() }
                            ?: peers.joinToString(", ") { it.removePrefix("@").substringBefore(":") },
                        unread = 0,
                    )
                    directs = listOf(summary) + directs.filterNot { it.roomId == roomId }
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
        directs = items
        pendingInvites = invites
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
        }
        directorySearchSequence.incrementAndGet()
        directs = emptyList()
        pendingInvites = emptyList()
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
