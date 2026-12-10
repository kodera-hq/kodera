package io.kodera.android.session

import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.SessionFence
import io.kodera.android.domain.AttachmentMetadataRef

/** Process-memory outbounds owned by one signed-in session; invalidation is terminal. */
internal class FailedSendStore(private val ownerFence: SessionFence) {
    // These are plain objects deliberately: their diagnostic string never contains a message body.
    class Entry(
        val message: MatrixTimelineMessage,
        val body: String,
        val stagedPayloads: List<AttachmentUploadPayload>,
        val uploadedRefs: List<AttachmentMetadataRef>,
    )

    private data class Scope(val organisationId: String, val channelId: String)
    private val entries = LinkedHashMap<Scope, LinkedHashMap<String, Entry>>()
    private var ended = false

    init { ownerFence.registerCancellation { end() } }

    @Synchronized fun entries(organisationId: String, channelId: String): List<Entry> =
        if (ended || ownerFence.isInvalidated) emptyList()
        else entries[Scope(organisationId, channelId)]?.values?.toList().orEmpty()

    @Synchronized fun put(organisationId: String, channelId: String, entry: Entry) {
        if (ended || ownerFence.isInvalidated) return
        val transactionId = entry.message.transactionId ?: return
        entries.getOrPut(Scope(organisationId, channelId)) { LinkedHashMap() }[transactionId] = entry
    }

    @Synchronized fun remove(organisationId: String, channelId: String, transactionId: String): Boolean {
        val key = Scope(organisationId, channelId)
        val channel = entries[key] ?: return false
        val removed = channel.remove(transactionId) != null
        if (channel.isEmpty()) entries.remove(key)
        return removed
    }

    /** Also refuses late writers that still hold this store after session replacement. */
    @Synchronized fun end() {
        ended = true
        entries.clear()
    }
}
