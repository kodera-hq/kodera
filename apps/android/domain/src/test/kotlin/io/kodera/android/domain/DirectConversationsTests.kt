package io.kodera.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectConversationsTests {
    @Test
    fun roomIdValidationAdmitsClassicAndMsc4291AndRejectsHostileForms() {
        assertTrue(DirectConversations.isMatrixRoomId("!abc123:example.org"))
        assertTrue(DirectConversations.isMatrixRoomId("!room_v12-hash.base64=1"))
        assertTrue(DirectConversations.isMatrixRoomId("!room:[2001:db8::1]:8448"))
        assertTrue(DirectConversations.isMatrixRoomId("!room:sub.kodera.io:443"))

        assertFalse(DirectConversations.isMatrixRoomId(null))
        assertFalse(DirectConversations.isMatrixRoomId(""))
        assertFalse(DirectConversations.isMatrixRoomId("not-a-room:example.org"))
        assertFalse(DirectConversations.isMatrixRoomId("!../traversal:example.org"))
        assertFalse(DirectConversations.isMatrixRoomId("!a/b:example.org"))
        assertFalse(DirectConversations.isMatrixRoomId("!a?q=1:example.org"))
        assertFalse(DirectConversations.isMatrixRoomId("!a#frag:example.org"))
        assertFalse(DirectConversations.isMatrixRoomId("!" + "a".repeat(255)))
    }

    @Test
    fun directMapFiltersInvalidUsersAndRoomsAndDeduplicates() {
        val raw = mapOf(
            "@alice:kodera.io" to listOf("!r1:kodera.io", "!r1:kodera.io", "bad", "!r2"),
            "not-a-user" to listOf("!r3:kodera.io"),
            "@bob:kodera.io" to listOf("invalid"),
        )
        val cleaned = DirectConversations.directMap(raw)
        assertEquals(mapOf("@alice:kodera.io" to listOf("!r1:kodera.io", "!r2")), cleaned)
    }

    @Test
    fun directRoomsInvertsMapAndSortsPeers() {
        val map = mapOf(
            "@charlie:kodera.io" to listOf("!group:kodera.io"),
            "@alice:kodera.io" to listOf("!dm:kodera.io", "!group:kodera.io"),
            "@bob:kodera.io" to listOf("!group:kodera.io"),
        )
        val rooms = DirectConversations.directRooms(map)
        assertEquals(listOf("@alice:kodera.io"), rooms["!dm:kodera.io"])
        assertEquals(
            listOf("@alice:kodera.io", "@bob:kodera.io", "@charlie:kodera.io"),
            rooms["!group:kodera.io"],
        )
    }

    @Test
    fun directPeopleExcludesSelfDeduplicatesSortsAndEnforcesCap() {
        val peers = DirectConversations.directPeople(
            listOf(" @bob:kodera.io ", "@alice:kodera.io", "@me:kodera.io", "@bob:kodera.io"),
            "@me:kodera.io",
        )
        assertEquals(listOf("@alice:kodera.io", "@bob:kodera.io"), peers)

        val maxPeers = (1..DirectConversations.MAX_DIRECT_PEOPLE).map { "@u$it:kodera.io" }
        assertEquals(8, DirectConversations.directPeople(maxPeers, "@me:kodera.io").size)

        val tooMany = (1..DirectConversations.MAX_DIRECT_PEOPLE + 1).map { "@u$it:kodera.io" }
        assertTrue(runCatching { DirectConversations.directPeople(tooMany, "@me:kodera.io") }.isFailure)
        assertTrue(runCatching { DirectConversations.directPeople(listOf("@me:kodera.io"), "@me:kodera.io") }.isFailure)
        assertTrue(runCatching { DirectConversations.directPeople(listOf("invalid"), "@me:kodera.io") }.isFailure)
    }

    @Test
    fun existingDirectMatchesOnlyExactJoinedPeerSet() {
        val rooms = mapOf(
            "!left:kodera.io" to listOf("@alice:kodera.io"),
            "!joined1:kodera.io" to listOf("@alice:kodera.io", "@bob:kodera.io"),
            "!joined2:kodera.io" to listOf("@alice:kodera.io"),
        )
        val joinedSet = setOf("!joined1:kodera.io", "!joined2:kodera.io")
        assertEquals("!joined2:kodera.io", DirectConversations.existingDirect(rooms, listOf("@alice:kodera.io")) { it in joinedSet })
        assertEquals("!joined1:kodera.io", DirectConversations.existingDirect(rooms, listOf("@alice:kodera.io", "@bob:kodera.io")) { it in joinedSet })
        assertNull(DirectConversations.existingDirect(rooms, listOf("@carol:kodera.io")) { it in joinedSet })
    }

    @Test
    fun withDirectAndWithoutDirectPreserveValidEntries() {
        val initial = mapOf("@alice:kodera.io" to listOf("!r1:kodera.io"))
        val updated = DirectConversations.withDirect(
            initial,
            "!r2:kodera.io",
            listOf("@alice:kodera.io", "@bob:kodera.io", "invalid-user"),
        )
        assertEquals(
            mapOf(
                "@alice:kodera.io" to listOf("!r1:kodera.io", "!r2:kodera.io"),
                "@bob:kodera.io" to listOf("!r2:kodera.io"),
            ),
            updated,
        )
        val removed = DirectConversations.withoutDirect(updated, "!r2:kodera.io")
        assertEquals(mapOf("@alice:kodera.io" to listOf("!r1:kodera.io")), removed)
    }
}
