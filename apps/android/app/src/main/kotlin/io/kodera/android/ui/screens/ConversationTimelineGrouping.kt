package io.kodera.android.ui.screens

import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.tokens.KoderaTokens
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

sealed interface ConversationDayBucket {
    data object Today : ConversationDayBucket
    data object Yesterday : ConversationDayBucket
    data class Date(val epochDay: Long, val timestampMillis: Long) : ConversationDayBucket
}

sealed interface ConversationTimelineItem {
    data class DaySeparator(val id: String, val bucket: ConversationDayBucket) : ConversationTimelineItem
    data class Message(val message: MatrixTimelineMessage, val isGroupedContinuation: Boolean) : ConversationTimelineItem
}

fun buildConversationTimelineItems(
    messages: List<MatrixTimelineMessage>,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<ConversationTimelineItem> = buildList {
    val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
    val yesterday = today.minusDays(1)
    var previousDate: LocalDate? = null
    for ((index, message) in messages.withIndex()) {
        val ts = message.originServerTs
        val date = if (ts > 0) Instant.ofEpochMilli(ts).atZone(zoneId).toLocalDate() else null
        if (date != null && date != previousDate) {
            val bucket = when (date) {
                today -> ConversationDayBucket.Today
                yesterday -> ConversationDayBucket.Yesterday
                else -> ConversationDayBucket.Date(date.toEpochDay(), ts)
            }
            add(ConversationTimelineItem.DaySeparator("day:${message.key}", bucket))
        }
        val previous = messages.getOrNull(index - 1)
        val groupWindowMillis = KoderaTokens.Mobile.Message.groupWindow.toLong()
        val continuation = previous != null && date != null && date == previousDate &&
            message.sender.isNotEmpty() && message.sender == previous.sender &&
            ts >= previous.originServerTs && ts - previous.originServerTs in 0L..groupWindowMillis &&
            previous.deliveryStatus != MatrixDeliveryStatus.FAILED && message.deliveryStatus != MatrixDeliveryStatus.FAILED &&
            !previous.isRedacted && !message.isRedacted && message.replyToEventId == null && message.replyPreview == null
        add(ConversationTimelineItem.Message(message, continuation))
        previousDate = date
    }
}

fun formatConversationDateHeader(
    bucket: ConversationDayBucket,
    todayLabel: String,
    yesterdayLabel: String,
    locale: Locale = Locale.getDefault(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String = when (bucket) {
    ConversationDayBucket.Today -> todayLabel
    ConversationDayBucket.Yesterday -> yesterdayLabel
    is ConversationDayBucket.Date -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(locale).format(LocalDate.ofEpochDay(bucket.epochDay))
}

fun formatConversationMessageTime(
    originServerTs: Long,
    locale: Locale = Locale.getDefault(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String? = if (originServerTs <= 0L) null else DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    .withLocale(locale).withZone(zoneId).format(Instant.ofEpochMilli(originServerTs))
