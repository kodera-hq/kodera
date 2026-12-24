package io.kodera.android.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MatrixReplyPreviewTests {
    private fun preview(
        body: String?,
        replyTo: String? = null,
        relationType: String? = null,
        newContentBody: String? = null,
    ) = MatrixTimelineReducer.previewBody(
        MatrixRawTimelineEvent(
            type = "m.room.message",
            eventId = "\$event",
            sender = "@bob:acme.kodera.test",
            originServerTs = 1L,
            msgtype = "m.text",
            body = body,
            newContentBody = newContentBody,
            relationType = relationType,
            replyToEventId = replyTo,
        ),
    )

    @Test fun aReplyLosesTheWordsItQuotes() {
        val quoted = "> <@alice:acme.kodera.test> hidden words\n> second line\n\nanswer\n> kept"
        assertEquals("answer\n> kept", preview(quoted, replyTo = "\$quoted"))
        assertEquals("Without the relation too", "answer\n> kept", preview(quoted))
        assertEquals("answer", preview("> * <@alice:acme.kodera.test> waves\n\nanswer"))
        assertEquals("", preview("> <@alice:acme.kodera.test> hidden words", replyTo = "\$quoted"))
    }

    @Test fun anEditedReplyLosesTheWordsItQuotes() {
        val quote = "> <@alice:acme.kodera.test> hidden words\n\n"
        assertEquals("new", preview("* ${quote}new", relationType = "m.replace", newContentBody = "${quote}new"))
        assertEquals("new", preview("* ${quote}new", relationType = "m.replace"))
    }

    @Test fun replacementContentThatKeepsTheEditMarkLosesTheWordsItQuotesToo() {
        val quote = "* > <@alice:acme.kodera.test> hidden words\n> second line\n\n"
        assertEquals("new", preview("${quote}new", relationType = "m.replace", newContentBody = "${quote}new"))
        assertEquals("new", preview("${quote}new", replyTo = "\$quoted"))
        assertEquals("new", preview("* > hidden words\n\nnew", replyTo = "\$quoted"))
    }

    @Test fun otherMessagesStayWhole() {
        assertEquals("> my own quote\n\nand more", preview("> my own quote\n\nand more"))
        assertEquals(
            "> my own quote\n\nand more",
            preview("* > my own quote\n\nand more", relationType = "m.replace", newContentBody = "> my own quote\n\nand more"),
        )
        assertEquals("* > a quote in a list", preview("* > a quote in a list"))
        assertEquals("hello <@alice:acme.kodera.test>", preview("hello <@alice:acme.kodera.test>"))
        assertNull(preview(null))
    }

    private fun message(id: String, sender: String, body: String, replyTo: String? = null) = MatrixRawTimelineEvent(
        type = "m.room.message", eventId = id, sender = sender, originServerTs = 1L,
        msgtype = "m.text", body = body, replyToEventId = replyTo,
    )

    private fun edit(id: String, target: String, sender: String, body: String?, newContentBody: String?, ts: Long = 2L) =
        MatrixRawTimelineEvent(
            type = "m.room.message", eventId = id, sender = sender, originServerTs = ts, msgtype = "m.text",
            body = body, newContentBody = newContentBody, relationType = "m.replace", relatesToEventId = target,
        )

    private val alice = "@alice:acme.kodera.test"
    private val bob = "@bob:acme.kodera.test"

    private fun timeline(vararg events: MatrixRawTimelineEvent) =
        MatrixTimelineReducer("@me:acme.kodera.test").apply { applyEvents(events.toList()) }.messages()

    @Test fun aTimelineReplyLosesTheWordsItQuotesHoweverItIsEdited() {
        val quote = "> <$alice> hidden words\n> second line\n\n"
        val hidden = message("\$alice", alice, "hidden words\nsecond line")
        for (original in listOf("${quote}old", "* ${quote}old")) {
            assertEquals("old", timeline(hidden, message("\$reply", bob, original, replyTo = "\$alice")).last().body)
        }

        val reply = message("\$reply", bob, "${quote}old", replyTo = "\$alice")
        val edits = listOf(
            edit("\$edit", "\$reply", bob, "* ${quote}new", "${quote}new"),
            edit("\$edit", "\$reply", bob, "* ${quote}new", "* ${quote}new"),
            edit("\$edit", "\$reply", bob, "* ${quote}new", null),
        )
        for (edit in edits) {
            val shown = timeline(hidden, reply, edit).last()
            assertEquals("new", shown.body)
            assertEquals(true, shown.isEdited)
        }

        // The edit is withdrawn: the first text comes back, still without the quote.
        val withdrawn = MatrixRawTimelineEvent(
            type = "m.room.redaction", eventId = "\$gone", sender = bob, originServerTs = 3L, redactsEventId = "\$edit",
        )
        assertEquals("old", timeline(hidden, reply, edits.first(), withdrawn).last().body)
    }

    @Test fun aTimelineMessageThatAnswersNoneKeepsItsOwnQuote() {
        val own = "> my own quote\n\nand more"
        assertEquals(own, timeline(message("\$own", bob, own)).single().body)
        val edited = timeline(message("\$own", bob, "old"), edit("\$edit", "\$own", bob, "* $own", own))
        assertEquals(own, edited.single().body)
    }
}
