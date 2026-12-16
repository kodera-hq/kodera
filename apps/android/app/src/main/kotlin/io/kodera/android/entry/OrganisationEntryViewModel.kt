package io.kodera.android.entry

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import io.kodera.android.client.AnonymousDiscoveryOutcome
import io.kodera.android.client.AnonymousDiscoveryResult
import io.kodera.android.client.AnonymousDiscoveryState
import io.kodera.android.client.AnonymousOrganisationMetadata
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.CoreDiscoveryClient
import io.kodera.android.client.DiscoveryFailure
import io.kodera.android.client.DiscoveryOperation
import io.kodera.android.client.DiscoveryQuery
import io.kodera.android.client.DiscoveryState
import io.kodera.android.client.DiscoveryTicket
import java.util.UUID

/** One protected client per retained model; test wiring is internal and no request starts automatically. */
class OrganisationEntryViewModel internal constructor(
    private val configured: Boolean,
    private val discover: ((DiscoveryQuery, (AnonymousDiscoveryOutcome) -> Unit) -> DiscoveryOperation)?,
    private val postMain: (() -> Unit) -> Unit,
    private val isMain: () -> Boolean,
    private val closeClient: () -> Unit = {},
    private var recentStore: RecentWorkspacesStore? = null,
) : ViewModel() {
    private constructor(runtime: EntryDiscoveryRuntime) : this(
        runtime.client != null, runtime.client?.let { it::discover },
        { task -> runtime.handler.post(task) },
        { Looper.myLooper() == Looper.getMainLooper() },
        { runtime.client?.close() },
    )
    constructor() : this(EntryDiscoveryRuntime())
    private val reducer = DiscoveryState()
    private var operation: DiscoveryOperation? = null
    private var currentTicket: DiscoveryTicket? = null
    private var lifecycleId = UUID.randomUUID()
    private var activeOwner: Any? = null
    private var cleared = false
    // The one-tap Community entry: its own fence, so an obsolete answer can neither sign in nor publish.
    private var quickOperation: DiscoveryOperation? = null
    private var quickTicket: Any? = null
    var state by mutableStateOf(OrganisationEntryState(configured = configured))
        private set

    init {
        state = state.copy(recentWorkspaces = recentStore?.load().orEmpty())
        if (!configured) present(DiscoveryFailure.NotConfigured) else publish()
    }
    private fun requireMain() { check(isMain()) }
    fun bindRecentStore(context: Context) {
        requireMain(); if (cleared || recentStore != null) return
        recentStore = RecentWorkspacesStore(context.applicationContext)
        state = state.copy(recentWorkspaces = recentStore?.load().orEmpty())
    }
    fun activate(owner: Any) {
        requireMain(); if (cleared) return
        activeOwner = owner; publish()
    }
    fun deactivate(owner: Any) {
        requireMain(); if (activeOwner !== owner) return
        activeOwner = null; fenceWork(); fenceQuickEntry()
        if (reducer.value !is AnonymousDiscoveryState.Selected && reducer.value !is AnonymousDiscoveryState.Choosing) reducer.reset()
        if (!configured) present(DiscoveryFailure.NotConfigured) else publish()
    }
    fun updateSlug(value: String) {
        requireMain(); if (cleared || value == state.organisationSlug) return
        fenceWork(); reducer.reset(); state = state.copy(organisationSlug = value)
        if (!configured) present(DiscoveryFailure.NotConfigured) else publish()
    }
    fun lookup(onAttemptStarted: () -> Unit = {}) {
        requireMain(); if (cleared || !state.configured || !state.active || state.isLoading) return
        if (state.organisationSlug.isNotBlank() && state.normalizedQuery == null) {
            onAttemptStarted()
            state = state.copy(quickEntryError = null)
            fenceQuickEntry(); present(DiscoveryFailure.InvalidInput)
            return
        }
        if (!state.canLookup) return
        val ownedDiscover = discover ?: return
        val owner = activeOwner ?: return
        val query = state.normalizedQuery ?: return
        onAttemptStarted()
        state = state.copy(quickEntryError = null)
        // One discovery at a time on the shared client: a search supersedes a running one-tap entry.
        fenceQuickEntry()
        fenceWork()
        val ticket = reducer.begin(); currentTicket = ticket
        val capturedLifecycle = lifecycleId
        publish()
        val returned = ownedDiscover(query) { outcome ->
            postMain {
                if (!cleared && activeOwner === owner && lifecycleId == capturedLifecycle && currentTicket === ticket) {
                    currentTicket = null; operation = null
                    reducer.receive(outcome, ticket); recordSelected(); publish()
                }
            }
        }
        if (!cleared && activeOwner === owner && lifecycleId == capturedLifecycle && currentTicket === ticket) operation = returned
        else returned.cancel()
    }

    /**
     * One tap into the public Community organisation: discovers [COMMUNITY_SLUG] and hands the admitted
     * organisation, with [prompt] (`CREATE` for account creation), to [onVerified] to start sign-in. A Community
     * organisation the form already found is used as is, without a second request. Nothing else is accepted:
     * an answer naming another organisation, or none, is reported in [OrganisationEntryState.quickEntryError].
     */
    fun startCommunityAccess(
        prompt: AuthPrompt? = null,
        onAttemptStarted: () -> Unit = {},
        onVerified: (AnonymousOrganisationMetadata, AuthPrompt?) -> Unit,
    ) {
        requireMain(); if (cleared || state.quickEntryBusy) return
        onAttemptStarted()
        state = state.copy(quickEntryError = null)
        communityOrganisation(reducer.value)?.let { known -> onVerified(known, prompt); return }
        val ownedDiscover = discover
        val owner = activeOwner
        if (ownedDiscover == null || owner == null) {
            state = state.copy(quickEntryError = discoveryMessageId(AnonymousDiscoveryState.Unavailable(DiscoveryFailure.NotConfigured)))
            return
        }
        // A manual search still running is cancelled first: the shared client keeps one discovery at a time.
        if (state.isLoading) { fenceWork(); reducer.cancel(); publish() }
        val ticket = Any(); quickTicket = ticket
        state = state.copy(quickEntryBusy = true, quickEntryPrompt = prompt)
        val returned = ownedDiscover(DiscoveryQuery.Slug(COMMUNITY_SLUG)) { outcome ->
            postMain {
                if (cleared || activeOwner !== owner || quickTicket !== ticket) return@postMain
                quickTicket = null; quickOperation = null
                state = state.copy(quickEntryBusy = false, quickEntryPrompt = null)
                when (val resolution = communityResolution(outcome)) {
                    is CommunityResolution.Verified -> onVerified(resolution.organisation, prompt)
                    is CommunityResolution.Failed -> state = state.copy(quickEntryError = resolution.message)
                    CommunityResolution.Cancelled -> Unit
                }
            }
        }
        if (!cleared && activeOwner === owner && quickTicket === ticket) quickOperation = returned
        else returned.cancel()
    }
    fun clearQuickEntryError() {
        requireMain(); if (!cleared) state = state.copy(quickEntryError = null)
    }
    fun cancelCommunityAccess() {
        requireMain(); if (cleared) return
        fenceQuickEntry()
    }
    fun cancelLookup() {
        requireMain(); if (cleared || !state.isLoading) return
        fenceWork(); reducer.cancel(); publish()
    }
    fun clear() {
        requireMain(); if (cleared) return
        fenceWork(); fenceQuickEntry(); reducer.reset(); state = state.copy(organisationSlug = "", quickEntryError = null)
        if (!configured) present(DiscoveryFailure.NotConfigured) else publish()
    }
    fun select(organisationId: String) {
        requireMain(); if (cleared || activeOwner == null) return
        try { reducer.select(organisationId); recordSelected(); publish() }
        catch (_: io.kodera.android.client.DiscoveryDecodingException) { present(DiscoveryFailure.ProtocolViolation) }
    }
    fun selectRecentWorkspace(recent: RecentWorkspace, onAttemptStarted: () -> Unit = {}) {
        requireMain(); if (cleared || !state.configured || !state.active || state.isLoading || !isCanonicalSlug(recent.slug)) return
        updateSlug(recent.slug)
        lookup(onAttemptStarted)
    }
    fun clearRecentWorkspaces() {
        requireMain(); if (cleared) return
        recentStore?.clear()
        state = state.copy(recentWorkspaces = emptyList())
    }
    private fun recordSelected() {
        val selected = (reducer.value as? AnonymousDiscoveryState.Selected)?.metadata ?: return
        recentStore?.let { state = state.copy(recentWorkspaces = it.record(selected.organisationSlug, selected.displayName)) }
    }
    private fun fenceWork() {
        currentTicket = null; lifecycleId = UUID.randomUUID()
        val retired = operation; operation = null; retired?.cancel()
    }
    private fun fenceQuickEntry() {
        quickTicket = null
        val retired = quickOperation; quickOperation = null; retired?.cancel()
        if (state.quickEntryBusy || state.quickEntryPrompt != null) {
            state = state.copy(quickEntryBusy = false, quickEntryPrompt = null)
        }
    }
    private fun publish() {
        requireMain()
        state = state.copy(discovery = reducer.value, configured = configured && !cleared, active = activeOwner != null && !cleared)
    }
    private fun present(failure: DiscoveryFailure) {
        fenceWork(); val ticket = reducer.begin()
        reducer.receive(AnonymousDiscoveryOutcome.Failure(failure), ticket); publish()
    }
    override fun onCleared() {
        requireMain(); cleared = true; activeOwner = null; fenceWork(); fenceQuickEntry(); reducer.reset(); publish()
        closeClient()
        super.onCleared()
    }

    /** What a one-tap Community discovery answered, reduced to what the entry screen does next. */
    sealed interface CommunityResolution {
        data class Verified(val organisation: AnonymousOrganisationMetadata) : CommunityResolution
        data class Failed(@StringRes val message: Int) : CommunityResolution
        data object Cancelled : CommunityResolution
    }

    companion object {
        /**
         * The canonical slug of the public Community organisation. A slug, not an origin: discovery still
         * resolves its realm and issuer, and admits that issuer against the configured origins.
         */
        const val COMMUNITY_SLUG = "community"

        /**
         * Normalises what a member types or pastes into one discovery query, locally and without a URL parser:
         * - a pasted workspace address or path (`atelier.kodera.io/rooms`, with or without a scheme or port)
         *   whose host is made of lowercase DNS labels becomes the slug of its first label, `www.` dropped;
         * - other text holding `@` is an email (trimmed); Core matches its domain against verified domains;
         * - anything else is lowercased, and a bare host (`atelier.kodera.io`) is reduced to its first label.
         * The result must still be a canonical slug or a plausible email, or there is nothing to send.
         */
        fun normalizedQuery(raw: String): DiscoveryQuery? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            // A scheme ends in ":" before its double slash; splitting on "/" drops both the scheme and any path.
            val components = trimmed.lowercase().split('/').filter { it.isNotEmpty() }
            val firstHost = components.firstOrNull { !it.endsWith(':') }
            if ('/' in trimmed && firstHost != null && '@' !in firstHost) {
                slugFromHost(firstHost, requireMultiLabel = true)?.let { return DiscoveryQuery.Slug(it) }
            }
            if ('@' in trimmed) return if (isPlausibleEmail(trimmed)) DiscoveryQuery.Email(trimmed) else null
            if ('/' in trimmed) return null
            val host = firstHost ?: return null
            return slugFromHost(host, requireMultiLabel = false)?.let { DiscoveryQuery.Slug(it) }
        }

        private fun slugFromHost(rawHost: String, requireMultiLabel: Boolean): String? {
            val hostOnly = if (':' in rawHost) {
                val port = rawHost.substringAfter(':')
                if (port.isEmpty() || port.length > 5 || port.first() == '0' || !port.all { it in '0'..'9' }) return null
                val portNumber = port.toIntOrNull() ?: return null
                if (portNumber !in 1..65535) return null
                rawHost.substringBefore(':')
            } else {
                rawHost
            }
            val labels = hostOnly.split('.')
            if (requireMultiLabel && labels.size < 2) return null
            if (labels.any { !isDnsLabel(it) }) return null
            val slug = (if (labels.size > 1 && labels.first() == "www") labels.drop(1) else labels).firstOrNull() ?: return null
            return slug.takeIf(::isCanonicalSlug)
        }

        /** The bounds Core applies to `RealmDiscoveryRequest.slug`; the discovery client re-checks before sending. */
        fun isCanonicalSlug(value: String): Boolean {
            fun alphaNumeric(c: Char) = c in 'a'..'z' || c in '0'..'9'
            return value.length in 5..20 && alphaNumeric(value.first()) && alphaNumeric(value.last()) &&
                value.all { alphaNumeric(it) || it == '-' }
        }

        private fun isDnsLabel(label: String): Boolean {
            fun alphaNumeric(c: Char) = c in 'a'..'z' || c in '0'..'9'
            return label.length in 1..63 && alphaNumeric(label.first()) && alphaNumeric(label.last()) &&
                label.all { alphaNumeric(it) || it == '-' }
        }

        /**
         * A cheap shape check so the Search button reflects what will be sent; the discovery client applies
         * Core's exact email grammar and answers `InvalidInput` for anything it refuses.
         */
        private fun isPlausibleEmail(value: String): Boolean {
            if (value.length !in 3..254 || !value.all { it.code in 33..126 }) return false
            val parts = value.split('@')
            if (parts.size != 2 || parts[0].length !in 1..64) return false
            val domain = parts[1].split('.')
            return domain.size >= 2 && domain.all { it.isNotEmpty() }
        }

        /**
         * Only the organisation whose canonical slug is [COMMUNITY_SLUG] is accepted: a lookup answering with
         * another organisation, or none, is reported rather than signed into.
         */
        fun communityResolution(outcome: AnonymousDiscoveryOutcome): CommunityResolution = when (outcome) {
            is AnonymousDiscoveryOutcome.Result -> when (val result = outcome.value) {
                is AnonymousDiscoveryResult.Single -> result.metadata.takeIf { it.organisationSlug == COMMUNITY_SLUG }
                is AnonymousDiscoveryResult.Multiple -> result.choices.firstOrNull { it.organisationSlug == COMMUNITY_SLUG }
                AnonymousDiscoveryResult.NoMatch -> null
            }?.let { CommunityResolution.Verified(it) }
                ?: CommunityResolution.Failed(discoveryMessageId(AnonymousDiscoveryState.NoMatch))
            is AnonymousDiscoveryOutcome.Failure ->
                CommunityResolution.Failed(discoveryMessageId(AnonymousDiscoveryState.Unavailable(outcome.failure)))
            AnonymousDiscoveryOutcome.Cancelled -> CommunityResolution.Cancelled
        }

        /** A Community organisation the manual form already found or listed, reused without a second request. */
        fun communityOrganisation(state: AnonymousDiscoveryState): AnonymousOrganisationMetadata? = when (state) {
            is AnonymousDiscoveryState.Selected -> state.metadata.takeIf { it.organisationSlug == COMMUNITY_SLUG }
            is AnonymousDiscoveryState.Choosing -> state.choices.firstOrNull { it.organisationSlug == COMMUNITY_SLUG }
            else -> null
        }
    }
}

/** Production-only Android wiring; host tests exercise the same ownership logic without a Looper. */
private class EntryDiscoveryRuntime {
    val client = DeploymentConfiguration.read().discovery?.let { CoreDiscoveryClient(it) }
    val handler = Handler(Looper.getMainLooper())
}
