package io.kodera.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSearchMatcherTests {
    private fun msg(
        id: String,
        sender: String,
        body: String,
        attachments: List<String> = emptyList(),
        redacted: Boolean = false,
    ) = SearchableMessage(
        key = "evt:$id",
        eventId = id,
        senderDisplayName = sender,
        body = body,
        attachmentFilenames = attachments,
        originServerTs = 1_000L,
        isRedacted = redacted,
    )

    @Test
    fun foldsDiacriticsCaseAndWhitespace() {
        assertEquals("eleve resume ete", MessageSearchMatcher.foldForSearch("  Élève\tRÉSUMÉ\nété  ").trim())
    }

    @Test
    fun enforcesMinQueryLength() {
        assertTrue(MessageSearchMatcher.queryTerms("").isEmpty())
        assertTrue(MessageSearchMatcher.queryTerms(" ").isEmpty())
        assertTrue(MessageSearchMatcher.queryTerms("a").isEmpty())
        assertTrue(MessageSearchMatcher.queryTerms(" é ").isEmpty())
        assertEquals(listOf("el"), MessageSearchMatcher.queryTerms("Él"))
        assertEquals(listOf("eleve", "maths"), MessageSearchMatcher.queryTerms("Élève   MATHS"))
    }

    @Test
    fun matchesMultiTermAcrossBodyAuthorAndAttachmentFilenamesNewestFirst() {
        val timeline = listOf(
            msg("\$1", "Camille Laurent", "Compte rendu de réunion"),
            msg("\$2", "Élodie Martin", "Voici la facture", attachments = listOf("rapport-été.pdf")),
            msg("\$3", "Camille Laurent", "Réunion annulée", redacted = true),
            msg("\$4", "Lucas Petit", "Réunion produit demain"),
        )

        val reunion = MessageSearchMatcher.search(timeline, "reunion")
        assertFalse(reunion.more)
        assertEquals(listOf("\$4", "\$1"), reunion.messages.map { it.eventId })

        val byAuthorAndBody = MessageSearchMatcher.search(timeline, "camille rendu")
        assertEquals(listOf("\$1"), byAuthorAndBody.messages.map { it.eventId })

        val byAttachmentAndAuthor = MessageSearchMatcher.search(timeline, "elodie rapport ete")
        assertEquals(listOf("\$2"), byAttachmentAndAuthor.messages.map { it.eventId })
    }

    @Test
    fun respectsMaxResultsAndSetsMoreFlag() {
        val timeline = (1..60).map { idx -> msg("\$$idx", "Alice", "hello world #$idx") }
        val result = MessageSearchMatcher.search(timeline, "hello")
        assertEquals(MessageSearchMatcher.MAX_RESULTS, result.messages.size)
        assertTrue(result.more)
        assertEquals("\$60", result.messages.first().eventId)
        assertEquals("\$11", result.messages.last().eventId)
    }

    @Test
    fun excerptCutsOnWordBoundaryAndAppendsEllipsis() {
        assertEquals("short line", MessageSearchMatcher.excerptOf("  short\n  line "))
        val longBody = "one two three four five six seven eight nine ten eleven twelve"
        val excerpt = MessageSearchMatcher.excerptOf(longBody, length = 25)
        assertTrue(excerpt.endsWith("…"))
        assertEquals("one two three four five…", excerpt)

        val unbreakable = "a".repeat(40)
        assertEquals("a".repeat(20) + "…", MessageSearchMatcher.excerptOf(unbreakable, length = 20))
    }
}
