package io.kodera.android.entry

import io.kodera.android.R
import io.kodera.android.client.AnonymousDiscoveryOutcome
import io.kodera.android.client.AnonymousDiscoveryResult
import io.kodera.android.client.AnonymousDiscoveryState
import io.kodera.android.client.AnonymousOrganisationMetadata
import io.kodera.android.client.DiscoveryOperation
import io.kodera.android.client.DiscoveryFailure
import io.kodera.android.client.DiscoveryQuery
import io.kodera.android.client.TransportFailure
import io.kodera.android.entry.OrganisationEntryViewModel.CommunityResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrganisationEntryViewModelTests {
    private class LookupFixture {
        val pending = ArrayDeque<() -> Unit>()
        var answer: ((AnonymousDiscoveryOutcome) -> Unit)? = null
        var cancels = 0
        var starts = 0
        val model = OrganisationEntryViewModel(true, { _, completion ->
            answer = completion
            object : DiscoveryOperation { override fun cancel() { cancels++ } }
        }, { pending.add(it) }, { true })
        init { model.activate(Any()) }
        fun deliver(outcome: AnonymousDiscoveryOutcome) {
            checkNotNull(answer)(outcome)
            while (pending.isNotEmpty()) pending.removeFirst()()
        }
    }

    @Test fun communityCancelFencesALateVerifiedAnswerAndClearsNoticeAtStart() {
        val fixture = LookupFixture()
        var verified = 0
        fixture.model.startCommunityAccess(onAttemptStarted = { fixture.starts++ }) { _, _ -> verified++ }
        assertTrue(fixture.model.state.quickEntryBusy)
        assertEquals(1, fixture.starts)
        fixture.model.cancelCommunityAccess()
        assertFalse(fixture.model.state.quickEntryBusy)
        assertEquals(1, fixture.cancels)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("community"))))
        assertEquals(0, verified)
        assertNull(fixture.model.state.quickEntryError)
    }

    @Test fun manualCancelFencesALateSearchAnswerAndClearsNoticeAtStart() {
        val fixture = LookupFixture()
        fixture.model.updateSlug("atelier")
        fixture.model.lookup { fixture.starts++ }
        assertTrue(fixture.model.state.isLoading)
        assertEquals(1, fixture.starts)
        fixture.model.cancelLookup()
        assertEquals(1, fixture.cancels)
        fixture.deliver(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE)))
        assertEquals(AnonymousDiscoveryState.Cancelled, fixture.model.state.discovery)
    }

    @Test fun newSearchClearsCommunityFailureAndKeepsOfflineFailureAtTheField() {
        val fixture = LookupFixture()
        fixture.model.startCommunityAccess { _, _ -> error("unexpected verification") }
        fixture.deliver(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE)))
        assertEquals(R.string.discovery_offline, fixture.model.state.quickEntryError)
        fixture.model.updateSlug("atelier")
        fixture.model.lookup { fixture.starts++ }
        assertNull(fixture.model.state.quickEntryError)
        fixture.deliver(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE)))
        assertEquals(AnonymousDiscoveryState.Unavailable(DiscoveryFailure.Transport(TransportFailure.OFFLINE)), fixture.model.state.discovery)
        assertEquals(1, fixture.starts)
    }

    private fun normalise(raw: String) = OrganisationEntryViewModel.normalizedQuery(raw)

    private fun organisation(slug: String) = AnonymousOrganisationMetadata(
        organisationId = "org-$slug", organisationSlug = slug, displayName = slug.replaceFirstChar { it.uppercase() },
        realm = slug, issuer = "issuer.$slug.example", openidConfigurationUrl = "issuer.$slug.example/openid",
    )

    @Test
    fun normalisesSlugsHostsAndPastedWorkspaceAddressesToOneSlug() {
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("atelier"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("  Atelier \n"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("atelier.kodera.io"))
        assertEquals(DiscoveryQuery.Slug("community"), normalise("community.kodera.io"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("www.atelier.example"))
        // A scheme ends in ":" before its double slash; the scheme, port and path are all dropped.
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("HTTPS:" + "//Atelier.Kodera.io/rooms/general"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("www.atelier.example:8443/"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("atelier.kodera.io:8443"))
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("atelier.kodera.io/"))
    }

    @Test
    fun hostWithSlashWinsOverAnEmailLaterInThePath() {
        assertEquals(DiscoveryQuery.Slug("atelier"), normalise("atelier.kodera.io/people/ada@atelier.example"))
    }

    @Test
    fun textWhoseFirstSegmentIsNotAStrictHostStaysAnEmail() {
        assertEquals(DiscoveryQuery.Email("sales.eu+west/ops@atelier.example"), normalise("sales.eu+west/ops@atelier.example"))
        assertEquals(DiscoveryQuery.Email("sales/ops@atelier.example"), normalise("sales/ops@atelier.example"))
        assertEquals(DiscoveryQuery.Email("ada@atelier.example"), normalise("ada@atelier.example"))
        assertEquals(DiscoveryQuery.Email("ada@atelier.example"), normalise(" ada@atelier.example "))
        // A first segment holding "@" is never read as a host.
        assertEquals(DiscoveryQuery.Email("ada@atelier.example/x"), normalise("ada@atelier.example/x"))
    }

    @Test
    fun refusesWhatCoreWouldRefuse() {
        assertNull(normalise(""))
        assertNull(normalise("   "))
        assertNull("Below Core's five-character slug minimum", normalise("abc"))
        assertNull(normalise("-atelier"))
        assertNull(normalise("atelier-"))
        assertNull(normalise("ate lier"))
        assertNull(normalise("a".repeat(21)))
        assertNull(normalise("ada@"))
        assertNull(normalise("ada@atelier"))
        assertNull(normalise("ada@atelier..example"))
        assertNull(normalise("a@b@atelier.example"))
        assertNull(normalise("@atelier.example"))
        assertNull(normalise("ada é@atelier.example"))
        assertNull("A pasted host with a too-short first label has no slug", normalise("abc.kodera.io/rooms"))
        assertNull(normalise("atelier.bad+label/rooms"))
        assertNull(normalise("atelier.bad+label"))
        assertNull(normalise("atelier..example"))
        assertNull(normalise(".atelier.example"))
        assertNull(normalise("atelier."))
        assertNull(normalise("atelier:notaport"))
        assertNull(normalise("atelier.example:0"))
        assertNull(normalise("atelier.example:65536"))
        assertNull(normalise("atelier.-bad.example"))
        assertNull(normalise("atelier.bad-.example"))
        assertNull(normalise("atelier.${"a".repeat(64)}.example"))
        assertNull(normalise("https:atelier"))
        assertNull(normalise("https:" + "//"))
    }

    @Test
    fun communitySlugIsCanonical() {
        assertEquals("community", OrganisationEntryViewModel.COMMUNITY_SLUG)
        assertTrue(OrganisationEntryViewModel.isCanonicalSlug(OrganisationEntryViewModel.COMMUNITY_SLUG))
        assertEquals(DiscoveryQuery.Slug(OrganisationEntryViewModel.COMMUNITY_SLUG), normalise("community"))
    }

    @Test
    fun stateOffersLookupForSlugsAddressesAndEmailsAndPreviewsOnlyAResolvedSlug() {
        val ready = OrganisationEntryState(configured = true, active = true, discovery = AnonymousDiscoveryState.Editing)
        val pasted = ready.copy(organisationSlug = "Atelier.Kodera.io")
        assertEquals("The field keeps what the member typed", "Atelier.Kodera.io", pasted.organisationSlug)
        assertEquals(DiscoveryQuery.Slug("atelier"), pasted.normalizedQuery)
        assertEquals("atelier", pasted.resolvedSlugPreview)
        assertTrue(pasted.canLookup)

        assertNull("No preview when the text already is the slug", ready.copy(organisationSlug = "atelier").resolvedSlugPreview)
        assertNull("No preview once trimmed and lowercased", ready.copy(organisationSlug = " Atelier ").resolvedSlugPreview)

        val email = ready.copy(organisationSlug = "ada@atelier.example")
        assertTrue(email.canLookup)
        assertNull("An email is never previewed as a slug", email.resolvedSlugPreview)

        assertFalse(ready.copy(organisationSlug = "no").canLookup)
        assertFalse("Loading blocks a second lookup",
            ready.copy(organisationSlug = "atelier", discovery = AnonymousDiscoveryState.Loading).canLookup)
        assertFalse("An inactive screen sends nothing", ready.copy(organisationSlug = "atelier", active = false).canLookup)
        assertFalse("No discovery configuration, no lookup", ready.copy(organisationSlug = "atelier", configured = false).canLookup)
    }

    @Test
    fun communityAccessAcceptsOnlyTheCommunityOrganisation() {
        val community = organisation("community")
        val other = organisation("atelier")
        fun resolve(outcome: AnonymousDiscoveryOutcome) = OrganisationEntryViewModel.communityResolution(outcome)

        assertEquals(CommunityResolution.Verified(community),
            resolve(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(community))))
        assertEquals(CommunityResolution.Failed(R.string.discovery_no_match),
            resolve(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(other))))
        assertEquals(CommunityResolution.Verified(community),
            resolve(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Multiple(listOf(other, community)))))
        assertEquals(CommunityResolution.Failed(R.string.discovery_no_match),
            resolve(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Multiple(listOf(other, organisation("bureau"))))))
        assertEquals(CommunityResolution.Failed(R.string.discovery_no_match),
            resolve(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.NoMatch)))
        assertEquals(CommunityResolution.Failed(R.string.discovery_offline),
            resolve(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE))))
        assertEquals(CommunityResolution.Failed(R.string.discovery_unavailable),
            resolve(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.NotConfigured)))
        assertEquals(CommunityResolution.Cancelled, resolve(AnonymousDiscoveryOutcome.Cancelled))
    }

    @Test
    fun communityAccessReusesAnAlreadyFoundCommunityOrganisationOnly() {
        val community = organisation("community")
        val other = organisation("atelier")
        fun known(state: AnonymousDiscoveryState) = OrganisationEntryViewModel.communityOrganisation(state)

        assertEquals(community, known(AnonymousDiscoveryState.Selected(community)))
        assertEquals(community, known(AnonymousDiscoveryState.Choosing(listOf(other, community))))
        assertNull(known(AnonymousDiscoveryState.Selected(other)))
        assertNull(known(AnonymousDiscoveryState.Choosing(listOf(other))))
        assertNull(known(AnonymousDiscoveryState.Editing))
        assertNull(known(AnonymousDiscoveryState.Loading))
        assertNull(known(AnonymousDiscoveryState.NoMatch))
    }

    @Test
    fun quickEntryStateStartsIdle() {
        val state = OrganisationEntryState()
        assertFalse(state.quickEntryBusy)
        assertNull(state.quickEntryPrompt)
        assertNull(state.quickEntryError)
    }
}
