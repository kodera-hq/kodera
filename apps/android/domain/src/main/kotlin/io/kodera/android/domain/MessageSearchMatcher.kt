package io.kodera.android.domain

import java.text.Normalizer
import java.util.Locale

/** Lightweight search projection of a loaded timeline message. */
data class SearchableMessage(
    val key: String,
    val eventId: String?,
    val senderDisplayName: String,
    val body: String,
    val attachmentFilenames: List<String> = emptyList(),
    val originServerTs: Long = 0L,
    val isRedacted: Boolean = false,
)

/** Result of a client-side message search over loaded history. */
data class MessageSearchResult<T>(
    val messages: List<T>,
    /** True when more messages matched than [MessageSearchMatcher.MAX_RESULTS] (or the given limit). */
    val more: Boolean,
)

/**
 * Pure client-side message search (parity with Web `searchMatching.ts`):
 * NFD diacritic stripping, locale-safe lowercase folding, multi-term AND matching across
 * message body, sender display name, and attachment filenames; redacted messages are excluded,
 * results are newest-first, capped at [MAX_RESULTS], with a 140-char word-boundary excerpt.
 *
 * Confidential rooms MUST only ever be searched locally over in-memory decrypted messages,
 * never via homeserver `/_matrix/client/v3/search`.
 */
object MessageSearchMatcher {
    /** A query shorter than this finds nothing: one letter would match almost every message. */
    const val MIN_QUERY_LENGTH: Int = 2

    /** At most this many results are listed, newest first. */
    const val MAX_RESULTS: Int = 50

    /** Default single-line excerpt length. */
    const val DEFAULT_EXCERPT_LENGTH: Int = 140

    private val COMBINING_MARKS = Regex("\\p{M}+")
    private val WHITESPACE = Regex("\\s+")
    private val SEARCH_LOCALE: Locale = Locale.FRENCH

    /** Text as a search compares it: NFD-stripped diacritics, lowercase, collapsed whitespace. */
    fun foldForSearch(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
            .lowercase(SEARCH_LOCALE)
            .replace(WHITESPACE, " ")

    /** The query's words, folded; empty when the query is shorter than [MIN_QUERY_LENGTH]. */
    fun queryTerms(query: String): List<String> {
        val folded = foldForSearch(query).trim()
        if (folded.length < MIN_QUERY_LENGTH) return emptyList()
        return folded.split(' ').filter { it.isNotEmpty() }
    }

    /**
     * Searches loaded [timeline] messages (chronological oldest-to-newest) and returns matching items
     * newest-first. Redacted messages never match. Every query term must appear somewhere in the
     * folded body, sender display name, or attachment filenames.
     */
    fun <T> searchMessages(
        timeline: List<T>,
        query: String,
        limit: Int = MAX_RESULTS,
        toSearchable: (T) -> SearchableMessage,
    ): MessageSearchResult<T> {
        if (limit <= 0) return MessageSearchResult(emptyList(), false)
        val terms = queryTerms(query)
        if (terms.isEmpty()) return MessageSearchResult(emptyList(), false)

        val matches = ArrayList<T>(minOf(limit, timeline.size))
        for (index in timeline.lastIndex downTo 0) {
            val item = timeline[index]
            val searchable = toSearchable(item)
            if (searchable.isRedacted) continue
            val haystack = buildHaystack(searchable)
            if (!terms.all { term -> haystack.contains(term) }) continue
            if (matches.size == limit) {
                return MessageSearchResult(matches, more = true)
            }
            matches.add(item)
        }
        return MessageSearchResult(matches, more = false)
    }

    /** Convenience overload searching [SearchableMessage] lists directly. */
    fun search(
        timeline: List<SearchableMessage>,
        query: String,
        limit: Int = MAX_RESULTS,
    ): MessageSearchResult<SearchableMessage> = searchMessages(timeline, query, limit) { it }

    /** A message's text cut to a single line for a results list, on a word boundary where possible. */
    fun excerptOf(body: String, length: Int = DEFAULT_EXCERPT_LENGTH): String {
        if (length <= 0) return ""
        val line = body.replace(WHITESPACE, " ").trim()
        if (line.length <= length) return line
        val cut = line.lastIndexOf(' ', length)
        val splitIndex = if (cut > length / 2) cut else length
        return "${line.substring(0, splitIndex)}…"
    }

    private fun buildHaystack(message: SearchableMessage): String {
        val raw = if (message.attachmentFilenames.isEmpty()) {
            "${message.body}\n${message.senderDisplayName}"
        } else {
            "${message.body}\n${message.senderDisplayName}\n${message.attachmentFilenames.joinToString("\n")}"
        }
        return foldForSearch(raw)
    }
}
