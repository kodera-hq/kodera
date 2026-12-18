package io.kodera.android.client

import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.LoopbackPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OidcSessionStoreTests {
    private val issuerOrigin = "https://id.kodera.test"
    private val issuerCommunity = "$issuerOrigin/realms/community"
    private val issuerBeta = "$issuerOrigin/realms/beta-sa"
    private val config = SignInConfiguration("kodera-android", setOf(issuerOrigin), LoopbackPolicy.REFUSE)

    private class FakeBackend : AuthorizationBackend {
        val revoked = mutableListOf<String>()
        var nextCancel = false
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant {
            if (nextCancel) throw BackendException(BackendFailure.CANCELLED)
            return StoredGrant(issuer.issuer, "grant-for-${issuer.realm}")
        }
        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken =
            FreshToken("access-${grant.state}", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
            revoked += grant.issuer
        }
        override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
    }

    @Test fun canonicalizeIssuerNormalizesAndRejectsHostileInputs() {
        assertEquals(
            "https://id.kodera.test/realms/community",
            OidcIssuerKey.canonicalize("  HTTPS://ID.KODERA.TEST:443/realms/community/  "),
        )
        assertEquals(
            "https://id.kodera.test:8443/realms/beta-sa",
            OidcIssuerKey.canonicalize("https://id.kodera.test:8443/realms/beta-sa/"),
        )
        assertEquals(
            "http://localhost:8080/realms/dev-org",
            OidcIssuerKey.canonicalize("http://LOCALHOST:8080/realms/dev-org/", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        assertEquals(
            "http://localhost:80/realms/dev-org",
            OidcIssuerKey.canonicalize("http://localhost:80/realms/dev-org", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        // Canonicalized loopback :80 issuer MUST be admitted by IssuerAdmission cleanly (P2-04).
        val loopbackConfig = SignInConfiguration(
            "kodera-android",
            setOf("http://localhost:80", "http://127.0.0.1:80"),
            LoopbackPolicy.ADMIT_FOR_DEVELOPMENT,
        )
        assertEquals(
            "dev-org",
            loopbackConfig.admit(
                OidcIssuerKey.canonicalize("http://LOCALHOST:80/realms/dev-org/", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT)
            ).realm,
        )
        assertEquals(
            "dev-org",
            loopbackConfig.admit(
                OidcIssuerKey.canonicalize("http://127.0.0.1/realms/dev-org", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT)
            ).realm,
        )
        for (bad in listOf(
            "",
            "   ",
            "http://localhost:8080/realms/dev-org", // refused under default LoopbackPolicy.REFUSE
            "http://id.kodera.test/realms/community", // non-loopback http always refused
            "ftp://id.kodera.test/realms/community",
            "https://user@id.kodera.test/realms/community",
            "https://id.kodera.test/realms/community?foo=1",
            "https://id.kodera.test/realms/community#frag",
            "https://id.kodera.test/realms/../other",
            "https://id.kodera.test/realms//community",
            "https://id.kodera.test/realms/%2e%2e",
            "https://id.kodera.test\\realms/community",
            "https://id.kodera.test:/realms/community", // empty port rejected
            "https://id.kodera.test:0443/realms/community", // leading-zero port rejected
            "https://id.kodera.test/realms/", // trailing empty realm rejected
            "https://id.kodera.test/realms/community/extra/segment", // extra path segment rejected
            "https://id.kodera.test/other/community", // non-/realms/ path rejected
            "https://id.kodera.test/realms/bad", // non-canonical slug (< 5 chars) rejected
        )) {
            try {
                OidcIssuerKey.canonicalize(bad)
                fail("Should have rejected malformed issuer: $bad")
            } catch (_: TokenStoreException) {
                // expected
            }
        }
    }

    @Test fun signingIntoDedicatedRealmPreservesSiblingIssuersWithoutReplacedWipe() {
        val store = InMemoryOidcSessionStore()
        val backend = FakeBackend()
        val service = KoderaSignInService(config, store, backend)
        val endedEvents = mutableListOf<SessionEnded>()
        service.addSessionEndedListener { endedEvents += it }

        val ownerCommunity = service.signInAccepted(issuerCommunity)
        assertEquals(issuerCommunity, ownerCommunity.session.issuer)
        assertTrue(store.hasStoredGrant(issuerCommunity))

        // Sign into dedicated realm beta: MUST NOT wipe community grant or emit REPLACED!
        val ownerBeta = service.signInAccepted(issuerBeta)
        assertEquals(issuerBeta, ownerBeta.session.issuer)
        assertTrue(ownerCommunity.isRetired)
        assertTrue(endedEvents.isEmpty())
        assertTrue(store.hasStoredGrant(issuerCommunity))
        assertTrue(store.hasStoredGrant(issuerBeta))

        // Hot-switch back to community with zero browser round-trip.
        val hotSwitched = service.switchIssuerAccepted(issuerCommunity)
        assertNotNull(hotSwitched)
        assertEquals(issuerCommunity, hotSwitched!!.session.issuer)
        assertTrue(ownerBeta.isRetired)
        assertTrue(store.hasStoredGrant(issuerBeta))
        assertEquals("access-grant-for-community", service.accessToken(false).value)

        // Cancelled sign-in to beta leaves community active and intact.
        backend.nextCancel = true
        try {
            service.signInAccepted(issuerBeta)
            fail("Expected cancellation")
        } catch (error: SignInException) {
            assertEquals(SignInFailure.CANCELLED, error.failure)
        }
        assertFalse(hotSwitched.isRetired)
        assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)
        assertTrue(store.hasStoredGrant(issuerCommunity))
        assertTrue(store.hasStoredGrant(issuerBeta))
    }

    @Test fun signOutIssuerRetiresOnlyTargetWhileSignOutAllWipesEverything() {
        val store = InMemoryOidcSessionStore()
        val backend = FakeBackend()
        val service = KoderaSignInService(config, store, backend)

        service.signInAccepted(issuerCommunity)
        service.signInAccepted(issuerBeta)
        assertEquals(setOf(issuerCommunity, issuerBeta), service.storedIssuers())

        // Scoped sign-out of beta leaves community intact.
        assertTrue(service.signOutIssuer(issuerBeta))
        assertFalse(store.hasStoredGrant(issuerBeta))
        assertTrue(store.hasStoredGrant(issuerCommunity))
        assertEquals(listOf(issuerBeta), backend.revoked)

        // Restore/hot-switch back to community works cleanly.
        val communityOwner = service.switchIssuerAccepted(issuerCommunity)
        assertNotNull(communityOwner)
        assertEquals(issuerCommunity, communityOwner!!.session.issuer)

        // Full signOutAll wipes remaining issuers and revokes.
        service.signOutAll()
        assertFalse(service.isSignedIn)
        assertTrue(service.storedIssuers().isEmpty())
        assertEquals(listOf(issuerBeta, issuerCommunity), backend.revoked)
    }

    @Test fun restoreMigratesLegacySingleStoreIdempotently() {
        val legacy = InMemoryTokenStore()
        legacy.save("""{"version":1,"issuer":"$issuerCommunity","state":"legacy-grant"}""".toByteArray())
        val multi = InMemoryOidcSessionStore(legacyStore = legacy)
        val service = KoderaSignInService(config, multi, FakeBackend())

        val restored = service.restoreAccepted()
        assertNotNull(restored)
        assertEquals(issuerCommunity, restored!!.session.issuer)
        assertNull("Legacy store wiped after migration", legacy.load())
        assertTrue(multi.hasStoredGrant(issuerCommunity))
    }

    @Test fun baseSignOutWipesAndRevokesAllStoredIssuersInMultiIssuerMode() {
        val store = InMemoryOidcSessionStore()
        val backend = FakeBackend()
        val service = KoderaSignInService(config, store, backend)

        service.signInAccepted(issuerCommunity)
        service.signInAccepted(issuerBeta)
        assertEquals(setOf(issuerCommunity, issuerBeta), service.storedIssuers())

        // Base SignInService.signOut() MUST NOT silently no-op in multi-issuer mode!
        service.signOut()
        assertFalse(service.isSignedIn)
        assertTrue(service.storedIssuers().isEmpty())
        assertEquals(setOf(issuerCommunity, issuerBeta), backend.revoked.toSet())
    }

    @Test fun concurrentRefreshRotationPersistsRotatedGrantBeforeIssuerSwitchRetiresOwner() {
        val store = InMemoryOidcSessionStore()
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val rotatedState = "grant-rotated-v2"
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
                StoredGrant(issuer.issuer, "grant-v1-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                if (grant.issuer == issuerCommunity && forceRefresh) {
                    refreshEntered.countDown()
                    assertTrue(releaseRefresh.await(5, TimeUnit.SECONDS))
                    val rotated = StoredGrant(grant.issuer, rotatedState)
                    return FreshToken("access-rotated-v2", rotated)
                }
                return FreshToken("access-${grant.state}", grant)
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        }
        val service = KoderaSignInService(config, store, backend)
        service.signInAccepted(issuerBeta)
        val ownerCommunity = service.signInAccepted(issuerCommunity)

        val refreshError = AtomicReference<Throwable?>(null)
        val switchResult = AtomicReference<AcceptedOwner?>(null)
        val tRefresh = Thread {
            try { ownerCommunity.refresh() } catch (t: Throwable) { refreshError.set(t) }
        }
        tRefresh.start()
        assertTrue("Refresh reached backend", refreshEntered.await(5, TimeUnit.SECONDS))

        // Start switching to beta while community's refresh is in flight (deterministic lock wait, zero sleep).
        val switchStarted = CountDownLatch(1)
        val tSwitch = Thread {
            switchStarted.countDown()
            switchResult.set(service.switchIssuerAccepted(issuerBeta))
        }
        tSwitch.start()
        assertTrue("Switch thread launched", switchStarted.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (tSwitch.state != Thread.State.WAITING && tSwitch.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertTrue("Switch thread parked on refresh lock", tSwitch.state == Thread.State.WAITING || tSwitch.state == Thread.State.BLOCKED)
        // Release refresh so it rotates and persists to community's slot before switch completes.
        releaseRefresh.countDown()
        tRefresh.join(5_000)
        tSwitch.join(5_000)

        assertNull("Refresh completed cleanly without losing rotation", refreshError.get())
        assertEquals(issuerBeta, switchResult.get()?.session?.issuer)
        assertTrue("Old community owner retired after switch", ownerCommunity.isRetired)
        // Verify rotated refresh token was durably persisted under community's slot!
        val savedCommunity = String(checkNotNull(store.load(issuerCommunity)), Charsets.UTF_8)
        assertTrue("Rotated grant must be persisted on community slot", savedCommunity.contains(rotatedState))
        // Switching back to community uses the rotated grant!
        val restoredCommunity = service.switchIssuerAccepted(issuerCommunity)
        assertNotNull(restoredCommunity)
        assertEquals("access-$rotatedState", service.accessToken(false).value)
    }

    @Test fun corruptLegacyFileWithValidSiblingGrantPreservesSiblingOnRestore() {
        val corruptLegacy = object : TokenStore {
            var wiped = 0
            override fun load(): ByteArray? = throw TokenStoreException("corrupt legacy", isTransient = false)
            override fun save(data: ByteArray) = Unit
            override fun wipe() { wiped++ }
        }
        val multi = InMemoryOidcSessionStore(legacyStore = corruptLegacy)
        multi.save(issuerBeta, """{"version":1,"issuer":"$issuerBeta","state":"grant-beta"}""".toByteArray())
        multi.setActiveIssuer(issuerBeta)

        val service = KoderaSignInService(config, multi, FakeBackend())
        val restored = service.restoreAccepted()
        assertNotNull("Valid sibling must be restored despite corrupt legacy file", restored)
        assertEquals(issuerBeta, restored!!.session.issuer)
        assertEquals(1, corruptLegacy.wiped)
    }

    @Test fun leftoverWipeFailureRetriesTargetedIssuerOnNextRestore() {
        val delegate = InMemoryOidcSessionStore()
        var failNextWipe = true
        val wipedIssuers = mutableListOf<String>()
        val flakyStore = object : OidcSessionStore by delegate {
            override fun wipe(issuer: String) {
                wipedIssuers += issuer
                if (failNextWipe) {
                    failNextWipe = false
                    throw TokenStoreException("transient unlink error", isTransient = true)
                }
                delegate.wipe(issuer)
            }
        }
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                throw BackendException(BackendFailure.REFUSED)
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        }
        val service = KoderaSignInService(config, flakyStore, backend)
        service.signInAccepted(issuerCommunity)
        val ownerBeta = service.signInAccepted(issuerBeta)

        // Refresh refusal triggers wipeLocal -> wipe(issuerBeta) fails once -> sets leftover + leftoverIssuer.
        try {
            ownerBeta.refresh()
            fail("Expected refused refresh")
        } catch (_: AccessTokenException) { }
        assertTrue("Beta grant still present after failed wipe", delegate.hasStoredGrant(issuerBeta))

        // Next restore retries wiping ONLY leftoverIssuer (beta), without wiping sibling community!
        assertNull("Restore clears leftover and returns null on retry pass", service.restoreAccepted())
        assertEquals(listOf(issuerBeta, issuerBeta), wipedIssuers)
        assertFalse("Beta leftover wiped on retry", delegate.hasStoredGrant(issuerBeta))
        assertTrue("Sibling community grant preserved", delegate.hasStoredGrant(issuerCommunity))
    }

    @Test fun lateAdditionalSignInAuthorizationAfterGlobalSignOutFailsClosedWithoutResurrection() {
        val store = InMemoryOidcSessionStore()
        val authEntered = CountDownLatch(1)
        val releaseAuth = CountDownLatch(1)
        val backend = object : AuthorizationBackend {
            val revoked = mutableListOf<String>()
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant {
                if (issuer.issuer == issuerBeta) {
                    authEntered.countDown()
                    assertTrue(releaseAuth.await(5, TimeUnit.SECONDS))
                }
                return StoredGrant(issuer.issuer, "grant-${issuer.realm}")
            }
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
                revoked += grant.issuer
            }
        }
        val service = KoderaSignInService(config, store, backend)
        service.signInAccepted(issuerCommunity)

        val authFailure = AtomicReference<SignInFailure?>(null)
        val authResult = AtomicReference<AcceptedOwner?>(null)
        val tAuth = Thread {
            try {
                authResult.set(service.signInAccepted(issuerBeta))
            } catch (error: SignInException) {
                authFailure.set(error.failure)
            }
        }
        tAuth.start()
        assertTrue("Additional sign-in reached backend", authEntered.await(5, TimeUnit.SECONDS))

        // Global sign-out runs while additional sign-in is blocked in browser/backend.
        assertTrue(service.signOutAllStrict())
        assertFalse(service.isSignedIn)
        assertTrue(service.storedIssuers().isEmpty())

        // Now let the late authorization return a valid grant -> MUST be rejected without persisting!
        releaseAuth.countDown()
        tAuth.join(5_000)

        assertNull("Late authorization must not return an accepted owner", authResult.get())
        assertEquals(SignInFailure.CANCELLED, authFailure.get())
        assertFalse("Session must not resurrect", service.isSignedIn)
        assertFalse("Late grant must not be persisted", store.hasStoredGrant(issuerBeta))
        assertTrue(service.storedIssuers().isEmpty())
    }

    @Test fun expectedGlobalRetirementGenerationRejectsSignInBeforeBackendOpens() {
        val store = InMemoryOidcSessionStore()
        var authorizeCalls = 0
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant {
                authorizeCalls++
                return StoredGrant(issuer.issuer, "grant-${issuer.realm}")
            }
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        }
        val service = KoderaSignInService(config, store, backend)
        service.signInAccepted(issuerCommunity)
        val capturedBeforeSignOut = service.currentGlobalRetirementGeneration()

        // Lock-free beginGlobalSignOut advances generation before the queued worker enters signInAccepted.
        service.beginGlobalSignOut()
        try {
            service.signInAccepted(issuerBeta, null, SignInAttempt(), capturedBeforeSignOut)
            fail("Expected CANCELLED when global retirement generation advanced before signInAccepted")
        } catch (error: SignInException) {
            assertEquals(SignInFailure.CANCELLED, error.failure)
        }
        assertEquals("Backend authorize must never open after global sign-out", 1, authorizeCalls)
        assertFalse(store.hasStoredGrant(issuerBeta))
    }

    @Test fun pendingRetireIssuerStaysIneligibleAcrossSiblingActivationUntilWipeSucceeds() {
        val delegate = InMemoryOidcSessionStore()
        var failBetaWipe = true
        val flakyStore = object : OidcSessionStore by delegate {
            override fun wipe(issuer: String) {
                if (failBetaWipe && issuer == issuerBeta) {
                    throw TokenStoreException("transient wipe failure on beta", isTransient = true)
                }
                delegate.wipe(issuer)
            }
        }
        val service = KoderaSignInService(config, flakyStore, FakeBackend())
        service.signInAccepted(issuerCommunity)
        service.signInAccepted(issuerBeta)

        // Sign out of beta fails wipe -> beta enters pendingRetireIssuers.
        assertFalse(service.signOutIssuer(issuerBeta))
        assertFalse("Beta is ineligible in hasStoredGrant while pending retirement", service.hasStoredGrant(issuerBeta))
        assertFalse("Beta is excluded from storedIssuers while pending retirement", issuerBeta in service.storedIssuers())

        // Activating healthy sibling community MUST NOT clear beta from pendingRetireIssuers!
        val activeCommunity = service.switchIssuerAccepted(issuerCommunity)
        assertNotNull(activeCommunity)
        assertEquals(issuerCommunity, activeCommunity!!.session.issuer)

        // Attempting to switch back to beta while its wipe still fails MUST return null!
        assertNull("Beta stays strictly ineligible after sibling activation", service.switchIssuerAccepted(issuerBeta))
        assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)

        // Once wipe recovers, next switch/restore retries and finishes wiping beta cleanly while keeping community!
        failBetaWipe = false
        assertNull("Beta is wiped on retry and no longer has a grant", service.switchIssuerAccepted(issuerBeta))
        assertFalse("Beta grant removed from backing store on retry", delegate.hasStoredGrant(issuerBeta))
        assertTrue("Sibling community grant remains intact", delegate.hasStoredGrant(issuerCommunity))
    }

    @Test fun globalSignOutDuringPausedStorageOpsRollsBackAndFencesAllThreeInterleavings() {
        // (a) beginGlobalSignOut during paused pendingRetireIssuers wipe inside signInAccepted
        run {
            val delegate = InMemoryOidcSessionStore()
            var failFirstBetaWipe = true
            val wipeEntered = CountDownLatch(1)
            val releaseWipe = CountDownLatch(1)
            var pauseNextWipe = false
            val gatedStore = object : OidcSessionStore by delegate {
                override fun wipe(issuer: String) {
                    if (failFirstBetaWipe && issuer == issuerBeta) {
                        failFirstBetaWipe = false
                        throw TokenStoreException("transient wipe failure", isTransient = true)
                    }
                    if (pauseNextWipe && issuer == issuerBeta) {
                        pauseNextWipe = false
                        wipeEntered.countDown()
                        assertTrue(releaseWipe.await(5, TimeUnit.SECONDS))
                    }
                    delegate.wipe(issuer)
                }
            }
            val service = KoderaSignInService(config, gatedStore, FakeBackend())
            service.signInAccepted(issuerCommunity)
            service.signInAccepted(issuerBeta)
            assertFalse(service.signOutIssuer(issuerBeta)) // beta is now in pendingRetireIssuers
            pauseNextWipe = true
            val failure = AtomicReference<SignInFailure?>(null)
            val tSignIn = Thread {
                try {
                    service.signInAccepted(issuerBeta)
                } catch (error: SignInException) {
                    failure.set(error.failure)
                }
            }
            tSignIn.start()
            assertTrue(wipeEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseWipe.countDown()
            tSignIn.join(5_000)
            assertEquals(SignInFailure.CANCELLED, failure.get())
            assertFalse("Beta must not be saved when global sign-out raced pending wipe", delegate.hasStoredGrant(issuerBeta))
        }

        // (b) beginGlobalSignOut during paused saveAndActivate of B inside signInAccepted
        run {
            val delegate = InMemoryOidcSessionStore()
            val saveEntered = CountDownLatch(1)
            val releaseSave = CountDownLatch(1)
            var pauseBetaSave = false
            val gatedStore = object : OidcSessionStore by delegate {
                override fun saveAndActivate(issuer: String, data: ByteArray) {
                    delegate.saveAndActivate(issuer, data)
                    if (pauseBetaSave && issuer == issuerBeta) {
                        pauseBetaSave = false
                        saveEntered.countDown()
                        assertTrue(releaseSave.await(5, TimeUnit.SECONDS))
                    }
                }
            }
            val service = KoderaSignInService(config, gatedStore, FakeBackend())
            service.signInAccepted(issuerCommunity)
            pauseBetaSave = true
            val failure = AtomicReference<SignInFailure?>(null)
            val tSignIn = Thread {
                try {
                    service.signInAccepted(issuerBeta)
                } catch (error: SignInException) {
                    failure.set(error.failure)
                }
            }
            tSignIn.start()
            assertTrue(saveEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseSave.countDown()
            tSignIn.join(5_000)
            assertEquals(SignInFailure.CANCELLED, failure.get())
            assertFalse("Just-written B grant must be rolled back on racing global sign-out", delegate.hasStoredGrant(issuerBeta))
            assertNull("Retired B must never become active owner", service.captureAcceptedOwner()?.takeIf { it.session.issuer == issuerBeta })
        }

        // (c) beginGlobalSignOut during paused rotated grant persistence inside refreshLocked
        run {
            val delegate = InMemoryOidcSessionStore()
            val saveEntered = CountDownLatch(1)
            val releaseSave = CountDownLatch(1)
            var pauseRotatedSave = false
            val gatedStore = object : OidcSessionStore by delegate {
                override fun save(issuer: String, data: ByteArray) {
                    delegate.save(issuer, data)
                    if (pauseRotatedSave && issuer == issuerCommunity) {
                        pauseRotatedSave = false
                        saveEntered.countDown()
                        assertTrue(releaseSave.await(5, TimeUnit.SECONDS))
                    }
                }
            }
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "v1")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) =
                    FreshToken("tok-v2", StoredGrant(grant.issuer, "v2"))
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            }
            val service = KoderaSignInService(config, gatedStore, backend)
            val owner = service.signInAccepted(issuerCommunity)
            pauseRotatedSave = true
            val failure = AtomicReference<AccessTokenFailure?>(null)
            val tRefresh = Thread {
                try {
                    owner.refresh()
                } catch (error: AccessTokenException) {
                    failure.set(error.failure)
                }
            }
            tRefresh.start()
            assertTrue(saveEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseSave.countDown()
            tRefresh.join(5_000)
            assertEquals(AccessTokenFailure.SIGNED_OUT, failure.get())
            assertFalse("Rotated grant must be rolled back on racing global sign-out", delegate.hasStoredGrant(issuerCommunity))
        }
    }

    @Test fun saveAndActivateFailureRollsBackSameIssuerAndBrandNewIssuer() {
        val delegate = InMemoryOidcSessionStore()
        var failDirectorySave = false
        val store = object : OidcSessionStore by delegate {
            override fun saveAndActivate(issuer: String, data: ByteArray) {
                val prior = delegate.load(issuer)
                delegate.save(issuer, data)
                if (failDirectorySave) {
                    if (prior != null) delegate.save(issuer, prior) else delegate.wipe(issuer)
                    throw TokenStoreException("directory write failed", isTransient = true)
                }
                delegate.setActiveIssuer(issuer)
            }
        }
        var authCounter = 0
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "id-${++authCounter}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok-${grant.state}", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        }
        val service = KoderaSignInService(config, store, backend)
        val firstOwner = service.signInAccepted(issuerCommunity)
        val originalBytes = checkNotNull(delegate.load(issuerCommunity))

        // (a) Same-issuer replacement fails during active-pointer publish -> Identity 1 grant MUST remain intact!
        failDirectorySave = true
        try {
            service.signInAccepted(issuerCommunity)
            fail("Expected STORAGE failure")
        } catch (error: SignInException) {
            assertEquals(SignInFailure.STORAGE, error.failure)
        }
        org.junit.Assert.assertArrayEquals("Identity 1 bytes preserved on failed same-issuer replacement", originalBytes, delegate.load(issuerCommunity))
        assertEquals(firstOwner, service.captureAcceptedOwner())

        // (b) Additional sign-in to brand-new issuer B fails during active-pointer publish -> B must NOT be left eligible!
        try {
            service.signInAccepted(issuerBeta)
            fail("Expected STORAGE failure")
        } catch (error: SignInException) {
            assertEquals(SignInFailure.STORAGE, error.failure)
        }
        assertFalse("Brand-new issuer B rolled back on saveAndActivate failure", delegate.hasStoredGrant(issuerBeta))
        assertNull("Brand-new issuer B ineligible for switch", service.switchIssuerAccepted(issuerBeta))
        assertEquals(firstOwner, service.captureAcceptedOwner())
    }

    @Test fun globalSignOutDuringAuthenticatedSubjectPublicationFencesSignInRefreshAndSwitch() {
        // (a) beginGlobalSignOut during paused authenticatedSubject() in signInAccepted
        run {
            val store = InMemoryOidcSessionStore()
            val subEntered = CountDownLatch(1)
            val releaseSub = CountDownLatch(1)
            var pauseNextSub = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String {
                    if (pauseNextSub && grant.issuer == issuerBeta) {
                        pauseNextSub = false
                        subEntered.countDown()
                        assertTrue(releaseSub.await(5, TimeUnit.SECONDS))
                    }
                    return "sub-${grant.state}"
                }
            }
            val service = KoderaSignInService(config, store, backend)
            service.signInAccepted(issuerCommunity)
            pauseNextSub = true
            val failure = AtomicReference<SignInFailure?>(null)
            val t = Thread {
                try {
                    service.signInAccepted(issuerBeta)
                } catch (error: SignInException) {
                    failure.set(error.failure)
                }
            }
            t.start()
            assertTrue(subEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseSub.countDown()
            t.join(5_000)
            assertEquals(SignInFailure.CANCELLED, failure.get())
            assertFalse("Beta grant must never persist after global sign-out raced authenticatedSubject", store.hasStoredGrant(issuerBeta))
            assertNull("No live acceptedOwner may be published after global sign-out", service.captureAcceptedOwner()?.takeUnless { it.isRetired })
        }

        // (b) beginGlobalSignOut during paused authenticatedSubject() in refresh()
        run {
            val store = InMemoryOidcSessionStore()
            val subEntered = CountDownLatch(1)
            val releaseSub = CountDownLatch(1)
            var pauseNextSub = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "v1")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) =
                    FreshToken("tok-v2", StoredGrant(grant.issuer, "v2"))
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String {
                    if (pauseNextSub && grant.state == "v2") {
                        pauseNextSub = false
                        subEntered.countDown()
                        assertTrue(releaseSub.await(5, TimeUnit.SECONDS))
                    }
                    return "sub-${grant.state}"
                }
            }
            val service = KoderaSignInService(config, store, backend)
            val owner = service.signInAccepted(issuerCommunity)
            val v1Bytes = checkNotNull(store.load(issuerCommunity))
            pauseNextSub = true
            val failure = AtomicReference<AccessTokenFailure?>(null)
            val t = Thread {
                try {
                    owner.refresh()
                } catch (error: AccessTokenException) {
                    failure.set(error.failure)
                }
            }
            t.start()
            assertTrue(subEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseSub.countDown()
            t.join(5_000)
            assertEquals(AccessTokenFailure.SIGNED_OUT, failure.get())
            org.junit.Assert.assertArrayEquals("Rotated v2 must not overwrite v1 after global sign-out", v1Bytes, store.load(issuerCommunity))
        }

        // (c) beginGlobalSignOut during paused authenticatedSubject() in switchIssuerAccepted()
        run {
            val store = InMemoryOidcSessionStore()
            val subEntered = CountDownLatch(1)
            val releaseSub = CountDownLatch(1)
            var pauseNextSub = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String {
                    if (pauseNextSub && grant.issuer == issuerBeta) {
                        pauseNextSub = false
                        subEntered.countDown()
                        assertTrue(releaseSub.await(5, TimeUnit.SECONDS))
                    }
                    return "sub-${grant.state}"
                }
            }
            val service = KoderaSignInService(config, store, backend)
            service.signInAccepted(issuerBeta)
            service.signInAccepted(issuerCommunity)
            pauseNextSub = true
            val switchedRef = AtomicReference<AcceptedOwner?>(null)
            val t = Thread {
                switchedRef.set(service.switchIssuerAccepted(issuerBeta))
            }
            t.start()
            assertTrue(subEntered.await(5, TimeUnit.SECONDS))
            service.beginGlobalSignOut()
            releaseSub.countDown()
            t.join(5_000)
            assertNull("Switch must return null after global sign-out raced authenticatedSubject", switchedRef.get())
            assertNull("No live acceptedOwner after global sign-out", service.captureAcceptedOwner()?.takeUnless { it.isRetired })
            assertEquals("Active pointer must remain on original issuer", issuerCommunity, store.activeIssuer())
        }
    }

    @Test fun unconfirmedRollbackFencesIssuerAndSetActiveIssuerClearsStaleActiveOrg() {
        val delegate = InMemoryOidcSessionStore()
        val store = object : OidcSessionStore by delegate {
            override fun saveAndActivate(issuer: String, data: ByteArray) {
                if (issuer == issuerBeta) {
                    delegate.save(issuer, data)
                    throw TokenStoreException("rollback failed", isTransient = true, rollbackUnconfirmed = true)
                }
                delegate.saveAndActivate(issuer, data)
            }
        }
        val service = KoderaSignInService(config, store, FakeBackend())
        service.signInAccepted(issuerCommunity)
        delegate.saveKnownSpaces(
            delegate.loadKnownSpaces().copy(
                activeIssuer = issuerCommunity,
                activeOrganisationId = "11111111-1111-4111-8111-111111111111",
            )
        )
        // Switching activeIssuer via setActiveIssuer MUST clear activeOrganisationId!
        delegate.setActiveIssuer(issuerBeta)
        assertNull("setActiveIssuer to another issuer clears activeOrganisationId", delegate.loadKnownSpaces().activeOrganisationId)

        // Unconfirmed rollback on beta MUST fence beta in pendingRetireIssuers (ineligible for switch/restore)!
        try {
            service.signInAccepted(issuerBeta)
            fail("Expected STORAGE failure")
        } catch (error: SignInException) {
            assertEquals(SignInFailure.STORAGE, error.failure)
        }
        assertFalse("Unconfirmed rollback fences beta in hasStoredGrant", service.hasStoredGrant(issuerBeta))
        assertNull("Unconfirmed rollback fences beta in switchIssuerAccepted", service.switchIssuerAccepted(issuerBeta))
    }

    @Test fun switchIssuerResolvesSubjectOffLockRestoresPreviousActivePointerAndPreservesExemptedRetiringOwner() {
        // (a) Concurrent hasStoredGrant() must NOT block while authenticatedSubject() is suspended during switch!
        run {
            val store = InMemoryOidcSessionStore()
            val subEntered = CountDownLatch(1)
            val releaseSub = CountDownLatch(1)
            var pauseBetaSub = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String {
                    if (pauseBetaSub && grant.issuer == issuerBeta) {
                        pauseBetaSub = false
                        subEntered.countDown()
                        assertTrue(releaseSub.await(5, TimeUnit.SECONDS))
                    }
                    return "sub-${grant.state}"
                }
            }
            val service = KoderaSignInService(config, store, backend)
            service.signInAccepted(issuerBeta)
            service.signInAccepted(issuerCommunity)
            pauseBetaSub = true
            val switchedRef = AtomicReference<AcceptedOwner?>(null)
            val tSwitch = Thread { switchedRef.set(service.switchIssuerAccepted(issuerBeta)) }
            tSwitch.start()
            assertTrue(subEntered.await(5, TimeUnit.SECONDS))
            // While switch is suspended inside authenticatedSubject(), hasStoredGrant() acquires lock and must NOT block!
            val readerDone = CountDownLatch(1)
            val hasGrant = AtomicReference<Boolean?>(null)
            val tReader = Thread {
                hasGrant.set(service.hasStoredGrant(issuerCommunity))
                readerDone.countDown()
            }
            tReader.start()
            assertTrue("hasStoredGrant must not block on authenticatedSubject()", readerDone.await(2, TimeUnit.SECONDS))
            assertEquals(true, hasGrant.get())
            releaseSub.countDown()
            tSwitch.join(5_000)
            tReader.join(5_000)
            assertEquals(issuerBeta, switchedRef.get()?.session?.issuer)
        }

        // (b) Rejected post-persist shouldCommit() restores BOTH previous activeIssuer AND activeOrganisationId!
        run {
            val store = InMemoryOidcSessionStore()
            val service = KoderaSignInService(config, store, FakeBackend())
            service.signInAccepted(issuerBeta)
            val originalOwner = service.signInAccepted(issuerCommunity)
            val orgId = "11111111-1111-4111-8111-111111111111"
            store.saveKnownSpaces(store.loadKnownSpaces().copy(activeIssuer = issuerCommunity, activeOrganisationId = orgId))
            // First 3 shouldCommit checks pass (Phase 1, Phase 3 entry, Phase 3 pre-setActiveIssuer);
            // 4th check (post-setActiveIssuer) returns false -> must restore complete previous active pointer!
            var calls = 0
            val rejected = service.switchIssuerAccepted(issuerBeta) {
                calls++
                calls < 4
            }
            assertNull("Rejected post-persist switch must return null", rejected)
            assertEquals("Previous activeIssuer restored", issuerCommunity, store.loadKnownSpaces().activeIssuer)
            assertEquals("Previous activeOrganisationId restored", orgId, store.loadKnownSpaces().activeOrganisationId)
            assertEquals("Original owner remains active and unretired", originalOwner, service.captureAcceptedOwner())
            assertFalse(originalOwner.isRetired)
        }

        // (c) beginGlobalSignOut(originalOwner) racing post-setActiveIssuer preserves originalOwner unretired!
        run {
            val delegate = InMemoryOidcSessionStore()
            val originalRef = AtomicReference<AcceptedOwner?>(null)
            val serviceRef = AtomicReference<KoderaSignInService?>(null)
            var fireSignOutOnSetActive = false
            val store = object : OidcSessionStore by delegate {
                override fun setActiveIssuer(issuer: String?) {
                    delegate.setActiveIssuer(issuer)
                    if (fireSignOutOnSetActive && issuer == issuerBeta) {
                        fireSignOutOnSetActive = false
                        serviceRef.get()?.beginGlobalSignOut(originalRef.get())
                    }
                }
            }
            val service = KoderaSignInService(config, store, FakeBackend())
            serviceRef.set(service)
            service.signInAccepted(issuerBeta)
            val originalOwner = service.signInAccepted(issuerCommunity)
            originalRef.set(originalOwner)
            val orgId = "22222222-2222-4222-8222-222222222222"
            delegate.saveKnownSpaces(delegate.loadKnownSpaces().copy(activeIssuer = issuerCommunity, activeOrganisationId = orgId))

            fireSignOutOnSetActive = true
            assertNull(service.switchIssuerAccepted(issuerBeta))
            assertFalse("Exempted retiringOwner must remain unretired", originalOwner.isRetired)
            assertEquals(originalOwner, service.captureAcceptedOwner())
            assertEquals(issuerCommunity, delegate.loadKnownSpaces().activeIssuer)
            assertEquals(orgId, delegate.loadKnownSpaces().activeOrganisationId)
        }

        // (d) retryPendingRetireIssuer NEVER wipes a freshly reauthenticated live grant!
        run {
            val delegate = InMemoryOidcSessionStore()
            var failBetaWipe = true
            val store = object : OidcSessionStore by delegate {
                override fun wipe(issuer: String) {
                    if (failBetaWipe && issuer == issuerBeta) {
                        throw TokenStoreException("transient", isTransient = true)
                    }
                    delegate.wipe(issuer)
                }
            }
            val service = KoderaSignInService(config, store, FakeBackend())
            service.signInAccepted(issuerCommunity)
            service.signInAccepted(issuerBeta)
            assertFalse(service.signOutIssuer(issuerBeta))
            assertFalse(service.retryPendingRetireIssuer(issuerBeta))

            // Storage recovers -> fresh sign-in reauthenticates Beta!
            failBetaWipe = false
            val freshBeta = service.signInAccepted(issuerBeta)
            assertTrue("retryPendingRetireIssuer is a safe no-op after fresh reauth", service.retryPendingRetireIssuer(issuerBeta))
            assertEquals("Freshly reauthenticated Beta stays active", freshBeta, service.captureAcceptedOwner())
            assertFalse(freshBeta.isRetired)
            assertTrue("Fresh Beta grant stays stored", delegate.hasStoredGrant(issuerBeta))
        }
    }

    @Test fun switchIssuerAbortsOnTransientDirectoryReadFencesPostRenameAndRejectsStaleOwnerAfterThirdSignIn() {
        // (a) R7-02 + R8-04: One-shot transient directory read failure during Phase 3 snapshot aborts
        //     with ZERO mutating store operations (including pending-retire wipes!).
        run {
            val issuerGamma = "$issuerOrigin/realms/gamma-sa"
            val delegate = InMemoryOidcSessionStore()
            var failNextCheckedLoad = false
            var failGammaWipe = false
            val mutations = mutableListOf<String>()
            var recordMutations = false
            val store = object : OidcSessionStore by delegate {
                override fun loadKnownSpacesChecked(): KnownSpaceDirectoryLoad {
                    if (failNextCheckedLoad) {
                        failNextCheckedLoad = false
                        return KnownSpaceDirectoryLoad.TransientFailure(TokenStoreException("keystore busy", isTransient = true))
                    }
                    return delegate.loadKnownSpacesChecked()
                }
                override fun save(issuer: String, data: ByteArray) {
                    if (recordMutations) mutations += "save:$issuer"
                    delegate.save(issuer, data)
                }
                override fun saveAndActivate(issuer: String, data: ByteArray) {
                    if (recordMutations) mutations += "saveAndActivate:$issuer"
                    delegate.saveAndActivate(issuer, data)
                }
                override fun wipe(issuer: String) {
                    if (recordMutations) mutations += "wipe:$issuer"
                    if (failGammaWipe && issuer == issuerGamma) {
                        throw TokenStoreException("transient gamma wipe", isTransient = true)
                    }
                    delegate.wipe(issuer)
                }
                override fun wipeAll() {
                    if (recordMutations) mutations += "wipeAll"
                    delegate.wipeAll()
                }
                override fun setActiveIssuer(issuer: String?) {
                    if (recordMutations) mutations += "setActiveIssuer:$issuer"
                    delegate.setActiveIssuer(issuer)
                }
                override fun restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) {
                    if (recordMutations) mutations += "restoreActivePointer:$activeIssuer"
                    delegate.restoreActivePointer(activeIssuer, activeOrganisationId)
                }
                override fun saveKnownSpaces(directory: KnownSpaceDirectory) {
                    if (recordMutations) mutations += "saveKnownSpaces"
                    delegate.saveKnownSpaces(directory)
                }
            }
            val service = KoderaSignInService(config, store, FakeBackend())
            service.signInAccepted(issuerBeta)
            service.signInAccepted(issuerGamma)
            failGammaWipe = true
            assertFalse("Seed gamma into pendingRetireIssuers", service.signOutIssuer(issuerGamma))
            failGammaWipe = false
            val commOwner = service.signInAccepted(issuerCommunity)
            val orgId = "11111111-1111-4111-8111-111111111111"
            delegate.saveKnownSpaces(delegate.loadKnownSpaces().copy(activeIssuer = issuerCommunity, activeOrganisationId = orgId))

            // Seed another pendingRetireIssuer without clearing it via signInAccepted:
            service.signInAccepted(issuerGamma)
            failGammaWipe = true
            assertFalse(service.signOutIssuer(issuerGamma))
            failGammaWipe = false
            val commOwner2 = checkNotNull(service.switchIssuerAccepted(issuerCommunity))
            // Re-seed gamma into pendingRetireIssuers while Community is active:
            service.signInAccepted(issuerGamma)
            failGammaWipe = true
            assertFalse(service.signOutIssuer(issuerGamma))
            failGammaWipe = false
            // Make sure Community is active without clearing gamma (keep failGammaWipe = true during switch back!):
            failGammaWipe = true
            val activeComm = checkNotNull(service.switchIssuerAccepted(issuerCommunity))
            failGammaWipe = false
            delegate.saveKnownSpaces(delegate.loadKnownSpaces().copy(activeIssuer = issuerCommunity, activeOrganisationId = orgId))

            mutations.clear()
            recordMutations = true
            failNextCheckedLoad = true
            var calls = 0
            assertNull(service.switchIssuerAccepted(issuerBeta) { calls++; calls < 4 })
            recordMutations = false
            assertTrue("ZERO mutating store ops (including wipe) allowed when snapshot fails transiently, saw: $mutations", mutations.isEmpty())
            assertEquals("Persistent activeIssuer stays Community", issuerCommunity, delegate.loadKnownSpaces().activeIssuer)
            assertEquals("Persistent activeOrganisationId stays intact", orgId, delegate.loadKnownSpaces().activeOrganisationId)
            assertEquals(activeComm, service.captureAcceptedOwner())
            assertNotNull(commOwner)
            assertNotNull(commOwner2)

            // Post-rename failure in setActiveIssuer (mutated disk then threw) MUST restore previous pointer!
            var failPostRenameSetActive = true
            val postRenameStore = object : OidcSessionStore by delegate {
                override fun setActiveIssuer(issuer: String?) {
                    delegate.setActiveIssuer(issuer)
                    if (failPostRenameSetActive && issuer == issuerBeta) {
                        failPostRenameSetActive = false
                        throw TokenStoreException("post-rename fsync failed", isTransient = true)
                    }
                }
            }
            val service2 = KoderaSignInService(config, postRenameStore, FakeBackend())
            service2.restoreAccepted()
            assertNull(service2.switchIssuerAccepted(issuerBeta))
            assertEquals("Post-rename setActiveIssuer failure restored activeIssuer", issuerCommunity, delegate.loadKnownSpaces().activeIssuer)
            assertEquals("Post-rename setActiveIssuer failure restored activeOrganisationId", orgId, delegate.loadKnownSpaces().activeOrganisationId)
        }

        // (b) R7-03: Suspended Community -> Beta switch resumes AFTER a 3rd-issuer Gamma sign-in ->
        // rejected cleanly WITHOUT retiring the live Gamma owner!
        run {
            val issuerGamma = "$issuerOrigin/realms/gamma-sa"
            val store = InMemoryOidcSessionStore()
            val subEntered = CountDownLatch(1)
            val releaseSub = CountDownLatch(1)
            var pauseBetaSub = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String {
                    if (pauseBetaSub && grant.issuer == issuerBeta) {
                        pauseBetaSub = false
                        subEntered.countDown()
                        assertTrue(releaseSub.await(5, TimeUnit.SECONDS))
                    }
                    return "sub-${grant.state}"
                }
            }
            val service = KoderaSignInService(config, store, backend)
            service.signInAccepted(issuerBeta)
            service.signInAccepted(issuerCommunity)
            pauseBetaSub = true
            val staleSwitchRef = AtomicReference<AcceptedOwner?>(null)
            val tSwitch = Thread { staleSwitchRef.set(service.switchIssuerAccepted(issuerBeta)) }
            tSwitch.start()
            assertTrue(subEntered.await(5, TimeUnit.SECONDS))

            // While Community -> Beta switch is suspended off-lock, user signs into 3rd issuer Gamma!
            val gammaOwner = service.signInAccepted(issuerGamma)
            assertEquals(issuerGamma, gammaOwner.session.issuer)

            releaseSub.countDown()
            tSwitch.join(5_000)

            assertNull("Stale Community->Beta switch rejected after 3rd-issuer sign-in", staleSwitchRef.get())
            assertFalse("Live 3rd-issuer Gamma owner must NOT be retired", gammaOwner.isRetired)
            assertEquals("Gamma remains active owner", gammaOwner, service.captureAcceptedOwner())
            assertEquals("Active pointer stays Gamma", issuerGamma, store.activeIssuer())
        }
    }

    @Test
    fun transientSetActiveAndRollbackFailurePreservesTargetGrantAndRecoversPointer() {
        val delegate = InMemoryOidcSessionStore()
        var failSetActiveBeta = false
        var failRestorePointer = false
        val wipeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val restorePointerCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val store = object : OidcSessionStore by delegate {
            override fun setActiveIssuer(issuer: String?) {
                // Simulate post-rename failure (disk mutated before fsync threw transiently).
                delegate.setActiveIssuer(issuer)
                if (failSetActiveBeta && issuer == issuerBeta) {
                    throw TokenStoreException("transient post-rename syncDir failure", isTransient = true)
                }
            }

            override fun restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) {
                restorePointerCalls.incrementAndGet()
                if (failRestorePointer) {
                    throw TokenStoreException("transient rollback write failure", isTransient = true)
                }
                delegate.restoreActivePointer(activeIssuer, activeOrganisationId)
            }

            override fun wipe(issuer: String) {
                wipeCalls.incrementAndGet()
                delegate.wipe(issuer)
            }
        }
        val service = KoderaSignInService(config, store, FakeBackend())
        service.signInAccepted(issuerBeta)
        val commOwner = service.signInAccepted(issuerCommunity)
        val orgId = "11111111-1111-4111-8111-111111111111"
        delegate.saveKnownSpaces(
            delegate.loadKnownSpaces().copy(activeIssuer = issuerCommunity, activeOrganisationId = orgId)
        )

        // Both setActiveIssuer(Beta) AND immediate restoreActivePointer(Community, orgId) fail transiently!
        failSetActiveBeta = true
        failRestorePointer = true
        val failedOutcome = service.switchIssuerResult(issuerBeta)
        assertEquals(IssuerSwitchOutcome.TransientStorageFailure, failedOutcome)
        assertEquals("Healthy Beta grant MUST NOT be wiped on transient rollback failure", 0, wipeCalls.get())
        assertTrue("Beta grant remains eligible", service.hasStoredGrant(issuerBeta))
        assertEquals("Community owner remains active in memory", commOwner, service.captureAcceptedOwner())

        // While rollback is still failing transiently, retrying switch still returns TransientStorageFailure with 0 wipes!
        failSetActiveBeta = false
        assertEquals(IssuerSwitchOutcome.TransientStorageFailure, service.switchIssuerResult(issuerBeta))
        assertEquals(0, wipeCalls.get())
        assertTrue(service.hasStoredGrant(issuerBeta))

        // Storage recovers: retrying switch reconciles pointer cleanly and activates Beta with ZERO wipes!
        failRestorePointer = false
        val recovered = service.switchIssuerResult(issuerBeta)
        assertTrue("Retry switch MUST succeed after recovery, got $recovered", recovered is IssuerSwitchOutcome.Switched)
        assertEquals(issuerBeta, (recovered as IssuerSwitchOutcome.Switched).owner.session.issuer)
        assertEquals("ZERO wipes of healthy target grant across full outage+recovery", 0, wipeCalls.get())
        assertTrue("Rollback pointer recovery ran", restorePointerCalls.get() >= 2)
        assertEquals(issuerBeta, delegate.loadKnownSpaces().activeIssuer)
    }
}
