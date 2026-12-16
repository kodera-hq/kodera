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
    private class LookupFixture(recentStore: RecentWorkspacesStore? = null) {
        val owner = Any()
        val queries = mutableListOf<DiscoveryQuery>()
        val pending = ArrayDeque<() -> Unit>()
        var answer: ((AnonymousDiscoveryOutcome) -> Unit)? = null
        var cancels = 0
        var starts = 0
        val model = OrganisationEntryViewModel(true, { query, completion ->
            queries += query
            answer = completion
            object : DiscoveryOperation { override fun cancel() { cancels++ } }
        }, { pending.add(it) }, { true }, recentStore = recentStore)
        init { model.activate(owner) }
        fun deliver(outcome: AnonymousDiscoveryOutcome) {
            checkNotNull(answer)(outcome)
            while (pending.isNotEmpty()) pending.removeFirst()()
        }
    }

    private class RecentStorage(var payload: String? = null) : RecentWorkspacesStore.Storage {
        var writes = 0
        var clears = 0
        var wrongType = false
        var readFailure: Exception? = null
        override fun contains() = payload != null || wrongType
        override fun read(): String? {
            readFailure?.let { throw it }
            if (wrongType) throw ClassCastException()
            return payload
        }
        override fun write(payload: String) { writes++; this.payload = payload }
        override fun clear() { clears++; payload = null; wrongType = false }
    }

    @Test fun recentWorkspacesAreDeduplicatedInMruOrderAndBoundedToFive() {
        val storage = RecentStorage()
        val store = RecentWorkspacesStore(storage)
        for (index in 0..6) store.record("space$index", "Workspace $index")
        assertEquals(listOf("space6", "space5", "space4", "space3", "space2"), store.load().map { it.slug })
        val recents = store.record("space4", "Renamed")
        assertEquals(listOf("space4", "space6", "space5", "space3", "space2"), recents.map { it.slug })
        assertEquals("Renamed", recents.first().displayName)
        assertEquals(recents, RecentWorkspacesStore(storage).load())
        val writes = storage.writes
        repeat(3) { assertEquals(recents, store.load()) }
        store.record("space4", "Renamed")
        assertEquals("Clean loads and unchanged records do not write", writes, storage.writes)
        store.clear()
        assertTrue(store.load().isEmpty())
        assertNull(storage.payload)
        assertEquals(1, storage.clears)
        store.clear()
        assertEquals(1, storage.clears)
    }

    @Test fun largestRecentRecordsStillFitWithinThePayloadLimit() {
        val storage = RecentStorage()
        val store = RecentWorkspacesStore(storage)
        repeat(8) { store.record("workspace-number-00$it", "Name ".repeat(1000)) }
        assertEquals(5, store.load().size)
        assertTrue(checkNotNull(storage.payload).length <= 4096)
        assertTrue(store.load().all { it.displayName.length <= 80 })
    }

    @Test fun recentSlugsAreValidatedOnWriteAndLoadAndDirtyDataIsRepairedOnce() {
        val storage = RecentStorage()
        val store = RecentWorkspacesStore(storage)
        for (slug in listOf("abc", "Atelier", "-atelier", "atelier-", "atelier.example", "ada@atelier.example", "a".repeat(21))) {
            assertTrue(store.record(slug, "Workspace").isEmpty())
        }
        assertEquals(0, storage.writes)
        storage.payload = "v1\nAtelier\tInvalid\nspace1\t  One  \nspace1\tDuplicate\nspace2\tTwo\nspace3\tThree\nspace4\tFour\nspace5\tFive\nspace6\tSix"
        val recents = store.load()
        assertEquals((1..5).map { "space$it" }, recents.map { it.slug })
        assertEquals("One", recents.first().displayName)
        assertEquals(1, storage.writes)
        assertEquals(recents, store.load())
        assertEquals(1, storage.writes)
    }

    @Test fun recentDisplayNamesStripInvisibleControlsCollapseSpacesAndStayBounded() {
        val store = RecentWorkspacesStore(RecentStorage())
        val raw = "  At\u0000e\u202El\u200Bier\u2028\u2029  \u00a0  One  "
        assertEquals("Atelier One", store.record("atelier", raw).single().displayName)
        assertEquals("atelier", store.record("atelier", " \u0000\u202E\u200B\u2028\u2029 ").single().displayName)
        assertEquals(80, store.record("atelier", "x".repeat(200)).single().displayName.length)
        val supplementary = RecentWorkspacesStore.sanitizeDisplayName("x".repeat(79) + "\uD83C\uDF3F", "atelier")
        assertEquals("x".repeat(79), supplementary)
        val storage = RecentStorage("v1\natelier\t$raw")
        assertEquals("Atelier One", RecentWorkspacesStore(storage).load().single().displayName)
        assertEquals(1, storage.writes)
        storage.payload = "v1\natelier\t${"x".repeat(100)}"
        assertEquals(80, RecentWorkspacesStore(storage).load().single().displayName.length)
    }

    @Test fun corruptUnexpectedOrOversizedRecentPayloadsFailClosedAndClearOnlyPresentKeys() {
        val storage = RecentStorage()
        val store = RecentWorkspacesStore(storage)
        assertTrue(store.load().isEmpty())
        assertEquals(0, storage.clears)
        for (raw in listOf("", "{broken json", "[]", "v2\natelier\tName", "v1\natelier", "v1\natelier\tName\textra", "x".repeat(4097))) {
            storage.payload = raw
            val clears = storage.clears
            assertTrue(store.load().isEmpty())
            assertEquals(clears + 1, storage.clears)
            assertNull(storage.payload)
        }
        storage.wrongType = true
        assertTrue(store.load().isEmpty())
        assertFalse(storage.wrongType)
        assertEquals(0, storage.writes)
    }

    @Test fun recentDisplayNamesDropUnpairedSurrogatesAndPreserveValidPairs() {
        val storage = RecentStorage()
        val store = RecentWorkspacesStore(storage)
        val raw = "At\uD800e\uDC00lier \uD83C\uDF3F"
        val expected = "Atelier \uD83C\uDF3F"
        assertEquals(expected, store.record("atelier", raw).single().displayName)
        assertEquals("atelier", store.record("atelier", "\uD800").single().displayName)
        assertEquals("atelier", store.record("atelier", "\uDC00\uD800").single().displayName)
        storage.payload = "v1\natelier\t$raw"
        assertEquals(expected, store.load().single().displayName)
        assertEquals("v1\natelier\t$expected", storage.payload)
    }

    @Test fun recentPayloadWithNoValidRowsClearsStorageInsteadOfWritingAnEmptyHeader() {
        for (raw in listOf("v1", "v1\nAtelier\tName\nabc\tOther\natelier.example\tInvalid")) {
            val storage = RecentStorage(raw)
            val store = RecentWorkspacesStore(storage)
            assertTrue(store.load().isEmpty())
            assertNull(storage.payload)
            assertEquals(1, storage.clears)
            assertEquals(0, storage.writes)
            assertTrue(store.load().isEmpty())
            assertEquals(1, storage.clears)
        }
    }

    @Test fun recentStorageReadExceptionsFailClosedAndClearTheStoredPayload() {
        for (failure in listOf(IllegalStateException(), java.io.IOException())) {
            val storage = RecentStorage("v1\natelier\tAtelier").apply { readFailure = failure }
            val store = RecentWorkspacesStore(storage)
            assertTrue(store.load().isEmpty())
            assertNull(storage.payload)
            assertEquals(1, storage.clears)
            assertEquals(0, storage.writes)
            assertTrue(store.load().isEmpty())
            assertEquals(1, storage.clears)
        }
    }

    @Test fun recentPayloadContainsOnlyCanonicalSlugsAndSanitizedDisplayNames() {
        val storage = RecentStorage()
        val fixture = LookupFixture(RecentWorkspacesStore(storage))
        fixture.model.updateSlug("ada@atelier.example")
        fixture.model.lookup()
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("atelier").copy(
            displayName = "  Atelier\u202E  ", realm = "private-realm", issuer = "https:" + "//identity.example/realm",
            openidConfigurationUrl = "https:" + "//identity.example/openid?token=private-token",
        ))))
        assertEquals("v1\natelier\tAtelier", storage.payload)
        assertEquals(listOf(RecentWorkspace("atelier", "Atelier")), fixture.model.state.recentWorkspaces)
        assertTrue(checkNotNull(storage.payload).length <= 4096)
        fixture.model.clearRecentWorkspaces()
        assertTrue(fixture.model.state.recentWorkspaces.isEmpty())
        assertNull(storage.payload)
    }

    @Test fun deactivationKeepsSelectedAndChoosingAcrossBrowserStopsButClearAndEditingReset() {
        val fixture = LookupFixture()
        fixture.model.updateSlug("atelier")
        fixture.model.lookup()
        val selected = AnonymousDiscoveryState.Selected(organisation("atelier"))
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(selected.metadata)))
        fixture.model.deactivate(Any())
        assertTrue(fixture.model.state.active)
        fixture.model.deactivate(fixture.owner)
        assertFalse(fixture.model.state.active)
        assertEquals(selected, fixture.model.state.discovery)
        fixture.model.activate(fixture.owner)
        assertEquals(selected, fixture.model.state.discovery)
        fixture.model.cancelLookup()
        assertEquals("Leaving an idle form must not discard a verified selection", selected, fixture.model.state.discovery)
        fixture.model.updateSlug("another")
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        fixture.model.lookup()
        val choices = listOf(organisation("atelier"), organisation("another"))
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Multiple(choices)))
        fixture.model.deactivate(fixture.owner)
        assertEquals(AnonymousDiscoveryState.Choosing(choices), fixture.model.state.discovery)
        fixture.model.activate(fixture.owner)
        fixture.model.select("org-atelier")
        assertEquals(selected, fixture.model.state.discovery)
        fixture.model.clear()
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        assertEquals("", fixture.model.state.organisationSlug)
    }

    @Test fun deactivationCancelsLoadingAndFencesLateResultsEvenAfterReactivation() {
        val storage = RecentStorage()
        val fixture = LookupFixture(RecentWorkspacesStore(storage))
        fixture.model.updateSlug("atelier")
        fixture.model.lookup()
        fixture.model.deactivate(fixture.owner)
        assertEquals(1, fixture.cancels)
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        fixture.model.activate(fixture.owner)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("atelier"))))
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        assertTrue(fixture.model.state.recentWorkspaces.isEmpty())
        assertNull(storage.payload)
        fixture.model.startCommunityAccess { _, _ -> error("Obsolete Community lookup") }
        fixture.model.deactivate(fixture.owner)
        assertEquals(2, fixture.cancels)
        assertFalse(fixture.model.state.quickEntryBusy)
        fixture.model.activate(fixture.owner)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("community"))))
    }

    @Test fun invalidNonemptySubmissionShowsRulesOnlyAfterAttemptAndEditingClearsThem() {
        val fixture = LookupFixture()
        fixture.model.startCommunityAccess { _, _ -> error("Unexpected Community lookup") }
        fixture.deliver(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE)))
        fixture.model.updateSlug("ab")
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        fixture.model.lookup { fixture.starts++ }
        assertEquals(1, fixture.starts)
        assertNull(fixture.model.state.quickEntryError)
        assertEquals(AnonymousDiscoveryState.Unavailable(DiscoveryFailure.InvalidInput), fixture.model.state.discovery)
        assertEquals(1, fixture.queries.size)
        fixture.model.updateSlug("a b")
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
        fixture.model.deactivate(fixture.owner)
        fixture.model.lookup { error("Inactive input must not submit") }
        fixture.model.activate(fixture.owner)
        fixture.model.updateSlug("  ")
        fixture.model.lookup { error("Blank input must not submit") }
        assertEquals(AnonymousDiscoveryState.Editing, fixture.model.state.discovery)
    }

    @Test fun recentsAreRecordedOnlyAfterVerifiedSelectionAndRecentRowsRediscover() {
        val storage = RecentStorage()
        val fixture = LookupFixture(RecentWorkspacesStore(storage))
        fixture.model.updateSlug("atelier")
        assertNull(storage.payload)
        fixture.model.lookup()
        fixture.deliver(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.InvalidInput))
        assertNull(storage.payload)
        fixture.model.lookup()
        fixture.model.cancelLookup()
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("atelier"))))
        assertNull(storage.payload)
        fixture.model.lookup()
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Multiple(listOf(organisation("atelier"), organisation("bureau")))))
        assertNull(storage.payload)
        fixture.model.select("org-bureau")
        assertEquals(listOf(RecentWorkspace("bureau", "Bureau")), fixture.model.state.recentWorkspaces)
        fixture.model.selectRecentWorkspace(RecentWorkspace("bureau", "Stale cached name")) { fixture.starts++ }
        assertEquals(DiscoveryQuery.Slug("bureau"), fixture.queries.last())
        assertEquals(1, fixture.starts)
        assertEquals(AnonymousDiscoveryState.Loading, fixture.model.state.discovery)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("bureau").copy(displayName = "Fresh name"))))
        assertEquals("Fresh name", fixture.model.state.recentWorkspaces.single().displayName)
        fixture.model.selectRecentWorkspace(RecentWorkspace("bureau", "Cached"))
        assertEquals(AnonymousDiscoveryState.Loading, fixture.model.state.discovery)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.NoMatch))
        assertEquals(AnonymousDiscoveryState.NoMatch, fixture.model.state.discovery)
        assertEquals("Fresh name", fixture.model.state.recentWorkspaces.single().displayName)
    }

    @Test fun recentSelectionCannotMutateInputOrCancelAnExistingLookupWhileLoading() {
        val fixture = LookupFixture()
        fixture.model.updateSlug("atelier")
        fixture.model.lookup()
        val before = fixture.model.state
        fixture.model.selectRecentWorkspace(RecentWorkspace("bureau", "Bureau")) { fixture.starts++ }
        assertEquals(before, fixture.model.state)
        assertEquals(0, fixture.cancels)
        assertEquals(0, fixture.starts)
        assertEquals(listOf(DiscoveryQuery.Slug("atelier")), fixture.queries)
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("atelier"))))
        assertEquals(AnonymousDiscoveryState.Selected(organisation("atelier")), fixture.model.state.discovery)
    }

    @Test fun inactiveOrUnconfiguredRecentSelectionPreservesTheExistingEntryState() {
        val fixture = LookupFixture()
        fixture.model.updateSlug("atelier")
        fixture.model.lookup()
        fixture.deliver(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(organisation("atelier"))))
        fixture.model.deactivate(fixture.owner)
        val inactive = fixture.model.state
        fixture.model.selectRecentWorkspace(RecentWorkspace("bureau", "Bureau")) { error("Inactive lookup") }
        assertEquals(inactive, fixture.model.state)
        assertEquals(1, fixture.queries.size)
        val unconfigured = OrganisationEntryViewModel(false, null, { it() }, { true }).apply {
            activate(Any())
            updateSlug("atelier")
        }
        val before = unconfigured.state
        unconfigured.selectRecentWorkspace(RecentWorkspace("bureau", "Bureau")) { error("Unconfigured lookup") }
        assertEquals(before, unconfigured.state)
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
