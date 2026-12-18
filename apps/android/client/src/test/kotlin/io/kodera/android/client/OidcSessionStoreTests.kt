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
            "https://id.kodera.test:8443/realms/beta",
            OidcIssuerKey.canonicalize("https://id.kodera.test:8443/realms/beta/"),
        )
        assertEquals(
            "http://localhost:8080/realms/dev",
            OidcIssuerKey.canonicalize("http://LOCALHOST:8080/realms/dev/", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        assertEquals(
            "http://localhost/realms/dev",
            OidcIssuerKey.canonicalize("http://localhost:80/realms/dev", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        for (bad in listOf(
            "",
            "   ",
            "http://localhost:8080/realms/dev", // refused under default LoopbackPolicy.REFUSE
            "http://id.kodera.test/realms/community", // non-loopback http always refused
            "ftp://id.kodera.test/realms/a",
            "https://user@id.kodera.test/realms/a",
            "https://id.kodera.test/realms/a?foo=1",
            "https://id.kodera.test/realms/a#frag",
            "https://id.kodera.test/realms/../other",
            "https://id.kodera.test/realms//a",
            "https://id.kodera.test/realms/%2e%2e",
            "https://id.kodera.test\\realms/a",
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

        // Start switching to beta while community's refresh is in flight.
        val tSwitch = Thread {
            switchResult.set(service.switchIssuerAccepted(issuerBeta))
        }
        tSwitch.start()
        Thread.sleep(50)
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
}
