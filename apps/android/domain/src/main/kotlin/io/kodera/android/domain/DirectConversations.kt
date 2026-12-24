package io.kodera.android.domain

/**
 * Direct conversations as Matrix keeps them in `m.direct` account data:
 * a map from another person's Matrix user ID to the room IDs held with them.
 * A group direct conversation is one room ID listed under each of its peers.
 */
typealias DirectMap = Map<String, List<String>>

/** A direct conversation the member participates in. */
data class DirectSummary(
    val roomId: String,
    /** The other participants' Matrix user IDs, sorted. */
    val userIds: List<String>,
    /** Their display names as the room knows them, else their IDs, joined. */
    val name: String,
    val unread: Int = 0,
    /** A one-to-one conversation's other person's avatar (`mxc://` address), if known. */
    val avatarMxc: String? = null,
    val lastPreview: String? = null,
    val lastTimestampMs: Long? = null,
    /**
     * The Matrix user ID of whoever wrote [lastPreview]. In a group it may be someone [userIds] does not
     * list: `m.direct` can know only the person who sent the invitation.
     */
    val lastPreviewSender: String? = null,
) {
    /** The same conversation without the words of its last message. */
    fun withoutPreview(): DirectSummary = copy(lastPreview = null, lastPreviewSender = null)
}

/** A pending direct-message room invitation received over `/sync`. */
data class PendingDirectInvite(
    val roomId: String,
    val inviterUserId: String,
    val inviterDisplayName: String? = null,
    val roomName: String? = null,
    val isDirect: Boolean = true,
)

/** Pure Matrix `m.direct` validation and transformation rules (parity with Web `directs.ts`). */
object DirectConversations {
    /** At most this many other people in a group direct conversation started here. */
    const val MAX_DIRECT_PEOPLE: Int = 8

    /**
     * A Matrix room ID: classic `!opaque:server` form or room version 12 `!opaque` form (MSC4291).
     * Rejects path separators, `..`, query/fragment delimiters, control characters, and malformed hosts.
     */
    private val ROOM_ID_REGEX = Regex(
        "^!(?!.*\\.\\.)[A-Za-z0-9._=-]+(?::(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*|\\[[0-9A-Fa-f:.]+])(?::[0-9]{1,5})?)?$"
    )

    /** Whether [value] reads as a Matrix room ID, of either classic or MSC4291 form. */
    fun isMatrixRoomId(value: String?): Boolean {
        if (value == null || value.length > 255) return false
        return ROOM_ID_REGEX.matches(value)
    }

    /** Whether [value] reads as a canonical Matrix user ID (`@localpart:domain`). */
    fun isMatrixUserId(value: String?): Boolean {
        if (value == null) return false
        return runCatching { MatrixUserId.parse(value) }.isSuccess
    }

    /**
     * Validates an `m.direct` mapping: retains only valid Matrix user ID keys and valid,
     * deduplicated Matrix room ID values, dropping empty entries.
     */
    fun directMap(raw: Map<String, List<String>>?): DirectMap {
        if (raw == null || raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, List<String>>()
        for ((userId, rooms) in raw) {
            if (!isMatrixUserId(userId)) continue
            val validRooms = rooms.filter(::isMatrixRoomId).distinct()
            if (validRooms.isNotEmpty()) {
                result[userId] = validRooms
            }
        }
        return result
    }

    /** Each listed room ID mapped to the sorted list of other people it is listed under. */
    fun directRooms(map: DirectMap): Map<String, List<String>> {
        val rooms = LinkedHashMap<String, MutableList<String>>()
        for ((userId, roomIds) in map) {
            for (roomId in roomIds) {
                rooms.getOrPut(roomId) { ArrayList() }.add(userId)
            }
        }
        return rooms.mapValues { (_, people) -> people.distinct().sorted() }
    }

    /**
     * Normalises and validates the peers for a new direct conversation:
     * trims, deduplicates, removes [me], enforces `1..MAX_DIRECT_PEOPLE`, validates each
     * as a Matrix user ID, and returns them sorted.
     */
    fun directPeople(userIds: List<String>, me: String): List<String> {
        val trimmedMe = me.trim()
        val people = userIds
            .map { it.trim() }
            .distinct()
            .filter { it.isNotEmpty() && it != trimmedMe }
        if (people.isEmpty() || people.size > MAX_DIRECT_PEOPLE) {
            throw IllegalArgumentException("A direct conversation is with one to $MAX_DIRECT_PEOPLE other people")
        }
        if (!people.all(::isMatrixUserId)) {
            throw IllegalArgumentException("Invalid Matrix user ID")
        }
        return people.sorted()
    }

    /** The joined room already held with exactly these sorted [people], if any. */
    fun existingDirect(
        rooms: Map<String, List<String>>,
        people: List<String>,
        joined: (String) -> Boolean,
    ): String? {
        val wanted = people.joinToString("\n")
        for ((roomId, listed) in rooms) {
            if (joined(roomId) && listed.joinToString("\n") == wanted) {
                return roomId
            }
        }
        return null
    }

    /** Returns the `m.direct` map once [roomId] is listed under each valid user in [people]. */
    fun withDirect(
        map: DirectMap,
        roomId: String,
        people: List<String>,
    ): DirectMap {
        val safe = LinkedHashMap<String, List<String>>()
        for ((userId, roomIds) in map) {
            if (!isMatrixUserId(userId)) continue
            val valid = roomIds.filter(::isMatrixRoomId).distinct()
            if (valid.isNotEmpty()) {
                safe[userId] = valid
            }
        }
        if (isMatrixRoomId(roomId)) {
            for (userId in people) {
                if (!isMatrixUserId(userId)) continue
                val existing = safe[userId].orEmpty()
                safe[userId] = (existing + roomId).distinct()
            }
        }
        return safe
    }

    /** Returns the `m.direct` map with [roomId] removed from every user entry. */
    fun withoutDirect(
        map: DirectMap,
        roomId: String,
    ): DirectMap {
        val safe = LinkedHashMap<String, List<String>>()
        for ((userId, roomIds) in map) {
            if (!isMatrixUserId(userId)) continue
            val remaining = roomIds.filter { isMatrixRoomId(it) && it != roomId }.distinct()
            if (remaining.isNotEmpty()) {
                safe[userId] = remaining
            }
        }
        return safe
    }
}
