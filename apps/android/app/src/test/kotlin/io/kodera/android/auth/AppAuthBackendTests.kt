package io.kodera.android.auth

import android.net.Uri
import io.kodera.android.client.FreshToken
import io.kodera.android.client.StoredGrant
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The stored grant never keeps an ID token, and a forced refresh hands the ID token it brought out
 * exactly once, across threads and across launches (IC-9).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppAuthBackendTests {
    private val now = 1_765_000_000L

    private fun jwt(claims: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        return enc.encodeToString("""{"alg":"RS256"}""".toByteArray()) + "." +
            enc.encodeToString(claims.toByteArray()) + ".c2ln"
    }

    private fun idToken(sub: String = "subject-a", exp: Long = now + 300, nonce: String = "n1") =
        jwt("""{"sub":"$sub","exp":$exp,"nonce":"$nonce"}""")

    private fun stateWith(idToken: String?, access: String = "access-1", expiresAt: Long = 1_765_000_123_456L): AuthState {
        val configuration = AuthorizationServiceConfiguration(
            Uri.parse(url("https", "id.kodera.test/realms/acme/protocol/openid-connect/auth")),
            Uri.parse(url("https", "id.kodera.test/realms/acme/protocol/openid-connect/token")),
        )
        val request = TokenRequest.Builder(configuration, "fixture-app")
            .setGrantType("refresh_token").setRefreshToken("refresh-0").build()
        val response = TokenResponse.Builder(request)
            .setTokenType("Bearer")
            .setAccessToken(access)
            .setAccessTokenExpirationTime(expiresAt)
            .setRefreshToken("refresh-1")
            .setIdToken(idToken)
            .setScope("openid offline_access")
            .build()
        return AuthState(configuration).apply { update(response, null) }
    }

    @Test fun storedStateDropsTheIdTokenAndKeepsTheExactExpiryAndRefreshToken() {
        val state = stateWith(idToken())
        val stripped = AppAuthBackend.withoutIdToken(state)
        val restored = AuthState.jsonDeserialize(stripped.jsonSerializeString())
        assertNull(restored.idToken)
        assertNull(restored.lastTokenResponse?.idToken)
        assertFalse(stripped.jsonSerializeString().contains("subject-a"))
        assertEquals("access-1", restored.accessToken)
        assertEquals(1_765_000_123_456L, restored.accessTokenExpirationTime)
        assertEquals("refresh-1", restored.refreshToken)
        assertEquals("openid offline_access", restored.lastTokenResponse?.scope)
        // A state without an ID token is left as it is.
        val plain = stateWith(null)
        assertEquals(plain.jsonSerializeString(), AppAuthBackend.withoutIdToken(plain).jsonSerializeString())
    }

    @Test fun archiveRoundTripsAndLegacyBareStateStillDecodes() {
        val archive = GrantArchive("{\"a\":1}", "subject-a", mapOf("d2" to 20L, "d1" to 10L))
        val decoded = checkNotNull(GrantArchive.decode(archive.encode()))
        assertEquals("{\"a\":1}", decoded.state)
        assertEquals("subject-a", decoded.subject)
        assertEquals(mapOf("d1" to 10L, "d2" to 20L), decoded.consumed)
        assertEquals("GrantArchive(<redacted>)", decoded.toString())

        // Grants stored by earlier versions are the bare AuthState JSON.
        val legacy = stateWith(idToken(sub = "legacy-sub")).jsonSerializeString()
        val bare = checkNotNull(GrantArchive.decode(legacy))
        assertEquals(legacy, bare.state)
        assertNull(bare.subject)
        assertTrue(bare.consumed.isEmpty())
        // An archive of an unknown version is refused rather than misread.
        assertNull(GrantArchive.decode("""{"kodera_grant":2,"state":"{}"}"""))
        assertNull(GrantArchive.decode("""{"kodera_grant":1}"""))
    }

    @Test fun subjectFallsBackToTheLegacyTokens() {
        assertEquals("legacy-sub", AppAuthBackend.subjectOf(stateWith(idToken(sub = "legacy-sub"))))
        // No ID token left: the JWT access token's `sub`.
        val access = jwt("""{"sub":"access-sub","exp":${now + 60}}""")
        assertEquals("access-sub", AppAuthBackend.subjectOf(stateWith(null, access = access)))
        assertNull(AppAuthBackend.subjectOf(stateWith(null, access = "opaque")))
    }

    @Test fun receiptsHandEachIdTokenOutOnceAndPersistUnexpiredReceipts() {
        val clock = AtomicLong(now)
        val receipts = IdTokenReceipts { clock.get() }
        val token = idToken()
        val (first, persisted) = receipts.admit(token, emptyMap())
        assertEquals(token, first)
        assertEquals(mapOf(IdTokenReceipts.digest(token) to now + 300), persisted)
        assertNull(receipts.admit(token, persisted).first)
        // Another launch (a new process) reads the persisted receipt and refuses it too.
        assertNull(IdTokenReceipts { clock.get() }.admit(token, persisted).first)
        // A new ID token is handed out; the earlier receipt stays until it expires.
        val next = idToken(nonce = "n2")
        val (second, both) = IdTokenReceipts { clock.get() }.admit(next, persisted)
        assertEquals(next, second)
        assertEquals(2, both.size)
        clock.set(now + 301)
        assertTrue(IdTokenReceipts { clock.get() }.admit(null, both).second.isEmpty())
    }

    @Test fun receiptsRefuseAnExpiredOrUndatedIdToken() {
        val receipts = IdTokenReceipts { now }
        assertNull(receipts.admit(idToken(exp = now), emptyMap()).first)
        assertNull(receipts.admit(jwt("""{"sub":"s"}"""), emptyMap()).first)
        assertNull(receipts.admit(jwt("""{"sub":"s","exp":"${now + 60}"}"""), emptyMap()).first)
        assertNull(receipts.admit(jwt("""{"sub":"s","exp":${now + 60}.5}"""), emptyMap()).first)
        assertNull(receipts.admit("not-a-jwt", emptyMap()).first)
        assertNull(receipts.admit(null, emptyMap()).first)
        assertTrue(receipts.admit(idToken(exp = now - 1), mapOf("old" to now - 5)).second.isEmpty())
    }

    @Test fun concurrentRefreshesHandTheSameIdTokenOutOnce() {
        val receipts = IdTokenReceipts { now }
        val token = idToken()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val handed = AtomicInteger()
        try {
            val futures = (1..32).map {
                pool.submit {
                    start.await()
                    if (receipts.admit(token, emptyMap()).first != null) handed.incrementAndGet()
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, handed.get())
    }

    @Test fun freshTokenYieldsItsIdTokenOnceAcrossThreads() {
        val fresh = FreshToken("access", StoredGrant(url("https", "id.kodera.test/realms/acme"), "{}"), idToken())
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val taken = AtomicInteger()
        try {
            val futures = (1..32).map {
                pool.submit {
                    start.await()
                    if (fresh.takeIdToken() != null) taken.incrementAndGet()
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, taken.get())
        assertNull(fresh.takeIdToken())
        assertNull(FreshToken("access", StoredGrant(url("https", "id.kodera.test/realms/acme"), "{}")).takeIdToken())
        assertNotNull(fresh.grant)
    }

    /**
     * The Matrix sign-in's browser launch waits its turn on the main thread; an end recorded meanwhile stops it
     * there, right before it would show: nothing is presented, access ended surfaces, and the step is free again.
     */
    @Test fun anEndRecordedWhileTheLaunchWaitsOnTheMainThreadPresentsNothing() {
        val backend = AppAuthBackend(org.robolectric.RuntimeEnvironment.getApplication(),
            io.kodera.android.domain.LoopbackPolicy.REFUSE, callbackHandler = { true })
        val presented = AtomicInteger()
        backend.attach { presented.incrementAndGet(); false }
        val request = io.kodera.android.client.MatrixRoomClient.buildSsoRedirectRequest(url("https", "atelier.kodera.test"),
            loopback = io.kodera.android.domain.LoopbackPolicy.REFUSE)
        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
        val checkedOnMain = java.util.concurrent.atomic.AtomicBoolean(false)
        val checks = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        fun launch() = pool.submit<io.kodera.android.client.MatrixClientError?> {
            try {
                backend.authorizeMatrixSso(request) {
                    checks.incrementAndGet()
                    checkedOnMain.set(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                    if (ended.get()) throw io.kodera.android.client.MatrixClientException(io.kodera.android.client.MatrixClientError.ACCESS_ENDED)
                }
                null
            } catch (error: io.kodera.android.client.MatrixClientException) { error.reason }
        }
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun finish(future: java.util.concurrent.Future<io.kodera.android.client.MatrixClientError?>): io.kodera.android.client.MatrixClientError? {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!future.isDone && System.nanoTime() < end) { main.idle(); Thread.sleep(5) }
            return future.get(1, TimeUnit.SECONDS)
        }
        try {
            val stopped = launch()
            // Queued for the main thread; the end is recorded before it runs.
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (main.isIdle && System.nanoTime() < end) Thread.sleep(5)
            ended.set(true)
            assertEquals(io.kodera.android.client.MatrixClientError.ACCESS_ENDED, finish(stopped))
            assertTrue(checkedOnMain.get())
            assertEquals(0, presented.get())

            // The step was released: the next launch claims it and runs its check on the main thread again (with no
            // browser installed here, it then ends as unavailable).
            ended.set(false)
            checkedOnMain.set(false)
            assertEquals(io.kodera.android.client.MatrixClientError.IDENTITY_UNAVAILABLE, finish(launch()))
            assertEquals(2, checks.get())
            assertTrue(checkedOnMain.get())
        } finally {
            pool.shutdownNow()
            backend.close()
        }
    }

    /**
     * The Matrix sign-in's step is cancelled (or timed out) while its launch waits on the main thread, the
     * caller's own check still passing: the launch, when it runs, presents nothing and the call fails.
     */
    @Test fun aMatrixLaunchWhoseStepEndedWhileQueuedPresentsNothing() {
        val backend = AppAuthBackend(org.robolectric.RuntimeEnvironment.getApplication(),
            io.kodera.android.domain.LoopbackPolicy.REFUSE, callbackHandler = { true })
        val presented = AtomicInteger()
        backend.attach { presented.incrementAndGet(); true }
        val request = io.kodera.android.client.MatrixRoomClient.buildSsoRedirectRequest(url("https", "atelier.kodera.test"),
            loopback = io.kodera.android.domain.LoopbackPolicy.REFUSE)
        val checks = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            val launch = pool.submit<io.kodera.android.client.MatrixClientError?> {
                try {
                    backend.authorizeMatrixSso(request) { checks.incrementAndGet() }
                    null
                } catch (error: io.kodera.android.client.MatrixClientException) { error.reason }
            }
            val queued = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (main.isIdle && System.nanoTime() < queued) Thread.sleep(5)
            assertFalse("the launch is queued on the main thread", main.isIdle)
            // The step ends before the main thread runs the launch.
            assertTrue(backend.cancelAuthorization())
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!launch.isDone && System.nanoTime() < end) { main.idle(); Thread.sleep(5) }
            assertNotNull("the call fails", launch.get(1, TimeUnit.SECONDS))
            assertEquals("no browser for a dead step", 0, presented.get())
            assertEquals(0, checks.get())
        } finally {
            pool.shutdownNow()
            backend.close()
        }
    }

    /**
     * The worker's wait for the queued Matrix launch times out. The main thread runs the launch right after the
     * timeout, before the worker's failure surfaces: nothing is presented, and the step is already free.
     */
    @Test fun aMatrixLaunchThatTimedOutWhileQueuedNeverPresentsAndFreesTheStep() {
        val timedOut = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val backend = AppAuthBackend(org.robolectric.RuntimeEnvironment.getApplication(),
            io.kodera.android.domain.LoopbackPolicy.REFUSE, callbackHandler = { true }, callMillis = 200L,
            afterMainTimeout = { timedOut.countDown(); proceed.await(10, TimeUnit.SECONDS) })
        val presented = AtomicInteger()
        backend.attach { presented.incrementAndGet(); true }
        val request = io.kodera.android.client.MatrixRoomClient.buildSsoRedirectRequest(url("https", "atelier.kodera.test"),
            loopback = io.kodera.android.domain.LoopbackPolicy.REFUSE)
        val checks = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            val launch = pool.submit<io.kodera.android.client.MatrixClientError?> {
                try {
                    backend.authorizeMatrixSso(request) { checks.incrementAndGet() }
                    null
                } catch (error: io.kodera.android.client.MatrixClientException) { error.reason }
            }
            val queued = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (main.isIdle && System.nanoTime() < queued) Thread.sleep(5)
            assertFalse("the launch is queued on the main thread", main.isIdle)
            // The wait gives up with the launch still queued; the worker is held right after its timeout.
            assertTrue(timedOut.await(10, TimeUnit.SECONDS))
            assertFalse("the step is released before the timeout surfaces", backend.cancelAuthorization())
            main.idle()
            assertEquals("a launch the worker gave up on presents nothing", 0, presented.get())
            assertEquals(0, checks.get())
            proceed.countDown()
            assertNotNull("the call fails", launch.get(10, TimeUnit.SECONDS))
            main.idle()
            assertEquals(0, presented.get())
        } finally {
            proceed.countDown()
            pool.shutdownNow()
            backend.close()
        }
    }
}
