package io.kodera.android.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.client.AcceptedOwner
import io.kodera.android.client.BlockedMemberRecord
import io.kodera.android.client.BlockedMembersPage
import io.kodera.android.client.CoreSafetyClient
import io.kodera.android.client.MatrixReactionSummary
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.SafetyFailure
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.domain.TrustPolicy
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Blocking one verified member, as the message actions offer it. Every read is observable by Compose. */
internal interface BlockMemberAction {
    val displayName: String
    val isBlocked: Boolean
    val isBlocking: Boolean
    val failure: SafetyFailure?
    fun block()
    fun dismissFailure()
}

/**
 * The members one signed-in person has blocked in one organisation, held in memory only and never reused for
 * another person or organisation: its owner closes it at sign-out and at every organisation change.
 *
 * Main thread only, except the blocking Core calls, which run on workers and publish nothing once [close] ran.
 *
 * A person stays hidden until an unblock is confirmed or a complete list no longer names them. A failed,
 * interrupted or overtaken read can add people to the list, never take one off it.
 */
internal class BlockedMembersController(
    val owner: AcceptedOwner,
    val organisationId: String,
    private val mainExecutor: Executor,
    private val workerExecutor: Executor,
    /** The session's current client, or null while it can send nothing. */
    private val clientProvider: () -> CoreSafetyClient?,
    private val isCurrent: () -> Boolean,
    private val requestList: (CoreSafetyClient, String, String?, Int) -> SafetyOutcome<BlockedMembersPage>,
    private val requestBlock: (CoreSafetyClient, String, String) -> SafetyOutcome<BlockedMemberRecord>,
    private val requestUnblock: (CoreSafetyClient, String) -> SafetyOutcome<Unit>,
    /** Blocks, on a worker. Display names by membership ID, for as many of these members as the directory shows. */
    private val fetchNames: (Set<String>) -> Map<String, String> = { emptyMap() },
    /** Matrix sender to membership ID, as Core resolved them for the open conversation. */
    private val resolvedSenders: () -> Map<String, String> = { emptyMap() },
    private val onHiddenSendersChanged: (Set<String>) -> Unit = {},
) {
    @Volatile var isClosed = false
        private set

    /** By membership ID, in Core's order. */
    private var records by mutableStateOf<Map<String, BlockedMemberRecord>>(emptyMap())
    private var names by mutableStateOf<Map<String, String>>(emptyMap())
    private var pending by mutableStateOf<Set<String>>(emptySet())
    private var failures by mutableStateOf<Map<String, SafetyFailure>>(emptyMap())

    /** Matrix senders of blocked members, learned from the sender resolver: Core may not name them in the record. */
    private val learnedSenders = HashMap<String, String>()
    /** One per member, kept while its result is unknown so that a retry repeats the same request. */
    private class BlockIntention(val key: String, val sender: String?, val displayName: String?)
    private val blockIntentions = HashMap<String, BlockIntention>()
    /** Members whose unblock ended without a usable answer; a complete list without them settles it. */
    private val unsettledUnblocks = HashSet<String>()
    /** Advances with every block or unblock that took effect, or may have, so that an older list cannot undo it. */
    private var revision = 0L
    /** Core has answered for this resource before: from then on "no such resource" is a failure, not an older server. */
    private var serverConfirmedSupport = false
    private var loadTicket: Any? = null
    private var namesRequested = false
    /** Asked for since the management sheet opened: a member the directory does not show keeps the generic label. */
    private val namesAsked = HashSet<String>()
    private var namesTicket: Any? = null

    /** Matrix user IDs whose messages are hidden from this person. */
    var hiddenSenders by mutableStateOf<Set<String>>(emptySet())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var loadFailure by mutableStateOf<SafetyFailure?>(null)
        private set
    /** True once a complete list, or an older server's "no such resource", was read. */
    var hasLoaded by mutableStateOf(false)
        private set
    /** False while Core answers that it has no blocks resource: nobody can be blocked there. */
    var isSupported by mutableStateOf(true)
        private set

    val members: List<BlockedMemberRecord> get() = records.values.toList()
    fun displayName(membershipId: String): String? = names[membershipId]
    fun isBlocked(membershipId: String): Boolean = membershipId in records
    fun isPending(membershipId: String): Boolean = membershipId in pending
    fun failure(membershipId: String): SafetyFailure? = failures[membershipId]
    fun dismissFailure(membershipId: String) { failures = failures - membershipId }

    /** Reads the whole list again. The latest call wins: an earlier read still in flight is dropped. */
    fun load() {
        if (isClosed || !isCurrent()) return
        val client = clientProvider() ?: run {
            if (!isLoading) loadFailure = SafetyFailure.Unavailable
            return
        }
        val ticket = Any()
        val startedAt = revision
        loadTicket = ticket
        isLoading = true
        loadFailure = null
        val accepted = onWorker({ readAllPages(client) }) { result ->
            if (result.firstPageRead) serverConfirmedSupport = true
            if (loadTicket !== ticket) return@onWorker
            loadTicket = null
            isLoading = false
            if (!isCurrent()) return@onWorker
            // Someone was blocked or unblocked while this list was being read; it may predate that.
            if (revision != startedAt) load() else publish(result)
        }
        if (!accepted) {
            loadTicket = null
            isLoading = false
            loadFailure = SafetyFailure.Unavailable
        }
    }

    fun loadIfFailed() {
        if (loadFailure?.isRetryable == true && !isLoading) load()
    }

    /** The management sheet opened: read the current list, and the names of the members on it. */
    fun prepareManagement() {
        namesRequested = true
        namesAsked.clear()
        if (!isLoading) load()
        loadNames()
    }

    /** The sender resolver learned more memberships; a blocked member may be among them. */
    fun onSendersResolved() {
        if (!isClosed) refreshHiddenSenders()
    }

    fun action(membershipId: String, sender: String, senderName: String): BlockMemberAction {
        val blocks = this
        return object : BlockMemberAction {
            override val displayName: String = senderName
            override val isBlocked: Boolean get() = blocks.isBlocked(membershipId)
            override val isBlocking: Boolean get() = blocks.isPending(membershipId)
            override val failure: SafetyFailure? get() = blocks.failure(membershipId)
            override fun block() { blocks.block(membershipId, sender, senderName) }
            override fun dismissFailure() { blocks.dismissFailure(membershipId) }
        }
    }

    /** membershipId and sender must come from the same verified resolution. */
    fun block(membershipId: String, sender: String?, displayName: String?) {
        if (isClosed || membershipId in pending || membershipId in records) return
        val client = clientProvider()?.takeIf { isCurrent() } ?: return refuse(membershipId, SafetyFailure.Unavailable)
        val intention = blockIntentions.getOrPut(membershipId) {
            BlockIntention(UUID.randomUUID().toString(), sender, displayName)
        }
        submit(membershipId, { requestBlock(client, membershipId, intention.key) }) { outcome ->
            if (outcome !is SafetyOutcome.Refused || !outcome.error.isRetryable) blockIntentions.remove(membershipId)
            when (outcome) {
                is SafetyOutcome.Accepted -> {
                    revision++
                    serverConfirmedSupport = true
                    records = records + withKnownSenders(mapOf(membershipId to outcome.receipt))
                    recordBlocked(membershipId, intention)
                    refreshHiddenSenders()
                }
                is SafetyOutcome.Refused -> {
                    // A list read meanwhile may already show that the block took effect.
                    if (membershipId !in records) refuse(membershipId, outcome.error)
                    if (outcome.error.isRetryable) reconcile()
                }
                SafetyOutcome.SignedOut -> refuse(membershipId, SafetyFailure.Forbidden)
            }
        }
    }

    private fun recordBlocked(membershipId: String, intention: BlockIntention) {
        if (!intention.displayName.isNullOrBlank()) names = names + (membershipId to intention.displayName)
        if (intention.sender != null) learnedSenders[intention.sender] = membershipId
        dismissFailure(membershipId)
    }

    fun unblock(membershipId: String) {
        if (isClosed || membershipId in pending || membershipId !in records) return
        val client = clientProvider()?.takeIf { isCurrent() } ?: return refuse(membershipId, SafetyFailure.Unavailable)
        submit(membershipId, { requestUnblock(client, membershipId) }) { outcome ->
            unsettledUnblocks.remove(membershipId)
            when {
                // Not blocked any more is what was asked for, whoever removed the block.
                outcome is SafetyOutcome.Accepted || outcome == SafetyOutcome.Refused(SafetyFailure.NotFound) -> {
                    revision++
                    if (outcome is SafetyOutcome.Accepted) serverConfirmedSupport = true
                    blockIntentions.remove(membershipId)
                    records = records - membershipId
                    refreshHiddenSenders()
                }
                outcome is SafetyOutcome.Refused -> {
                    // A complete list read meanwhile may already show that the unblock took effect.
                    if (membershipId in records) {
                        refuse(membershipId, outcome.error)
                        if (outcome.error.isRetryable) unsettledUnblocks.add(membershipId)
                    }
                    if (outcome.error.isRetryable) reconcile()
                }
                else -> refuse(membershipId, SafetyFailure.Forbidden)
            }
        }
    }

    /** A change without a usable answer may still have taken effect: drop any older read and ask Core what stands. */
    private fun reconcile() {
        revision++
        load()
    }

    /** Forgets everything at once, and tells the observer so. Answers still on their way are dropped. */
    fun close() {
        if (isClosed) return
        isClosed = true
        loadTicket = null
        namesTicket = null
        namesRequested = false
        namesAsked.clear()
        learnedSenders.clear()
        blockIntentions.clear()
        unsettledUnblocks.clear()
        records = emptyMap()
        names = emptyMap()
        pending = emptySet()
        failures = emptyMap()
        hiddenSenders = emptySet()
        isLoading = false
        loadFailure = null
        hasLoaded = false
        onHiddenSendersChanged(emptySet())
    }

    private fun refuse(membershipId: String, failure: SafetyFailure) {
        failures = failures + (membershipId to failure)
    }

    private fun <T> submit(membershipId: String, request: () -> SafetyOutcome<T>, settle: (SafetyOutcome<T>) -> Unit) {
        pending = pending + membershipId
        dismissFailure(membershipId)
        val accepted = onWorker({
            runCatching { request() }.getOrElse { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
        }) { outcome ->
            pending = pending - membershipId
            settle(outcome)
        }
        if (!accepted) {
            pending = pending - membershipId
            refuse(membershipId, SafetyFailure.Unavailable)
        }
    }

    /** False when the worker is shutting down. [publish] never runs after [close]. */
    private fun <T> onWorker(work: () -> T, publish: (T) -> Unit): Boolean = try {
        workerExecutor.execute {
            if (isClosed) return@execute
            val result = work()
            try {
                mainExecutor.execute { if (!isClosed) publish(result) }
            } catch (_: RejectedExecutionException) {
                // The main executor is shutting down; nothing can be shown any more.
            }
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private class ListResult(
        val records: Map<String, BlockedMemberRecord>,
        /** Null only when every page was read. */
        val failure: SafetyFailure?,
        val firstPageRead: Boolean,
    )

    private fun readAllPages(client: CoreSafetyClient): ListResult {
        val read = LinkedHashMap<String, BlockedMemberRecord>()
        val cursors = HashSet<String>()
        var cursor: String? = null
        for (pageNumber in 0 until MAX_PAGES) {
            if (isClosed) break
            val from = cursor
            val outcome = runCatching { requestList(client, organisationId, from, CoreSafetyClient.MAX_BLOCKS_PAGE_SIZE) }
                .getOrElse { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
            when (outcome) {
                is SafetyOutcome.Accepted -> {
                    outcome.receipt.items.forEach { read[it.membershipId] = it.withSenderFrom(read[it.membershipId]) }
                    if (!outcome.receipt.hasMore) return ListResult(read, null, firstPageRead = true)
                    val next = outcome.receipt.nextCursor
                    // A list that sends the reader in circles is not a complete one.
                    if (next == null || !cursors.add(next)) return ListResult(read, SafetyFailure.ProtocolViolation, true)
                    cursor = next
                }
                is SafetyOutcome.Refused -> return ListResult(read, outcome.error, pageNumber > 0)
                SafetyOutcome.SignedOut -> return ListResult(read, SafetyFailure.Forbidden, pageNumber > 0)
            }
        }
        return ListResult(read, SafetyFailure.ProtocolViolation, firstPageRead = true)
    }

    private fun publish(result: ListResult) {
        val failure = result.failure
        when {
            failure == null -> {
                records = withKnownSenders(result.records)
                hasLoaded = true
                isSupported = true
                for (membershipId in unsettledUnblocks.filter { it !in records }) {
                    unsettledUnblocks.remove(membershipId)
                    dismissFailure(membershipId)
                }
            }
            // A Core that predates blocking has no such resource: an empty list, not an error.
            failure == SafetyFailure.NotFound && !result.firstPageRead &&
                !serverConfirmedSupport && records.isEmpty() -> {
                hasLoaded = true
                isSupported = false
            }
            else -> {
                records = records + withKnownSenders(result.records)
                if (serverConfirmedSupport) isSupported = true
                loadFailure = failure
            }
        }
        // Being listed, even by an incomplete read, confirms a block whose own answer was lost.
        for (membershipId in result.records.keys) {
            blockIntentions.remove(membershipId)?.let { recordBlocked(membershipId, it) }
        }
        refreshHiddenSenders()
        loadNames()
    }

    /** Core may stop naming the Matrix account of someone still blocked; the one already known keeps them hidden. */
    private fun withKnownSenders(read: Map<String, BlockedMemberRecord>): Map<String, BlockedMemberRecord> =
        read.mapValues { (membershipId, record) -> record.withSenderFrom(records[membershipId]) }

    private fun BlockedMemberRecord.withSenderFrom(known: BlockedMemberRecord?): BlockedMemberRecord =
        if (matrixUserId == null && known?.matrixUserId != null) copy(matrixUserId = known.matrixUserId) else this

    private fun refreshHiddenSenders() {
        val blocked = records
        learnedSenders.values.retainAll { it in blocked }
        for ((sender, membershipId) in resolvedSenders()) {
            if (membershipId in blocked) learnedSenders[sender] = membershipId
        }
        val next = blocked.values.mapNotNullTo(LinkedHashSet()) { it.matrixUserId }.apply { addAll(learnedSenders.keys) }
        if (next != hiddenSenders) {
            hiddenSenders = next
            onHiddenSendersChanged(next)
        }
    }

    private fun loadNames() {
        if (!namesRequested || namesTicket != null || isClosed || !isCurrent()) return
        val missing = records.keys - names.keys - namesAsked
        if (missing.isEmpty()) return
        namesAsked.addAll(missing)
        val ticket = Any()
        namesTicket = ticket
        val accepted = onWorker({ runCatching { fetchNames(missing) }.getOrDefault(emptyMap()) }) { found ->
            if (namesTicket !== ticket) return@onWorker
            namesTicket = null
            names = found.filter { (id, name) -> id in missing && name.isNotBlank() } + names
            loadNames()
        }
        if (!accepted) namesTicket = null
    }

    companion object {
        /** Far above any real list; only a bound on a server that never ends it. */
        private const val MAX_PAGES = 50

        fun canServe(organisationId: String): Boolean = TrustPolicy.canonicalNonNilUUID(organisationId)
    }
}

/**
 * This timeline without the messages and reactions of [hidden] senders, nor the quotes of those messages in other
 * people's replies. The same list when nothing is hidden. [ownUserId]'s own messages and reactions always stay.
 */
internal fun List<MatrixTimelineMessage>.withoutSenders(
    hidden: Set<String>,
    ownUserId: String? = null,
): List<MatrixTimelineMessage> {
    if (hidden.isEmpty()) return this
    val isHidden = { sender: String -> sender in hidden && sender != ownUserId }
    val (removed, kept) = partition { isHidden(it.sender) }
    val removedEvents = removed.mapNotNullTo(HashSet()) { it.eventId }
    var changed = removed.isNotEmpty()
    val shown = kept.map { message ->
        val quotesHidden = message.replyPreview?.eventId in removedEvents
        val hiddenReacted = message.reactions.any { reaction -> reaction.senders.any(isHidden) }
        if (!quotesHidden && !hiddenReacted) return@map message
        changed = true
        message.copy(
            replyPreview = if (quotesHidden) null else message.replyPreview,
            reactions = if (hiddenReacted) message.reactions.mapNotNull { it.withoutSenders(isHidden) } else message.reactions,
        )
    }
    return if (changed) shown else this
}

/** Null when nobody but hidden people reacted with this key. */
private fun MatrixReactionSummary.withoutSenders(isHidden: (String) -> Boolean): MatrixReactionSummary? {
    val left = senders.filterNotTo(LinkedHashSet(), isHidden)
    return when (left.size) {
        senders.size -> this
        0 -> null
        else -> copy(count = left.size, senders = left)
    }
}
