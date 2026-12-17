package io.kodera.android.client

import io.kodera.android.client.confidential.ConfidentialBoundaryTracker
import io.kodera.android.client.confidential.ConfidentialRequestedFeature
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.domain.DocsPadSummary
import io.kodera.android.domain.DocsWorkspaceError
import io.kodera.android.domain.DocsWorkspaceFailure
import io.kodera.android.domain.DocsWorkspacePhase
import io.kodera.android.domain.DocsWorkspaceScope
import io.kodera.android.domain.DocsWorkspaceState

/** In-process preview fence, not a provider credential or proof of organisation membership. */
class DocsPreviewContext internal constructor(private val owner: Any, private val generation: Any,
    val scope: DocsWorkspaceScope) {
    internal fun matches(owner: Any, generation: Any, scope: DocsWorkspaceScope) =
        this.owner === owner && this.generation === generation && this.scope == scope
}

/** No Docs API or browser integration is provisioned here; callers can only supply local metadata. */
class DocsWorkspaceController(
    scope: DocsWorkspaceScope,
    private val isConfidentialChannel: Boolean = false,
    private val isScopeConfidential: (DocsWorkspaceScope) -> Boolean = { isConfidentialChannel },
) {
    private val owner = Any()
    private var generation = Any()
    private var state = DocsWorkspaceState.unprovisioned(scope)
    private val observers = mutableMapOf<Any, () -> Unit>()

    /** Clean D-G5 / KDE1 refusal when the backing channel is confidential or quarantined. */
    fun confidentialRefusal(targetScope: DocsWorkspaceScope = state.scope): ConfidentialUnsupportedReason? =
        ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = isConfidentialChannel || isScopeConfidential(targetScope),
            requestedFeature = ConfidentialRequestedFeature.PAGES_DOCUMENT,
        )

    /**
     * Revalidates confidentiality for the current scope. When the backing channel has become
     * confidential or quarantined, clears any active preview and retained pads immediately and
     * notifies all active observers so they receive `null`.
     *
     * Returns `true` when the scope remains non-confidential, `false` when revoked.
     */
    @Synchronized fun revalidateConfidentiality(): Boolean {
        if (confidentialRefusal(state.scope) != null) {
            if (state.phase != DocsWorkspacePhase.STOPPED &&
                (state.phase == DocsWorkspacePhase.LOCAL_PREVIEW_ONLY || state.pads.isNotEmpty())
            ) {
                clear(DocsWorkspaceState.unprovisioned(state.scope))
            }
            return false
        }
        return true
    }

    @Synchronized fun snapshot(): DocsWorkspaceState {
        revalidateConfidentiality()
        return state
    }
    @Synchronized fun beginLocalPreview(pads: List<DocsPadSummary>): DocsPreviewContext {
        if (confidentialRefusal(state.scope) != null) {
            if (state.phase != DocsWorkspacePhase.STOPPED) {
                clear(DocsWorkspaceState.unprovisioned(state.scope))
            }
            throw DocsWorkspaceFailure(DocsWorkspaceError.UNAUTHORISED_UPDATE)
        }
        val next = state.localPreview(pads)
        generation = Any()
        state = next
        val context = DocsPreviewContext(owner, generation, state.scope)
        publish()
        return context
    }
    @Synchronized fun replacePads(context: DocsPreviewContext?, pads: List<DocsPadSummary>) {
        if (confidentialRefusal(state.scope) != null) {
            if (state.phase != DocsWorkspacePhase.STOPPED) {
                clear(DocsWorkspaceState.unprovisioned(state.scope))
            }
            throw DocsWorkspaceFailure(DocsWorkspaceError.UNAUTHORISED_UPDATE)
        }
        requireContext(context)
        val next = state.replacingPads(pads)
        state = next
        publish()
    }
    @Synchronized fun leave() {
        if (state.phase == DocsWorkspacePhase.STOPPED) return
        clear(DocsWorkspaceState.unprovisioned(state.scope))
    }
    /** Disposal belongs to one preview lifetime and cannot clear a replacement preview. */
    @Synchronized fun leavePreview(context: DocsPreviewContext?) { if (valid(context)) leave() }
    @Synchronized fun stop() = clear(DocsWorkspaceState.stopped(state.scope))
    @Synchronized fun switchScope(scope: DocsWorkspaceScope) {
        if (state.phase == DocsWorkspacePhase.STOPPED) throw DocsWorkspaceFailure(DocsWorkspaceError.STOPPED)
        if (confidentialRefusal(scope) != null) {
            // Fail closed: clear any active preview before refusing switch into a confidential/quarantined channel.
            clear(DocsWorkspaceState.unprovisioned(state.scope))
            throw DocsWorkspaceFailure(DocsWorkspaceError.UNAUTHORISED_UPDATE)
        }
        clear(DocsWorkspaceState.unprovisioned(scope))
    }
    @Synchronized fun previewSnapshot(context: DocsPreviewContext?): DocsWorkspaceState? {
        if (!revalidateConfidentiality()) return null
        return if (valid(context)) state else null
    }

    /** Bounded local subscriptions; close releases callbacks captured by a disposed card. */
    @Synchronized fun observe(context: DocsPreviewContext?, observer: (DocsWorkspaceState?) -> Unit): AutoCloseable {
        if (observers.size >= MAX_OBSERVERS) throw DocsWorkspaceFailure(DocsWorkspaceError.INVALID_PADS)
        val key = Any()
        val notify = { observer(previewSnapshot(context)) }
        observers[key] = notify
        try { notify() } catch (error: Throwable) { observers.remove(key); throw error }
        return AutoCloseable { synchronized(this) { observers.remove(key) } }
    }
    private fun valid(context: DocsPreviewContext?) = state.phase == DocsWorkspacePhase.LOCAL_PREVIEW_ONLY &&
        context?.matches(owner, generation, state.scope) == true
    private fun requireContext(context: DocsPreviewContext?) {
        if (!valid(context)) throw DocsWorkspaceFailure(DocsWorkspaceError.UNAUTHORISED_UPDATE)
    }
    private fun clear(next: DocsWorkspaceState) {
        generation = Any()
        state = next
        publish()
    }
    private fun publish() {
        // UI failure cannot undo a clear; snapshot the bounded collection for safe unsubscribe.
        observers.values.toList().forEach { runCatching { it() } }
    }
    companion object { const val MAX_OBSERVERS = 64 }
}

/** A read-only UI handle that can never follow a replacement scope or preview lifetime. */
class DocsWorkspaceSession(private val controller: DocsWorkspaceController, private val context: DocsPreviewContext) {
    val scope: DocsWorkspaceScope get() = context.scope
    fun snapshot(): DocsWorkspaceState? = controller.previewSnapshot(context)
    fun observe(observer: (DocsWorkspaceState?) -> Unit): AutoCloseable = controller.observe(context, observer)
    fun leave() = controller.leavePreview(context)
}
