package io.kodera.android.ui.screens

import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixReplyPreview
import io.kodera.android.client.MatrixTimelineMessage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ConversationTimelineGroupingTest {
    private val now = Instant.parse("2026-03-09T12:00:00Z").toEpochMilli()
    private val utc = ZoneId.of("UTC")
    private val pacific = ZoneId.of("America/Los_Angeles")

    private fun message(ts: Long = now, key: String = "one") = MatrixTimelineMessage(
        key = key, eventId = key, transactionId = null, sender = "@river:example.org",
        senderDisplayName = "River", body = key, originServerTs = ts, deliveryStatus = MatrixDeliveryStatus.SENT,
    )

    private fun flags(vararg messages: MatrixTimelineMessage) =
        buildConversationTimelineItems(messages.toList(), now, utc)
            .filterIsInstance<ConversationTimelineItem.Message>().map { it.isGroupedContinuation }

    @Test fun separatorsFollowLocalMidnightAcrossTheSpringClockChange() {
        val older = message(Instant.parse("2026-03-08T07:59:59Z").toEpochMilli())
        val yesterday = message(older.originServerTs + 1000, "two")
        val today = message(now, "three")
        val messages = listOf(older, yesterday, today)
        val local = buildConversationTimelineItems(messages, now, pacific)
        assertEquals(listOf(
            ConversationDayBucket.Date(LocalDate.of(2026, 3, 7).toEpochDay(), older.originServerTs),
            ConversationDayBucket.Yesterday, ConversationDayBucket.Today,
        ), local.filterIsInstance<ConversationTimelineItem.DaySeparator>().map { it.bucket })
        assertEquals(messages, local.filterIsInstance<ConversationTimelineItem.Message>().map { it.message })
        assertTrue(local.chunked(2).all { it.first() is ConversationTimelineItem.DaySeparator &&
            !(it.last() as ConversationTimelineItem.Message).isGroupedContinuation })
        val utcItems = buildConversationTimelineItems(messages, now, utc)
        assertEquals(listOf(ConversationDayBucket.Yesterday, ConversationDayBucket.Today),
            utcItems.filterIsInstance<ConversationTimelineItem.DaySeparator>().map { it.bucket })
        assertEquals(listOf(false, true, false), flags(*messages.toTypedArray()))
    }

    @Test fun groupsByCanonicalSenderIncludingExactlyFiveMinutes() {
        val first = message()
        val second = first.copy(key = "two", senderDisplayName = "New name", originServerTs = now + 300_000L)
        val third = second.copy(key = "three", originServerTs = second.originServerTs + 300_001L)
        assertEquals(listOf(false, true, false), flags(first, second, third))
        assertEquals(listOf(false, false), flags(first, first.copy(sender = "@other:example.org")))
        assertEquals(listOf(false, false), flags(first.copy(sender = ""), first.copy(sender = "")))
        assertEquals(listOf(false, false), flags(first, first.copy(originServerTs = now - 1)))
    }

    @Test fun failedAndRedactedMessagesBreakGroupsOnBothSides() {
        val first = message()
        for (middle in listOf(first.copy(deliveryStatus = MatrixDeliveryStatus.FAILED), first.copy(isRedacted = true))) {
            assertEquals(listOf(false, false, false), flags(first, middle, first))
        }
    }

    @Test fun replyStartsAGroupAndTheNextMessageCanContinueIt() {
        val first = message()
        val reply = first.copy(replyPreview = MatrixReplyPreview("parent", "Author", "Quoted text"))
        assertEquals(listOf(false, false, true), flags(first, reply, first))
    }

    @Test fun replyToEvictedParentStartsANewGroup() {
        val first = message()
        val reply = first.copy(key = "reply", replyToEventId = "\$evicted", replyPreview = null)
        assertEquals(listOf(false, false), flags(first, reply))
    }

    @Test fun unknownTimesHaveNoSeparatorAndInterruptKnownDays() {
        val first = message()
        val messages = listOf(first, message(-1, "two"), message(0, "three"), first.copy(key = "four"))
        val items = buildConversationTimelineItems(messages, now, utc)
        val separators = items.filterIsInstance<ConversationTimelineItem.DaySeparator>()
        assertEquals(listOf(ConversationDayBucket.Today, ConversationDayBucket.Today), separators.map { it.bucket })
        assertEquals(2, separators.map { it.id }.distinct().size)
        assertEquals(listOf(false, false, false, false), flags(*messages.toTypedArray()))
        assertEquals(listOf(false, false), flags(message(Long.MIN_VALUE), message(0)))
        assertTrue(buildConversationTimelineItems(emptyList(), now, utc).isEmpty())
    }

    @Test fun formattingUsesTheSuppliedLabelsLocaleAndZone() {
        fun header(bucket: ConversationDayBucket, locale: Locale, zone: ZoneId) =
            formatConversationDateHeader(bucket, "Today label", "Yesterday label", locale, zone)
        assertEquals("Today label", header(ConversationDayBucket.Today, Locale.FRANCE, utc))
        assertEquals("Yesterday label", header(ConversationDayBucket.Yesterday, Locale.US, utc))
        val instant = Instant.parse("2024-01-02T00:15:00Z")
        val ts = instant.toEpochMilli()
        val jan1Bucket = ConversationDayBucket.Date(LocalDate.of(2024, 1, 1).toEpochDay(), ts)
        val jan2Bucket = ConversationDayBucket.Date(LocalDate.of(2024, 1, 2).toEpochDay(), ts)
        assertEquals("Jan 1, 2024", header(jan1Bucket, Locale.US, pacific))
        assertEquals("2 janv. 2024", header(jan2Bucket, Locale.FRANCE, utc))
        assertEquals("00:15", formatConversationMessageTime(ts, Locale.FRANCE, utc))
        val usTime = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(Locale.US)
        assertEquals(usTime.format(java.time.LocalTime.of(16, 15)), formatConversationMessageTime(ts, Locale.US, pacific))
        assertNull(formatConversationMessageTime(0L, Locale.US, utc))
        assertNull(formatConversationMessageTime(-1L, Locale.FRANCE, pacific))
    }
}
