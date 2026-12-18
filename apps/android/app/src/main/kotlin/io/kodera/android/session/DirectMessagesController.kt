package io.kodera.android.session

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.R
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.MembershipsOutcome
import io.kodera.android.client.SessionFence
import io.kodera.android.client.WorkspaceMemberDirectoryEntry
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectMap
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.PendingDirectInvite
import java.util.concurrent.Executor

/**
 * Session-fenced controller for the `Messages` tab (`B6`):
 * - Syncs `m.direct` account data, pending DM invitations, and joined DM summaries
 * - Accepts (`join` + serialized `m.direct` update) or declines (`leave`) pending DM invites
 * - Loads Core memberships directory and starts/reuses 1:1 or group DMs (max 8 peers)
 */
class DirectMessagesController internal constructor(
    val organisationId: String,
    private val transportProvider: () -> ChannelConversationTransport?,
    private val fetchDirectory: (String) -> MembershipsOutcome = { MembershipsOutcome.Unavailable(io.kodera.android.client.MembershipsFailure.ServiceUnavailable) },
    private val mainExecutor: Executor = Executor { it.run() },
    private val workerExecutor: Executor = Executor { it.run() },
    private val fence: SessionFence = SessionFence(),
) {
    private val lock = Any()
    private var sinceToken: String? = null
    private var directMap: DirectMap = emptyMap()
    @Volatile private var closed = false

    var directs by mutableStateOf<List<DirectSummary>>(emptyList())
        private set

    var pendingInvites by mutableStateOf<List<PendingDirectInvite>>(emptyList())
        private set

    var directoryMembers by mutableStateOf<List<WorkspaceMemberDirectoryEntry>>(emptyList())
        private set

    var isLoading by mutableStateOf(false)
        private set

    var isLoadingDirectory by mutableStateOf(false)
        private set

    var isMutating by mutableStateOf(false)
        private set

    @get:StringRes
    var errorRes by mutableStateOf<Int?>(null)
        private set

    val isActive: Boolean get() = !closed && !fence.isInvalidated

    fun refresh() {
        if (!isActive || isLoading) return
        val transport = transportProvider() ?: run {
            errorRes = R.string.direct_messages_load_error
            return
        }
        isLoading = true
        errorRes = null
        val (since, currentMap) = synchronized(lock) { sinceToken to directMap }
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                transport.syncDirectOverview(since = since, existingDirectMap = currentMap, syncFence = fence)
            }
            mainExecutor.execute {
                if (!isActive) return@execute
                isLoading = false
                result.onSuccess { snapshot ->
                    val mergedDirects = synchronized(lock) {
                        sinceToken = snapshot.nextBatch
                        snapshot.directMap?.let { directMap = it }
                        val byRoom = LinkedHashMap<String, DirectSummary>()
                        for (existing in directs) {
                            if (existing.roomId !in snapshot.leftRoomIds) {
                                byRoom[existing.roomId] = existing
                            }
                        }
                        for (updated in snapshot.joinedDirects) {
                            byRoom[updated.roomId] = updated
                        }
                        byRoom.values.sortedByDescending { it.lastTimestampMs ?: 0L }
                    }
                    directs = mergedDirects
                    val joinedIds = mergedDirects.map { it.roomId }.toSet()
                    pendingInvites = snapshot.pendingInvites.filter { it.roomId !in joinedIds && it.roomId !in snapshot.leftRoomIds }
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

    fun acceptInvite(invite: PendingDirectInvite, onAccepted: ((DirectSummary) -> Unit)? = null) {
        if (!isActive || isMutating) return
        val transport = transportProvider() ?: return
        isMutating = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val result = runCatching {
                transport.joinRoom(invite.roomId)
                val current = runCatching { transport.getDirectAccountData() }.getOrDefault(synchronized(lock) { directMap })
                val updated = DirectConversations.withDirect(current, invite.roomId, listOf(invite.inviterUserId))
                transport.setDirectAccountData(updated)
                updated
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
                val current = runCatching { transport.getDirectAccountData() }.getOrDefault(synchronized(lock) { directMap })
                val updated = DirectConversations.withDirect(current, roomId, peers)
                transport.setDirectAccountData(updated)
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
    ) {
        directs = items
        pendingInvites = invites
        directoryMembers = members
    }

    fun close() {
        closed = true
        fence.invalidate()
        directs = emptyList()
        pendingInvites = emptyList()
        directoryMembers = emptyList()
        errorRes = null
    }
}
