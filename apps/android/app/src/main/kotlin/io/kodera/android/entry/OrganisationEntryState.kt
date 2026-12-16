package io.kodera.android.entry

import androidx.annotation.StringRes
import io.kodera.android.client.AnonymousDiscoveryState
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.DiscoveryFailure
import io.kodera.android.client.DiscoveryQuery

/** In-memory anonymous metadata presentation only; no identity or membership is represented. */
data class OrganisationEntryState(
    val organisationSlug: String = "",
    val discovery: AnonymousDiscoveryState = AnonymousDiscoveryState.Unavailable(DiscoveryFailure.NotConfigured),
    val configured: Boolean = false,
    val active: Boolean = false,
    /** The one-tap Community entry runs beside the manual form and never overwrites what was typed. */
    val quickEntryBusy: Boolean = false,
    /** The prompt the running one-tap entry was started with (`CREATE` for account creation). */
    val quickEntryPrompt: AuthPrompt? = null,
    /** Why the last one-tap entry did not reach sign-in, as a discovery message resource. */
    @StringRes val quickEntryError: Int? = null,
    val recentWorkspaces: List<RecentWorkspace> = emptyList(),
) {
    val isLoading: Boolean get() = discovery == AnonymousDiscoveryState.Loading
    /** What the typed text resolves to: a pasted workspace address becomes its slug, an email stays an email. */
    val normalizedQuery: DiscoveryQuery? get() = OrganisationEntryViewModel.normalizedQuery(organisationSlug)
    /** True when the typed text resolves to something discovery can send. */
    val canonicalSlug: Boolean get() = normalizedQuery != null
    /** The slug a pasted address resolves to, shown only when it differs from the trimmed, lowercased text. */
    val resolvedSlugPreview: String? get() {
        val slug = (normalizedQuery as? DiscoveryQuery.Slug)?.slug ?: return null
        return slug.takeIf { it != organisationSlug.trim().lowercase() }
    }
    val canLookup: Boolean get() = configured && active && !isLoading && normalizedQuery != null
}
