package io.kodera.android.session

import io.kodera.android.DevelopmentBuild
import io.kodera.android.client.readAccount
import io.kodera.android.client.readTenant
import io.kodera.android.client.ProximityCheckInReceipt
import io.kodera.android.client.ProximityBrokerPeer
import io.kodera.android.client.ProximityRefusedException
import io.kodera.android.client.ProximityInvalidException

import android.content.Intent
import io.kodera.android.R
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.auth.BrowserAuthorization
import io.kodera.android.auth.BrowserStep
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.BackendException
import io.kodera.android.client.BackendFailure
import io.kodera.android.client.CoreMeClient
import io.kodera.android.client.CoreWorkspaceClient
import io.kodera.android.client.CoreProximityClient
import io.kodera.android.client.ProximityBootstrap
import io.kodera.android.client.WorkspaceCategory
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceFailure
import io.kodera.android.client.WorkspaceOutcome
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.client.TransportFailure
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryTokenStore
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MeFailure
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.SignInAttempt
import io.kodera.android.client.SignInException
import io.kodera.android.client.SignInFailure
import io.kodera.android.client.SignInService
import io.kodera.android.client.SignOutIntent
import io.kodera.android.client.SignOutPendingException
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.TokenStore
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.proximity.ProximityBleRadioDriver
import io.kodera.android.proximity.ProximityNsdMdnsDriver
import io.kodera.android.proximity.ProximitySessionTimer
import io.kodera.android.proximity.RuntimeProximityPermissionChecker
import io.kodera.android.proximity.VoluntaryProximitySessionController
import io.kodera.android.entry.Deployment
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The browser step over the real [BrowserStep], answered by the test. No AppAuth, no Activity: the
 * tests pass no Intent, so an Activity result is always an answer without data.
 */
private class FakeBrowser : AuthorizationBackend, BrowserAuthorization {
    val step = BrowserStep<String>(limitMillis = 10_000)
    private val opened = LinkedBlockingQueue<Unit>()
    /** When set, the sign-in waits on it (bounded) before the browser opens. */
    @Volatile var beforeBrowser: CountDownLatch? = null
    val discovering = CountDownLatch(1)
    val exchanging = CountDownLatch(1)
    @Volatile var exchangeGate: CountDownLatch? = null
    val openCount = AtomicInteger()

    override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
        authorize(issuer, configuration, null, SignInAttempt())

    override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: io.kodera.android.client.AuthPrompt?, attempt: SignInAttempt): StoredGrant {
        val claim = step.claim(attempt) ?: throw BackendException(BackendFailure.UNAVAILABLE)
        try {
            discovering.countDown()
            beforeBrowser?.await(5, TimeUnit.SECONDS)
            step.ensureLive(claim)
            step.presentIfLive(claim) { openCount.incrementAndGet(); opened.add(Unit) }
            val state = step.await(claim)
            exchanging.countDown()
            exchangeGate?.await(5, TimeUnit.SECONDS)
            step.ensureLive(claim)
            return StoredGrant(issuer.issuer, state, subject)
        } finally {
            step.release(claim)
        }
    }

    /** The OIDC `sub` the grants it issues carry; null like a grant without a verified ID token. */
    @Volatile var subject: String? = null
    @Volatile var restoredSubject: String? = null
    override fun authenticatedSubject(grant: StoredGrant): String? = grant.subject ?: restoredSubject

    @Volatile var refreshAnswer: ((StoredGrant, Boolean) -> FreshToken)? = null
    override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken =
        refreshAnswer?.invoke(grant, forceRefresh) ?: throw BackendException(BackendFailure.UNAVAILABLE)

    /** Revocation calls: only an explicit sign-out may make one. */
    val revocations = AtomicInteger()

    override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
        revocations.incrementAndGet()
    }

    override fun attach(presenter: AuthorizationPresenter) {}
    override fun detach(presenter: AuthorizationPresenter) {}
    override fun onAuthorizationResult(data: Intent?): Boolean = step.deliver(null)
    override fun cancelAuthorization(): Boolean = step.cancel()
    override fun cancelAuthorization(attempt: SignInAttempt): Boolean = step.cancel(attempt)

    /** The member finished the browser step. */
    fun answer(state: String): Boolean = step.deliver(state)

    fun awaitOpened() {
        check(opened.poll(5, TimeUnit.SECONDS) != null) { "the browser never opened" }
    }
}

/**
 * Core's `/me`, answered from a script in order, counting every fetch. While [hold] is set, a fetch waits on
 * it (bounded) before it answers, so a test can act while that fetch is in flight.
 */
private class ScriptedMe(vararg answers: MeOutcome) {
    private val answers = LinkedBlockingQueue(answers.toList())
    val fetches = AtomicInteger()
    @Volatile var hold: CountDownLatch? = null

    /** Queues one more answer, after those given so far. */
    fun then(answer: MeOutcome) { answers.add(answer) }

    fun fetch(@Suppress("UNUSED_PARAMETER") client: CoreMeClient): MeOutcome {
        fetches.incrementAndGet()
        hold?.await(5, TimeUnit.SECONDS)
        return checkNotNull(answers.poll()) { "no scripted /me answer left" }
    }
}

/** The real service, except that it always claims to hold a session. */
private class ClaimsSignedIn(real: KoderaSignInService) : SignInService by real {
    override val isSignedIn: Boolean get() = true
}

class SessionControllerTests {
    private val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
    private val client = "test-client"
    private val configuration = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")),
        LoopbackPolicy.REFUSE)
    private val mainQueue = LinkedBlockingQueue<Runnable>()
    private val testThread = Thread.currentThread()
    private val workers = Executors.newCachedThreadPool()

    @After fun stopWorkers() { workers.shutdownNow() }

    private fun controller(backend: FakeBrowser, store: TokenStore = InMemoryTokenStore(), core: String? = null,
        service: SignInService = KoderaSignInService(configuration, store, backend), me: ScriptedMe? = null) =
        if (me == null) SessionController(Deployment(null, configuration, core, null), backend, service,
            Executor { task -> mainQueue.add(task) }, { Thread.currentThread() === testThread }, workers)
        else SessionController(Deployment(null, configuration, core, null), backend, service,
            Executor { task -> mainQueue.add(task) }, { Thread.currentThread() === testThread }, workers, me::fetch)

    /** Runs the main-thread tasks queued so far on this thread. */
    private fun runQueuedMainTasks() {
        while (true) (mainQueue.poll() ?: return).run()
    }

    /** Runs the main-thread tasks on this thread until [done] holds; bounded. */
    private fun runMainUntil(label: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!done()) {
            check(System.nanoTime() < end) { "timed out: $label" }
            mainQueue.poll(20, TimeUnit.MILLISECONDS)?.run()
        }
    }

    private fun signedOut(backend: FakeBrowser): SessionController {
        val session = controller(backend)
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        return session
    }

    private fun waitingOnTheBrowser(backend: FakeBrowser): SessionController {
        val session = signedOut(backend)
        session.signIn(issuer)
        assertEquals(SessionPhase.SigningIn, session.phase)
        backend.awaitOpened()
        return session
    }

    @Test fun cancelDuringDiscoveryBrowserAndExchangeStoresNothingAndDrainsBeforeRetry() {
        for (stage in listOf("discovery", "browser", "exchange")) {
            val discoveryGate = CountDownLatch(if (stage == "discovery") 1 else 0)
            val exchangeGate = CountDownLatch(if (stage == "exchange") 1 else 0)
            val backend = FakeBrowser().apply { beforeBrowser = discoveryGate; this.exchangeGate = exchangeGate }
            val store = InMemoryTokenStore()
            val real = KoderaSignInService(configuration, store, backend)
            val cancelThread = LinkedBlockingQueue<Boolean>()
            val service = object : SignInService by real {
                override fun cancelSignIn(attempt: SignInAttempt): Boolean {
                    cancelThread.add(Thread.currentThread() !== testThread)
                    return real.cancelSignIn(attempt)
                }
            }
            val session = controller(backend, store, service = service)
            session.start(); runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
            session.signIn(issuer)
            if (stage == "discovery") assertTrue(backend.discovering.await(5, TimeUnit.SECONDS))
            else {
                backend.awaitOpened()
                if (stage == "exchange") {
                    assertTrue(backend.answer("cancelled-grant"))
                    assertTrue(backend.exchanging.await(5, TimeUnit.SECONDS))
                }
            }
            session.cancelSignIn()
            assertTrue(session.cancellingSignIn)
            assertFalse(session.canSignIn)
            assertTrue(checkNotNull(cancelThread.poll(5, TimeUnit.SECONDS)))
            runMainUntil("cancel answer") { !session.cancellingSignIn }
            assertEquals(SessionPhase.SignedOut, session.phase)
            assertEquals(R.string.signin_cancelled, session.notice)
            if (stage != "browser") assertFalse("worker still held", session.canSignIn)
            if (stage != "browser") session.signIn(issuer) // Refused until the cancelled worker returns.
            discoveryGate.countDown(); exchangeGate.countDown()
            runMainUntil("drained") { session.canSignIn }
            assertEquals(0, store.saves)
            assertNull(store.load())
            assertEquals(if (stage == "discovery") 0 else 1, backend.openCount.get())
            assertEquals(R.string.signin_cancelled, session.notice)
            session.signIn(issuer)
            assertNull(session.notice)
            backend.awaitOpened(); assertTrue(backend.answer("next-grant"))
            runMainUntil("next attempt signed in") { session.phase is SessionPhase.SignedIn }
            assertEquals(1, store.saves)
            session.close()
        }
    }

    @Test fun cancelDuringPreviousRevocationWaitReturnsSignedOutWithoutNewWrites() {
        val backend = FakeBrowser()
        val store = InMemoryTokenStore()
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val revokeBackend = object : AuthorizationBackend by backend {
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
                revoking.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val service = KoderaSignInService(configuration, store, revokeBackend)
        val first = workers.submit<io.kodera.android.client.AcceptedOwner> { service.signInAccepted(issuer) }
        backend.awaitOpened(); assertTrue(backend.answer("previous-grant")); first.get(5, TimeUnit.SECONDS)
        val signingOut = workers.submit { service.signOut() }
        assertTrue(revoking.await(5, TimeUnit.SECONDS))
        val session = controller(backend, store, service = service)
        try {
            session.start(); runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
            session.signIn(issuer)
            session.cancelSignIn()
            runMainUntil("cancelled revocation waiter") { !session.cancellingSignIn }
            assertEquals(SessionPhase.SignedOut, session.phase)
            assertEquals(R.string.signin_cancelled, session.notice)
            release.countDown()
            signingOut.get(5, TimeUnit.SECONDS)
            runMainUntil("cancelled worker returned") { session.canSignIn }
            assertEquals(1, backend.openCount.get())
            assertEquals("Only the previous attempt wrote", 1, store.saves)
            assertNull(store.load())
        } finally { release.countDown(); session.close() }
    }

    @Test fun cancelAfterStorageKeepsTicketAndAppliesCompletionAfterTheAnswer() {
        val backend = FakeBrowser()
        val store = InMemoryTokenStore()
        val real = KoderaSignInService(configuration, store, backend)
        val returned = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = object : SignInService by real {
            override fun signInAccepted(issuer: String, prompt: io.kodera.android.client.AuthPrompt?, attempt: SignInAttempt): io.kodera.android.client.AcceptedOwner {
                val accepted = real.signInAccepted(issuer, prompt, attempt)
                returned.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return accepted
            }
            override fun cancelSignIn(attempt: SignInAttempt): Boolean {
                assertFalse(Thread.currentThread() === testThread)
                return real.cancelSignIn(attempt)
            }
        }
        val session = controller(backend, store, service = service)
        session.start(); runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer); backend.awaitOpened(); assertTrue(backend.answer("kept-grant"))
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        session.cancelSignIn()
        runMainUntil("cancel refused") { !session.cancellingSignIn }
        assertEquals(SessionPhase.SigningIn, session.phase)
        assertNull(session.notice)
        release.countDown()
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertEquals(1, store.saves)
        assertTrue(store.load() != null)
        session.close()
    }

    @Test fun preCancelWhileControllerWorkerHasNotReachedServicePreventsBrowserAndWrites() {
        val backend = FakeBrowser()
        val store = InMemoryTokenStore()
        val service = KoderaSignInService(configuration, store, backend)
        val tasks = ArrayDeque<Runnable>()
        val session = SessionController(Deployment(null, configuration, null, null), backend, service,
            Executor { mainQueue.add(it) }, { Thread.currentThread() === testThread }, Executor { tasks.add(it) })
        session.start()
        workers.submit(tasks.removeFirst()).get(5, TimeUnit.SECONDS)
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer)
        val signInWork = tasks.removeFirst()
        session.cancelSignIn()
        val cancelWork = tasks.removeFirst()
        workers.submit(cancelWork).get(5, TimeUnit.SECONDS)
        runMainUntil("pre-cancelled") { !session.cancellingSignIn }
        assertEquals(R.string.signin_cancelled, session.notice)
        assertFalse(session.canSignIn)
        workers.submit(signInWork).get(5, TimeUnit.SECONDS)
        val obsoleteCompletion = checkNotNull(mainQueue.poll(5, TimeUnit.SECONDS))
        obsoleteCompletion.run()
        assertTrue(session.canSignIn)
        assertEquals(0, backend.openCount.get())
        assertEquals(0, store.saves)
        assertNull(store.load())
        session.signIn(issuer)
        obsoleteCompletion.run()
        assertEquals(SessionPhase.SigningIn, session.phase)
        assertNull(session.notice)
        val next = workers.submit(tasks.removeFirst())
        backend.awaitOpened(); assertTrue(backend.answer("next-grant"))
        next.get(5, TimeUnit.SECONDS)
        runMainUntil("new ticket completed") { session.phase is SessionPhase.SignedIn }
        assertEquals(1, store.saves)
        session.close()
    }

    @Test fun cancelWhilePreviousSessionIsBeingWipedPreCancelsTheService() {
        previousSessionWipeCancellation(failWipe = false)
    }

    @Test fun cancelledTicketNeverHidesAFailedPreviousSessionWipe() {
        previousSessionWipeCancellation(failWipe = true)
    }

    @Test fun lookupCannotClearAFailedWipeNotice() {
        previousSessionWipeCancellation(failWipe = true) { session ->
            session.clearEntryNotice()
            assertEquals(R.string.session_not_wiped, session.notice)
        }
    }

    @Test fun communityLookupCancelCannotOverwriteAFailedWipeNotice() {
        previousSessionWipeCancellation(failWipe = true) { session ->
            session.communityAccessCancelled()
            assertEquals(R.string.session_not_wiped, session.notice)
        }
    }

    private fun previousSessionWipeCancellation(failWipe: Boolean, afterWipe: (SessionController) -> Unit = {}) {
        val directory = java.nio.file.Files.createTempDirectory("entry-wipe").toFile()
        val wiping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val keys = object : io.kodera.android.client.SessionKeys {
            override fun existing(): javax.crypto.SecretKey? = null
            override fun getOrCreate(): javax.crypto.SecretKey = error("no write expected")
            override fun destroy() {
                wiping.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (failWipe) throw java.security.GeneralSecurityException("wipe refused")
            }
        }
        val backend = FakeBrowser()
        val store = InMemoryTokenStore()
        val real = KoderaSignInService(configuration, store, backend)
        val session = SessionController(Deployment(null, configuration, null, null), backend, real,
            Executor { mainQueue.add(it) }, { Thread.currentThread() === testThread }, workers,
            rustSessionVault = io.kodera.android.client.RustSessionVault(java.io.File(directory, "vault-v2"), { keys },
                java.io.File(directory, "vault.bin"), keys),
            sessionStateDir = directory)
        try {
            session.start(); runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
            io.kodera.android.auth.SessionStorage.unwipedMarkerFile(directory).writeText("1")
            session.signIn(issuer)
            assertTrue(wiping.await(5, TimeUnit.SECONDS))
            session.cancelSignIn()
            runMainUntil("cancelled while wiping") { !session.cancellingSignIn }
            assertEquals(R.string.signin_cancelled, session.notice)
            assertFalse(session.canSignIn)
            release.countDown()
            runMainUntil("wipe worker drained") { session.canSignIn }
            assertEquals(if (failWipe) R.string.session_not_wiped else R.string.signin_cancelled, session.notice)
            afterWipe(session)
            assertEquals(0, backend.openCount.get())
            assertEquals(0, store.saves)
            assertNull(store.load())
        } finally {
            release.countDown()
            session.close()
            directory.deleteRecursively()
        }
    }

    @Test fun lookupCancelNoticeIsClearedBeforeTheNextLookupStarts() {
        val session = signedOut(FakeBrowser())
        session.communityAccessCancelled()
        assertEquals(R.string.signin_cancelled, session.notice)
        session.clearEntryNotice()
        assertNull(session.notice)
        session.close()
    }

    /** The no-organisation state offers the Console only when the build names one, at exactly that origin. */
    @Test fun testTheConsoleActionIsTheDeploymentsOriginOrNone() {
        val backend = FakeBrowser()
        assertNull("a build without a Console origin offers no Console action", controller(backend).consoleOrigin)
        val console = url(ConnectionPolicy.HTTPS, "console.kodera.test")
        val configured = SessionController(Deployment(null, configuration, null, null, console), backend,
            KoderaSignInService(configuration, InMemoryTokenStore(), backend), Executor { task -> mainQueue.add(task) },
            { Thread.currentThread() === testThread }, workers)
        assertEquals(console, configured.consoleOrigin)
    }

    @Test fun testCancelEndsASignInWaitingOnTheBrowser() {
        val backend = FakeBrowser()
        val session = waitingOnTheBrowser(backend)
        session.cancelSignIn()
        runMainUntil("cancelled") { session.phase != SessionPhase.SigningIn }
        assertEquals(SessionPhase.SignedOut, session.phase)
        assertEquals(R.string.signin_cancelled, session.notice)
        runMainUntil("cancelled worker returned") { session.canSignIn }
        assertTrue("a new sign-in can start", session.canSignIn)
        assertTrue("the step is free again", backend.step.claim() != null)
        assertEquals("a cancel revokes nothing", 0, backend.revocations.get())
    }

    @Test fun testOnlySignOutRevokes() {
        val backend = FakeBrowser()
        val session = waitingOnTheBrowser(backend)
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertEquals("signing in revokes nothing", 0, backend.revocations.get())
        session.signOut()
        assertEquals(SessionPhase.SignedOut, session.phase)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (backend.revocations.get() == 0) {
            check(System.nanoTime() < end) { "sign-out never revoked" }
            Thread.sleep(10)
        }
        assertEquals("one revocation, the sign-out's", 1, backend.revocations.get())
    }

    @Test fun testAFreshActivityCancelsASignInNoActivityCanFinish() {
        val backend = FakeBrowser()
        val session = waitingOnTheBrowser(backend)
        session.onActivityCreated(fresh = true, carriesResult = false)
        runMainUntil("cancelled") { session.phase != SessionPhase.SigningIn }
        assertEquals(SessionPhase.SignedOut, session.phase)
        assertEquals("the member did not cancel it", R.string.signin_interrupted, session.notice)
        assertEquals(0, backend.revocations.get())
    }

    @Test fun testARestoredActivityOrOneCarryingTheAnswerLeavesTheSignInOpen() {
        val backend = FakeBrowser()
        val session = waitingOnTheBrowser(backend)
        // A recreated instance receives the result through the registry; one carrying it delivers it.
        session.onActivityCreated(fresh = false, carriesResult = false)
        session.onActivityCreated(fresh = true, carriesResult = true)
        assertTrue("still waiting for the browser", backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertNull(session.notice)
    }

    @Test fun testCancelOutsideASignInDoesNothing() {
        val backend = FakeBrowser()
        val session = signedOut(backend)
        session.cancelSignIn()
        session.onActivityCreated(fresh = true, carriesResult = false)
        assertEquals(SessionPhase.SignedOut, session.phase)
        assertNull(session.notice)
    }

    @Test fun testAnUnclaimedResultIsSilentWhileASignInIsPending() {
        val gate = CountDownLatch(1)
        val backend = FakeBrowser().apply { beforeBrowser = gate }
        val session = signedOut(backend)
        session.signIn(issuer)
        // The browser has not opened for this sign-in: the result is left over from an earlier one.
        session.onAuthorizationResult(null)
        assertNull("no notice while a sign-in is pending", session.notice)
        gate.countDown()
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertNull(session.notice)
    }

    /** The process died while the browser was open: the result reaches a controller with no sign-in. */
    @Test fun testAnInterruptedStepIsReportedUntilTheNextSignInSucceeds() {
        val backend = FakeBrowser()
        val session = controller(backend)
        session.onAuthorizationResult(null)
        assertEquals("reported while the session is restored", R.string.signin_interrupted, session.notice)
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        assertEquals(R.string.signin_interrupted, session.notice)
        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertNull(session.notice)
    }

    /**
     * One requester per session: a reload reuses it, the session's end closes it, and the next session
     * gets its own. The fake identity provider is unreachable, so no Core request is sent.
     */
    @Test fun testEachSessionHasOneCoreRequesterClosedWhenItEnds() {
        val backend = FakeBrowser()
        val session = controller(backend, core = url(ConnectionPolicy.HTTPS, "core.kodera.test"))
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        val first = checkNotNull(session.coreRequester) { "the session has no Core requester" }
        runMainUntil("member settled") { session.member != MemberState.Loading }
        session.reloadMember()
        runMainUntil("member settled again") { session.member != MemberState.Loading }
        assertSame("a reload built a second requester", first, session.coreRequester)
        assertFalse("the live session's requester is closed", first.isClosed)

        session.signOut()
        assertTrue("sign-out left the ended session's requester open", first.isClosed)
        assertNull(session.coreRequester)

        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-2"))
        runMainUntil("signed in again") { session.phase is SessionPhase.SignedIn }
        val second = checkNotNull(session.coreRequester) { "the new session has no Core requester" }
        assertNotSame("the new session reused the ended one's requester", first, second)
        session.close()
        assertTrue("close left the session's requester open", second.isClosed)
        assertNull(session.coreRequester)
    }

    /** Signs in through the fake browser with Core configured; the fake identity provider is unreachable. */
    private fun signedInWithCore(backend: FakeBrowser, service: KoderaSignInService? = null, me: ScriptedMe? = null): SessionController {
        val core = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        val session = if (service == null) controller(backend, core = core, me = me)
            else controller(backend, core = core, service = service, me = me)
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        runMainUntil("member settled") { session.member != MemberState.Loading }
        return session
    }

    /**
     * Owned by the defensive `endCore()` at the top of `enter()`: entering a session twice with no end
     * between closes the first requester, so its OkHttp client and pool are never left open behind it.
     */
    @Test fun testEnteringASessionClosesThePreviousRequester() {
        val backend = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val session = signedInWithCore(backend, service = service)
        val first = checkNotNull(session.coreRequester) { "the session has no Core requester" }

        session.enter(checkNotNull(service.captureAcceptedOwner()), refreshFirst = false)
        val second = checkNotNull(session.coreRequester) { "the second entry has no Core requester" }
        assertNotSame("the second entry kept the first requester", first, second)
        assertTrue("entering again left the previous requester open", first.isClosed)
        assertFalse("the live requester is closed", second.isClosed)
        runMainUntil("member settled") { session.member != MemberState.Loading }
        session.close()
        assertTrue(second.isClosed)
    }

    /**
     * Owned by the `endCore()` in `onSessionEnded()`: a session the service ends on its own (here a
     * sign-out sent to the service directly, as another Core client's second 401 would) closes the
     * session's requester through the session-ended signal, and returns to sign-in.
     */
    @Test fun testASessionEndedByTheServiceClosesItsRequester() {
        val backend = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val session = signedInWithCore(backend, service)
        val requester = checkNotNull(session.coreRequester) { "the session has no Core requester" }
        assertFalse(requester.isClosed)

        // On a worker, bounded: the sign-out blocks, and must not hang the suite.
        workers.submit { service.signOut() }.get(5, TimeUnit.SECONDS)
        runMainUntil("returned to sign-in") { session.phase == SessionPhase.SignedOut }
        assertTrue("the ended session's requester is still open", requester.isClosed)
        assertNull(session.coreRequester)
        assertEquals(R.string.session_ended, session.notice)
    }

    @Test fun testARestoredSessionClearsAnInterruptedNotice() {
        val store = InMemoryTokenStore("""{"version":1,"issuer":"$issuer","state":"grant-1"}""".toByteArray())
        val session = controller(FakeBrowser(), store)
        session.onAuthorizationResult(null)
        assertEquals(R.string.signin_interrupted, session.notice)
        session.start()
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        assertNull("the restored session replaces it", session.notice)
        session.onAuthorizationResult(null)
        assertNull("never reported once signed in", session.notice)
    }

    /**
     * The signal for a session a sign-in replaces comes inside that sign-in, before its browser opens,
     * when the service holds no session. The controller decides on the cause: the sign-in that replaced
     * the session speaks for itself, so the phase stays as it is and nothing is reported as ended.
     */
    @Test fun testASessionReplacedInsideASignInLeavesThePhaseToThatSignIn() {
        val backend = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val session = controller(backend, service = service)
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }
        val signedIn = session.phase

        // A sign-in the controller did not start replaces the session; it waits on the browser.
        val replacing = workers.submit<Unit> { service.signIn(issuer); Unit }
        backend.awaitOpened()
        assertFalse("the replaced session is still held", service.isSignedIn)
        runQueuedMainTasks()
        assertEquals("the replaced session's signal left the phase", signedIn, session.phase)
        assertNull("the replaced session was reported as ended", session.notice)

        assertTrue(backend.answer("grant-2"))
        replacing.get(5, TimeUnit.SECONDS)
        runQueuedMainTasks()
        assertTrue(service.isSignedIn)
        assertEquals(signedIn, session.phase)
    }

    /**
     * Any other cause returns to sign-in while signed in, even when the service says it holds a session:
     * the signal is told at the wipe and queued in order, so it is never a late one from an earlier session.
     */
    @Test fun testTheSignalDecidesOnTheCauseNotOnWhatTheServiceHolds() {
        val backend = FakeBrowser()
        val real = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val session = controller(backend, service = ClaimsSignedIn(real))
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(issuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-1"))
        runMainUntil("signed in") { session.phase is SessionPhase.SignedIn }

        workers.submit { real.signOut() }.get(5, TimeUnit.SECONDS)
        runMainUntil("returned to sign-in") { session.phase == SessionPhase.SignedOut }
        assertEquals(R.string.session_ended, session.notice)
    }

    private val forbidden = MeOutcome.Unavailable(MeFailure.Forbidden)

    /** A member Core names, in the realm the test signs in to. */
    private fun member(realm: String) = MeOutcome.Member(MemberProfile("11111111-2222-4333-8444-555555555555",
        "member@example.test", "Synthetic Member", listOf(MemberOrganisation("6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f",
            "acme-sa", "Synthetic organisation", realm, "org_owner", "active"))))

    /**
     * Owned by `checkMemberAgain()`: an owner who finished their claim in the Console comes back, Core now
     * answers 200, and the screen shows the member, still signed in. From any other state it fetches nothing.
     */
    @Test fun testA403ThenA200OnCheckingAgainReachesTheMember() {
        val me = ScriptedMe(forbidden)
        val session = signedInWithCore(FakeBrowser(), me = me)
        assertEquals(MemberState.NoOrganisationYet, session.member)
        assertEquals(1, me.fetches.get())
        // The claim is finished in the Console: Core now names the member, in the session's own realm.
        me.then(member((session.phase as SessionPhase.SignedIn).session.realm))

        session.checkMemberAgain()
        assertEquals("checking again shows progress", MemberState.Loading, session.member)
        runMainUntil("member settled after checking again") { session.member != MemberState.Loading }
        assertEquals(MemberState.Loaded("Synthetic Member", "Synthetic organisation"), session.member)
        assertTrue("checking again left the session", session.phase is SessionPhase.SignedIn)
        assertEquals(2, me.fetches.get())

        // Only from the no-organisation state: a resume once the member is shown fetches nothing.
        session.checkMemberAgain()
        runQueuedMainTasks()
        assertEquals(MemberState.Loaded("Synthetic Member", "Synthetic organisation"), session.member)
        assertEquals("checking again outside the 403 state fetched", 2, me.fetches.get())
        session.close()
    }

    /**
     * Owned by the guard in `checkMemberAgain()`: a resume and a tap while a fetch is in flight send no second
     * request, and a 403 answer does not fetch again on its own.
     */
    @Test fun testCheckingAgainWhileAFetchIsInFlightSendsNoSecondRequest() {
        val me = ScriptedMe(forbidden, forbidden, forbidden, forbidden, forbidden)
        val session = signedInWithCore(FakeBrowser(), me = me)
        assertEquals(MemberState.NoOrganisationYet, session.member)

        val hold = CountDownLatch(1)
        me.hold = hold
        session.checkMemberAgain()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (me.fetches.get() < 2) {
            check(System.nanoTime() < end) { "checking again never fetched" }
            Thread.sleep(5)
        }
        // In flight: the app comes back to the foreground, and the member taps Check again twice.
        session.checkMemberAgain()
        session.checkMemberAgain()
        session.checkMemberAgain()
        hold.countDown()
        // The latest fetch's answer is the one shown, so every fetch started has run by now.
        runMainUntil("member settled after checking again") { session.member != MemberState.Loading }
        runQueuedMainTasks()
        assertEquals(MemberState.NoOrganisationYet, session.member)
        assertEquals("a fetch in flight was doubled, or a 403 fetched again on its own", 2, me.fetches.get())
        assertTrue(session.phase is SessionPhase.SignedIn)
        session.close()
    }

    /** Each script item is claimed before it waits: later generations can finish first. */
    private class ReadStep<T>(val answer: T, held: Boolean = false) {
        val entered = CountDownLatch(1)
        val publicationQueued = CountDownLatch(1)
        val release = CountDownLatch(if (held) 1 else 0)
        fun read(): T {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "script answer was never released" }
            return answer
        }
        fun awaitEntered() = check(entered.await(5, TimeUnit.SECONDS)) { "script call never entered" }
    }

    private val workerReadStep = ThreadLocal<ReadStep<*>>()

    private inner class ReadScript<T>(steps: List<ReadStep<T>>) {
        private val steps = LinkedBlockingQueue(steps)
        val calls = AtomicInteger()
        fun read(): T {
            calls.incrementAndGet()
            val step = checkNotNull(steps.poll()) { "unexpected extra request" }
            workerReadStep.set(step)
            return step.read()
        }
    }

    private val organisationA = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private val organisationB = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e60"
    private val realm = "acme-sa"
    private fun profile(vararg ids: String) = MeOutcome.Member(MemberProfile(
        "11111111-2222-4333-8444-555555555555", "member@example.test", "Synthetic Member",
        ids.map { MemberOrganisation(it, "acme-sa", "Synthetic organisation", realm, "org_owner", "active") }))
    private fun tree(label: String, organisation: String = organisationA) = WorkspaceSnapshot(
        organisation, WorkspaceState.INITIALISED, WorkspaceSetup(WorkspaceSetupState.READY, null), false,
        "0192f3a4-5b6c-7d8e-9f01-23456789abcd", listOf(WorkspaceCategory(
            "0192f3a4-5b6c-7d8e-9f01-23456789abce", "Section", null, listOf(WorkspaceChannel(
                "0192f3a4-5b6c-7d8e-9f01-23456789abcf", ChannelKind.TEXT, label, null, "",
                WorkspaceChannelLifecycle.ACTIVE, ChannelRoomState.READY, isConfidential = false)))), emptyList())
    private fun loaded(label: String, organisation: String = organisationA): WorkspaceOutcome =
        WorkspaceOutcome.Loaded(tree(label, organisation))

    private inner class ChannelFixture(meSteps: List<ReadStep<MeOutcome>>, channelSteps: List<ReadStep<WorkspaceOutcome>>,
        radio: VoluntaryProximitySessionController? = null,
        fetchProximity: (CoreProximityClient, String) -> ProximityBootstrap? = { _, _ -> null },
        clockUnixSeconds: () -> Long = { 1_800_000_100L },
        checkIn: (String, Long, String) -> ProximityCheckInReceipt = { id, ttl, note ->
            ProximityCheckInReceipt(id, "default", "prox-self", note, "0123456789abcdef", 2_000_000, ttl,
                clockUnixSeconds() + ttl, false)
        },
        nearby: () -> List<ProximityBrokerPeer> = { emptyList() },
        depart: (String) -> Unit = {},
        onCheckInToken: (String) -> Unit = {},
        vault: io.kodera.android.client.RustSessionVault? = null,
    ) {
        val browser = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), browser)
        val me = ReadScript(meSteps)
        val channels = ReadScript(channelSteps)
        val requestedIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        val clients = java.util.Collections.synchronizedList(mutableListOf<CoreWorkspaceClient>())
        val controller = SessionController(Deployment(null, configuration,
            url(ConnectionPolicy.HTTPS, "core.kodera.test"), null), browser, service,
            Executor { task -> mainQueue.add(task) }, { Thread.currentThread() === testThread }, Executor { task ->
                workers.execute {
                    try {
                        task.run()
                        // The real worker has now queued its publication callback, not merely returned a DTO.
                        workerReadStep.get()?.publicationQueued?.countDown()
                    } finally { workerReadStep.remove() }
                }
            },
            fetchMember = { me.read() },
            requestListBlocks = { _, _, _, _ ->
                io.kodera.android.client.SafetyOutcome.Accepted(
                    io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)
                )
            },
            fetchWorkspace = { client, id ->
                clients.add(client); requestedIds.add(id); channels.read()
            }, voluntaryProximityController = radio, fetchProximity = fetchProximity, clockUnixSeconds = clockUnixSeconds,
            checkInProximity = { _, id, token, ttl, note -> onCheckInToken(token); checkIn(id, ttl, note) },
            nearbyProximity = { _, _ -> nearby() }, resolveProximity = { _, _, _ -> emptyList() },
            departProximity = { _, id -> depart(id) }, rustSessionVault = vault)
        init {
            controller.start()
            runMainUntil("restored for channels") { controller.phase == SessionPhase.SignedOut }
            controller.onForeground()
            controller.signIn(issuer)
            browser.awaitOpened()
            assertTrue(browser.answer("grant-channels"))
            runMainUntil("signed in for channels") { controller.phase is SessionPhase.SignedIn }
        }
        fun settled() = runMainUntil("channels settled") {
            controller.workspace is WorkspaceViewState.Loaded || controller.workspace is WorkspaceViewState.Unavailable ||
                controller.workspace == WorkspaceViewState.TargetUnavailable
        }
        fun label(): String = (controller.workspace as WorkspaceViewState.Loaded).snapshot.categories.first().channels.first().name
        fun reenter() = controller.enter(checkNotNull(service.captureAcceptedOwner()), refreshFirst = false)
    }

    private class RadioFixture {
        var permissionsGranted = true
        var starts = 0
        val ble = object : ProximityBleRadioDriver {
            override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
            override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { starts++ }
            override fun stopAll() { }
        }
        private val nsd = object : ProximityNsdMdnsDriver {
            override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
            override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
            override fun stopAll() { }
        }
        val controller = VoluntaryProximitySessionController(ble, nsd,
            RuntimeProximityPermissionChecker({ 33 }, { permissionsGranted }), timer = ProximitySessionTimer { AutoCloseable { } },
            clockUnixSeconds = { 1_800_000_100L })
    }

    @Test fun activationWorksWithoutRadioPermissionsAndRefusalStopsBrokerSession() {
        val radio = RadioFixture().apply { permissionsGranted = false }
        val id = checkNotNull(tree("Current").id)
        val poll = CountDownLatch(1)
        val release = CountDownLatch(1)
        val departed = CountDownLatch(1)
        val departures = AtomicInteger()
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
            radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) },
            checkIn = { workspace, ttl, note -> ProximityCheckInReceipt(workspace, "default", "prox-self", note,
                "0123456789abcdef", 2_000_000, ttl, 1_800_000_160, false) },
            nearby = { poll.countDown(); release.await(5, TimeUnit.SECONDS); throw ProximityRefusedException() },
            depart = { departures.incrementAndGet(); departed.countDown() })
        try {
            f.settled()
            assertTrue(f.controller.canActivateProximity)
            radio.controller.statusNote = "Available"
            f.controller.activateProximity()
            runMainUntil("broker check-in") { !f.controller.proximityPreparing }
            assertTrue(poll.await(5, TimeUnit.SECONDS))
            assertEquals(1_800_000_160L, radio.controller.expiresAtUnixSeconds)
            assertTrue(radio.controller.isSessionActive)
            assertEquals(0, radio.starts)
            assertEquals(io.kodera.android.proximity.ProximityVoluntaryError.RUNTIME_PERMISSION_REQUIRED, radio.controller.lastRadioWarning)
            // Broker-only active sessions keep activation readiness (and thus explicit grant button) enabled,
            // while consent-denied radio warnings stay intact.
            assertTrue(f.controller.canActivateProximity)
            release.countDown()
            runMainUntil("broker refusal") { f.controller.proximityMessage != null }
            assertFalse(radio.controller.isSessionActive)
            assertNull(radio.controller.organisationId)
            assertTrue(departed.await(5, TimeUnit.SECONDS))
            assertEquals(1, departures.get())
            f.controller.signOut()
            assertEquals("", radio.controller.statusNote)
        } finally { release.countDown(); f.controller.close() }
    }

    @Test fun leavingWaitsForInFlightCheckInAndRechecksResolvedExpiry() {
        for (expired in listOf(false, true)) {
            val radio = RadioFixture()
            val id = checkNotNull(tree("Current").id)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val departed = CountDownLatch(1)
            val now = java.util.concurrent.atomic.AtomicLong(1_800_000_100)
            val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
                radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) },
                clockUnixSeconds = now::get,
                checkIn = { workspace, ttl, note ->
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    ProximityCheckInReceipt(workspace, "default", "prox-self", note, "0123456789abcdef", 2_000_000,
                        ttl, 1_800_000_200, false).also { finished.countDown() }
                }, depart = { departed.countDown() })
            try {
                f.settled()
                f.controller.activateProximity()
                runMainUntil("check-in started") { started.count == 0L }
                f.controller.leaveProximitySession()
                assertFalse(radio.controller.isSessionActive)
                assertEquals(1L, departed.count)
                if (expired) now.set(1_800_000_201)
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                if (expired) assertFalse(departed.await(200, TimeUnit.MILLISECONDS))
                else assertTrue(departed.await(5, TimeUnit.SECONDS))
            } finally { release.countDown(); f.controller.close() }
        }
    }

    @Test fun refusedOrMalformedCheckInNeverTriggersDeparture() {
        for (failure in listOf(ProximityInvalidException(), ProximityRefusedException())) {
            val radio = RadioFixture()
            val id = checkNotNull(tree("Current").id)
            val departures = AtomicInteger()
            val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
                radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) },
                checkIn = { _, _, _ -> throw failure }, depart = { departures.incrementAndGet() })
            try {
                f.settled()
                f.controller.activateProximity()
                runMainUntil("check-in rejected") { f.controller.proximityMessage != null }
                assertFalse(radio.controller.isSessionActive)
                f.controller.leaveProximitySession()
                assertEquals(0, departures.get())
            } finally { f.controller.close() }
        }
    }

    @Test fun malformed201CheckInReceiptStillTriggersBestEffortDeparture() {
        val radio = RadioFixture()
        val id = checkNotNull(tree("Current").id)
        val departed = CountDownLatch(1)
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
            radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) },
            checkIn = { _, _, _ -> throw io.kodera.android.client.ProximityReceiptMalformedException() },
            depart = { departed.countDown() })
        try {
            f.settled()
            f.controller.activateProximity()
            runMainUntil("malformed 201 receipt handled") { f.controller.proximityMessage != null }
            assertFalse(radio.controller.isSessionActive)
            assertTrue(departed.await(5, TimeUnit.SECONDS))
        } finally { f.controller.close() }
    }

    @Test fun foregroundConfigChangePreservesProximityWhileBackgroundDeparts() {
        val radio = RadioFixture()
        val id = checkNotNull(tree("Current").id)
        val departed = CountDownLatch(1)
        val departures = AtomicInteger()
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
            radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) },
            depart = { departures.incrementAndGet(); departed.countDown() })
        try {
            f.settled()
            f.controller.activateProximity()
            runMainUntil("proximity active") { !f.controller.proximityPreparing }
            assertTrue(radio.controller.isSessionActive)
            // Recreated Activity after config change calls onForeground without prior onBackground: must stay active.
            f.controller.onForeground()
            runQueuedMainTasks()
            assertTrue(radio.controller.isSessionActive)
            assertEquals(0, departures.get())
            // Genuine backgrounding leaves and departs cleanly.
            f.controller.onBackground()
            assertFalse(radio.controller.isSessionActive)
            assertTrue(departed.await(5, TimeUnit.SECONDS))
            assertEquals(1, departures.get())
        } finally { f.controller.close() }
    }

    @Test fun proximityChannelsPreferActiveTextAndWorkspaceChangeClearsStatusNote() {
        val radio = RadioFixture()
        val base = tree("General")
        val general = base.categories.first().channels.first()
        val text = general.copy(id = "0192f3a4-5b6c-7d8e-9f01-23456789abd0", name = "PrOxImItY")
        val audio = general.copy(id = "0192f3a4-5b6c-7d8e-9f01-23456789abd1", kind = ChannelKind.AUDIO)
        val tree = base.copy(uncategorisedChannels = listOf(
            text.copy(lifecycle = WorkspaceChannelLifecycle.ARCHIVED), general, text, audio))
        val f = ChannelFixture(List(2) { ReadStep(profile(organisationA)) },
            listOf(ReadStep(WorkspaceOutcome.Loaded(tree)), ReadStep(WorkspaceOutcome.Loaded(tree.copy(id = organisationB)))), radio.controller)
        try {
            f.settled()
            assertEquals(text, f.controller.proximityTextChannel)
            radio.controller.statusNote = "Scoped note"
            f.controller.retryWorkspace()
            runMainUntil("new workspace") { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.id == organisationB }
            assertEquals("", radio.controller.statusNote)
        } finally { f.controller.close() }
    }

    @Test fun voluntaryRadioBootstrapUsesWorkspaceIdWithoutAutomaticallyStartingRadios() {
        val radio = RadioFixture()
        val actualWorkspace = checkNotNull(tree("Current").id)
        val material = ProximityBootstrap(actualWorkspace, "default", 2_000_000L, 1_800_000_900L, ByteArray(32) { 7 })
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, id -> requested.add(id); material })
        try {
            f.settled()
            assertTrue(requested.isEmpty())
            assertEquals(0, radio.starts)
            checkNotNull(f.controller.proximityConsentRequest()).complete()
            runMainUntil("voluntary bootstrap provisioned") { !f.controller.proximityPreparing }
            assertEquals(listOf(actualWorkspace), requested)
            assertEquals(actualWorkspace, radio.controller.organisationId)
            assertTrue(radio.controller.hasForegroundConsent)
            assertFalse(radio.controller.isSessionActive)
            assertEquals(0, radio.starts)
            assertTrue(material.epochMacKey.all { it == 0.toByte() })
            f.controller.onBackground()
            assertNull(radio.controller.organisationId)
            assertFalse(radio.controller.hasForegroundConsent)
        } finally { f.controller.close() }
    }

    @Test fun latePermissionAnswerCannotBootstrapAfterSignOut() {
        val radio = RadioFixture()
        val calls = AtomicInteger()
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, _ -> calls.incrementAndGet(); null })
        try {
            f.settled()
            val pending = checkNotNull(f.controller.proximityConsentRequest())
            f.controller.signOut()
            pending.complete()
            assertEquals(0, calls.get())
            assertNull(radio.controller.organisationId)
            assertEquals(0, radio.starts)
        } finally { f.controller.close() }
    }

    @Test fun heldBootstrapIsDiscardedAndWipedWhenAppBackgrounds() {
        val radio = RadioFixture()
        val actualWorkspace = checkNotNull(tree("Current").id)
        val material = ProximityBootstrap(actualWorkspace, "default", 2_000_000L, 1_800_000_900L, ByteArray(32) { 7 })
        val step = ReadStep<ProximityBootstrap?>(material, held = true)
        val script = ReadScript(listOf(step))
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, _ -> script.read() })
        try {
            f.settled()
            checkNotNull(f.controller.proximityConsentRequest()).complete()
            step.awaitEntered()
            f.controller.onBackground()
            releaseAndPublish(step)
            assertNull(radio.controller.organisationId)
            assertFalse(radio.controller.hasForegroundConsent)
            assertEquals(0, radio.starts)
            assertTrue(material.epochMacKey.all { it == 0.toByte() })
        } finally { step.release.countDown(); f.controller.close() }
    }

    @Test fun visiblePermissionDialogRestoresOnlyItsOriginalReceiptBeforeBootstrap() {
        val radio = RadioFixture().also { it.permissionsGranted = false }
        val actualWorkspace = checkNotNull(tree("Current").id)
        val calls = AtomicInteger()
        val material = ProximityBootstrap(actualWorkspace, "default", 2_000_000L, 1_800_000_900L, ByteArray(32) { 7 })
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, _ -> calls.incrementAndGet(); material })
        try {
            f.settled()
            val pending = checkNotNull(f.controller.proximityConsentRequest())
            assertTrue(pending.permissions.isNotEmpty())
            assertTrue(pending.pauseForDialog())
            assertNull(radio.controller.organisationId)
            assertFalse(radio.controller.isSessionActive)
            assertEquals(0, calls.get())
            radio.permissionsGranted = true
            assertTrue(pending.resumeAfterDialog())
            pending.complete()
            runMainUntil("permission dialog bootstrap") { !f.controller.proximityPreparing }
            assertEquals(1, calls.get())
            assertTrue(radio.controller.hasForegroundConsent)
            assertEquals(0, radio.starts)
            pending.complete()
            assertEquals(1, calls.get())
            assertTrue(material.epochMacKey.all { it == 0.toByte() })
        } finally { f.controller.close() }
    }

    @Test fun stoppedPermissionDialogCannotRestoreOrBootstrapItsReceipt() {
        val radio = RadioFixture().also { it.permissionsGranted = false }
        val calls = AtomicInteger()
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, _ -> calls.incrementAndGet(); null })
        try {
            f.settled()
            val pending = checkNotNull(f.controller.proximityConsentRequest())
            assertTrue(pending.pauseForDialog())
            pending.cancel()
            f.controller.onBackground()
            radio.permissionsGranted = true
            assertFalse(pending.resumeAfterDialog())
            pending.complete()
            assertEquals(0, calls.get())
            assertNull(radio.controller.organisationId)
            assertFalse(radio.controller.hasForegroundConsent)
            assertFalse(f.controller.workspace is WorkspaceViewState.Loaded)
        } finally { f.controller.close() }
    }

    @Test fun permissionDialogReceiptCannotSurviveSignOutWhilePaused() {
        val radio = RadioFixture().also { it.permissionsGranted = false }
        val calls = AtomicInteger()
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio.controller, { _, _ -> calls.incrementAndGet(); null })
        try {
            f.settled()
            val pending = checkNotNull(f.controller.proximityConsentRequest())
            assertTrue(pending.pauseForDialog())
            f.controller.signOut()
            radio.permissionsGranted = true
            assertFalse(pending.resumeAfterDialog())
            pending.complete()
            assertEquals(0, calls.get())
            assertNull(radio.controller.organisationId)
            assertFalse(radio.controller.hasForegroundConsent)
        } finally { f.controller.close() }
    }

    @Test fun thirtyMinuteVoluntarySessionSurvives900SecondEpochBoundaryViaAuthenticatedRebootstrap() {
        var now = 1_800_000_100L
        val ticks = mutableListOf<() -> Unit>()
        var starts = 0
        val ble = object : ProximityBleRadioDriver {
            override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
            override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { starts++ }
            override fun stopAll() { }
        }
        val nsd = object : ProximityNsdMdnsDriver {
            override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
            override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
            override fun stopAll() { }
        }
        val radioController = VoluntaryProximitySessionController(
            bleDriver = ble,
            nsdDriver = nsd,
            permissionChecker = RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { tick -> ticks.add(tick); AutoCloseable { } },
            clockUnixSeconds = { now },
        )
        val actualWorkspace = checkNotNull(tree("Current").id)
        val bootstrapCalls = AtomicInteger()
        val f = ChannelFixture(
            meSteps = listOf(ReadStep<MeOutcome>(profile(organisationA))),
            channelSteps = listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio = radioController,
            fetchProximity = { _, id ->
                val seq = bootstrapCalls.incrementAndGet()
                val epoch = now / 900L
                val expiresAt = (epoch + 1L) * 900L
                ProximityBootstrap(id, "default", epoch, expiresAt, ByteArray(32) { (seq + 10).toByte() })
            },
            clockUnixSeconds = { now },
        )
        try {
            f.settled()
            checkNotNull(f.controller.proximityConsentRequest()).complete()
            runMainUntil("initial bootstrap provisioned") { !f.controller.proximityPreparing }
            assertEquals(1, bootstrapCalls.get())

            // Start a 30-minute (1,800s) session at t = 1,800,000,100 -> consent deadline = 1,800,001,900.
            radioController.selectedDuration = io.kodera.android.proximity.ProximitySessionDuration.MINUTES_30
            radioController.startVoluntarySession(now)
            val originalDeadline = checkNotNull(radioController.expiresAtUnixSeconds)
            assertEquals(1_800_001_900L, originalDeadline)
            assertTrue(radioController.isSessionActive)
            assertEquals(1, starts)

            // Cross the first 900s epoch-lease boundary (t = 1,800,000,900): triggers authenticated rebootstrap!
            now = 1_800_000_900L
            ticks.last().invoke()
            runMainUntil("epoch 1 rebootstrap settled") { bootstrapCalls.get() == 2 && !f.controller.proximityPreparing }
            assertTrue(radioController.isSessionActive)
            assertEquals(originalDeadline, radioController.expiresAtUnixSeconds)
            assertEquals(2, starts)

            // Cross the second 900s epoch-lease boundary (t = 1,800,001,800 < 1,800,001,900): renews again without extending deadline!
            now = 1_800_001_800L
            ticks.last().invoke()
            runMainUntil("epoch 2 rebootstrap settled") { bootstrapCalls.get() == 3 && !f.controller.proximityPreparing }
            assertTrue(radioController.isSessionActive)
            assertEquals(originalDeadline, radioController.expiresAtUnixSeconds)
            assertEquals(3, starts)

            // Reach the 30-minute user consent deadline (t = 1,800,001,900): stops cleanly with zero extra rebootstrap calls.
            now = originalDeadline
            ticks.last().invoke()
            runQueuedMainTasks()
            assertFalse(radioController.isSessionActive)
            assertFalse(radioController.hasForegroundConsent)
            assertNull(radioController.organisationId)
            assertEquals(3, bootstrapCalls.get())
            assertEquals(actualWorkspace, checkNotNull((f.controller.workspace as WorkspaceViewState.Loaded).snapshot.id))
        } finally {
            f.controller.close()
        }
    }

    @Test fun activityRecreationDuringPermissionDialogPreservesConsentAndActivatesProximity() {
        val radio = RadioFixture().apply { permissionsGranted = false }
        val id = checkNotNull(tree("Current").id)
        val presenter1 = io.kodera.android.auth.AuthorizationPresenter { false }
        val presenter2 = io.kodera.android.auth.AuthorizationPresenter { false }
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("Current"))),
            radio.controller, { _, _ -> ProximityBootstrap(id, "default", 2_000_000, 1_800_000_900, ByteArray(32) { 7 }) })
        try {
            f.settled()
            f.controller.attachPresenter(presenter1)
            var launchedPermissions: Array<String>? = null
            f.controller.activateProximityWithPermissionCheck { perms -> launchedPermissions = perms; true }
            assertTrue(launchedPermissions != null)
            // The OS permission dialog pauses the Activity cleanly, then rotation recreates it without cancelling consent.
            f.controller.pauseMainActivity(isChangingConfigurations = false)
            var secondLaunchCalled = false
            f.controller.requestProximityPermissionFlow(activateAfter = false) { secondLaunchCalled = true; true }
            assertFalse(secondLaunchCalled)
            f.controller.pauseMainActivity(isChangingConfigurations = true)
            f.controller.stopMainActivity(isChangingConfigurations = true)
            f.controller.destroyMainActivity(isChangingConfigurations = true, presenter1)
            // User grants permissions; recreated Activity attaches, receives result, resumes and completes.
            radio.permissionsGranted = true
            f.controller.attachPresenter(presenter2)
            f.controller.onProximityPermissionResult()
            f.controller.resumeMainActivity()
            f.controller.completeProximityPermissionWhenResumed()
            runMainUntil("recreated activity activated proximity") { !f.controller.proximityPreparing && radio.controller.isSessionActive }
            assertTrue(radio.controller.isSessionActive)
            assertEquals(1, radio.starts)
        } finally { f.controller.close() }
    }

    @Test fun leavingWaitsForInFlightRebootstrapCheckInBeforeDeparting() {
        val now = java.util.concurrent.atomic.AtomicLong(1_800_000_100L)
        val ticks = mutableListOf<() -> Unit>()
        val renewalEntered = CountDownLatch(1)
        val releaseRenewal = CountDownLatch(1)
        val departed = CountDownLatch(1)
        val checkIns = AtomicInteger()
        val radioController = VoluntaryProximitySessionController(
            bleDriver = object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { }
                override fun stopAll() { }
            },
            nsdDriver = object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
                override fun stopAll() { }
            },
            permissionChecker = RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { tick -> ticks.add(tick); AutoCloseable { } },
            clockUnixSeconds = now::get,
        )
        val f = ChannelFixture(
            meSteps = listOf(ReadStep(profile(organisationA))),
            channelSteps = listOf(ReadStep(loaded("Current"))),
            radio = radioController,
            fetchProximity = { _, id ->
                val epoch = now.get() / 900L
                ProximityBootstrap(id, "default", epoch, (epoch + 1L) * 900L, ByteArray(32) { 31 })
            },
            clockUnixSeconds = now::get,
            checkIn = { workspace, ttl, note ->
                if (checkIns.incrementAndGet() == 2) {
                    renewalEntered.countDown()
                    releaseRenewal.await(5, TimeUnit.SECONDS)
                }
                ProximityCheckInReceipt(workspace, "default", "prox-self", note, "0123456789abcdef",
                    now.get() / 900L, ttl, now.get() + ttl, false)
            },
            depart = { departed.countDown() },
        )
        try {
            f.settled()
            radioController.selectedDuration = io.kodera.android.proximity.ProximitySessionDuration.MINUTES_30
            f.controller.activateProximity()
            runMainUntil("initial check-in") { checkIns.get() == 1 && !f.controller.proximityPreparing }
            now.set(1_800_000_900L)
            ticks.last().invoke()
            runMainUntil("renewal check-in entered") { renewalEntered.count == 0L }
            f.controller.leaveProximitySession()
            assertFalse(departed.await(150, TimeUnit.MILLISECONDS))
            releaseRenewal.countDown()
            assertTrue(departed.await(5, TimeUnit.SECONDS))
        } finally { releaseRenewal.countDown(); f.controller.close() }
    }

    @Test fun finalEpochRebootstrapUnder60SecondsCompletesWithoutFailingOrExtendingConsent() {
        val now = java.util.concurrent.atomic.AtomicLong(1_800_000_030L)
        val ticks = mutableListOf<() -> Unit>()
        val bootstrapCalls = AtomicInteger()
        val checkIns = AtomicInteger()
        val departed = CountDownLatch(1)
        val radioController = VoluntaryProximitySessionController(
            bleDriver = object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { }
                override fun stopAll() { }
            },
            nsdDriver = object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
                override fun stopAll() { }
            },
            permissionChecker = RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { tick -> ticks.add(tick); AutoCloseable { } },
            clockUnixSeconds = now::get,
        )
        val f = ChannelFixture(
            meSteps = listOf(ReadStep(profile(organisationA))),
            channelSteps = listOf(ReadStep(loaded("Current"))),
            radio = radioController,
            fetchProximity = { _, id ->
                bootstrapCalls.incrementAndGet()
                val epoch = now.get() / 900L
                ProximityBootstrap(id, "default", epoch, (epoch + 1L) * 900L, ByteArray(32) { 41 })
            },
            clockUnixSeconds = now::get,
            checkIn = { workspace, ttl, note ->
                checkIns.incrementAndGet()
                ProximityCheckInReceipt(workspace, "default", "prox-self", note, "0123456789abcdef",
                    now.get() / 900L, ttl, now.get() + ttl, false)
            },
            depart = { departed.countDown() },
        )
        try {
            f.settled()
            // 15-minute session started 30s into an epoch -> deadline = 1_800_000_930 (30s left at 1_800_000_900).
            radioController.selectedDuration = io.kodera.android.proximity.ProximitySessionDuration.MINUTES_15
            f.controller.activateProximity()
            runMainUntil("initial 15m check-in") { checkIns.get() == 1 && !f.controller.proximityPreparing }
            now.set(1_800_000_900L)
            ticks.last().invoke()
            runMainUntil("under-60s rebootstrap finished") { bootstrapCalls.get() == 2 && !f.controller.proximityPreparing }
            assertEquals(1, checkIns.get())
            assertTrue(radioController.isSessionActive)
            assertEquals(1_800_000_930L, radioController.expiresAtUnixSeconds)
            assertNull(f.controller.proximityMessage)
            // At the exact 15m deadline, consent expires immediately without an extra rebootstrap.
            now.set(1_800_000_930L)
            ticks.last().invoke()
            runQueuedMainTasks()
            assertFalse(radioController.isSessionActive)
            assertTrue(f.controller.canActivateProximity)
            assertFalse(departed.await(150, TimeUnit.MILLISECONDS))
            // Immediate re-activation after consent expiry starts a fresh session rather than silently no-oping.
            f.controller.activateProximity()
            runMainUntil("reactivated after expiry") { checkIns.get() == 2 && radioController.isSessionActive }
        } finally { f.controller.close() }
    }

    @Test fun heldBootstrapExpiringPastConsentDeadlineEndsQuietlyWithoutError() {
        val now = java.util.concurrent.atomic.AtomicLong(1_800_000_001L)
        val ticks = mutableListOf<() -> Unit>()
        val renewalEntered = CountDownLatch(1)
        val releaseRenewal = CountDownLatch(1)
        val bootstrapCalls = AtomicInteger()
        val radioController = VoluntaryProximitySessionController(
            bleDriver = object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { }
                override fun stopAll() { }
            },
            nsdDriver = object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
                override fun stopAll() { }
            },
            permissionChecker = RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { tick -> ticks.add(tick); AutoCloseable { } },
            clockUnixSeconds = now::get,
        )
        val f = ChannelFixture(
            meSteps = listOf(ReadStep(profile(organisationA))),
            channelSteps = listOf(ReadStep(loaded("Current"))),
            radio = radioController,
            fetchProximity = { _, id ->
                if (bootstrapCalls.incrementAndGet() == 2) {
                    renewalEntered.countDown()
                    releaseRenewal.await(5, TimeUnit.SECONDS)
                }
                val epoch = now.get() / 900L
                ProximityBootstrap(id, "default", epoch, (epoch + 1L) * 900L, ByteArray(32) { 51 })
            },
            clockUnixSeconds = now::get,
        )
        try {
            f.settled()
            // 15-minute session started at 1s -> deadline = 1_800_000_901; boundary at 900s has only 1s remaining.
            radioController.selectedDuration = io.kodera.android.proximity.ProximitySessionDuration.MINUTES_15
            f.controller.activateProximity()
            runMainUntil("initial 15m check-in") { bootstrapCalls.get() == 1 && !f.controller.proximityPreparing }
            now.set(1_800_000_900L)
            ticks.last().invoke()
            runMainUntil("renewal bootstrap entered") { renewalEntered.count == 0L }
            // Deadline passes while bootstrap fetch is in flight; completing it ends quietly without an error banner.
            now.set(1_800_000_902L)
            releaseRenewal.countDown()
            runMainUntil("expired rebootstrap settled") { !f.controller.proximityPreparing }
            assertFalse(radioController.isSessionActive)
            assertNull(f.controller.proximityMessage)
        } finally { releaseRenewal.countDown(); f.controller.close() }
    }

    @Test fun activeSessionRebootstrapReChecksInNewEpochTokenWithBroker() {
        var now = 1_800_000_100L
        val ticks = mutableListOf<() -> Unit>()
        val tokens = java.util.Collections.synchronizedList(mutableListOf<String>())
        val departed = CountDownLatch(1)
        val ble = object : ProximityBleRadioDriver {
            override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
            override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) { }
            override fun stopAll() { }
        }
        val nsd = object : ProximityNsdMdnsDriver {
            override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
            override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) { }
            override fun stopAll() { }
        }
        val radioController = VoluntaryProximitySessionController(
            bleDriver = ble,
            nsdDriver = nsd,
            permissionChecker = RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { tick -> ticks.add(tick); AutoCloseable { } },
            clockUnixSeconds = { now },
        )
        val bootstrapCalls = AtomicInteger()
        val f = ChannelFixture(
            meSteps = listOf(ReadStep<MeOutcome>(profile(organisationA))),
            channelSteps = listOf(ReadStep<WorkspaceOutcome>(loaded("Current"))),
            radio = radioController,
            fetchProximity = { _, id ->
                val seq = bootstrapCalls.incrementAndGet()
                val epoch = now / 900L
                ProximityBootstrap(id, "default", epoch, (epoch + 1L) * 900L, ByteArray(32) { (seq + 20).toByte() })
            },
            clockUnixSeconds = { now },
            onCheckInToken = { token -> tokens.add(token) },
            depart = { departed.countDown() },
        )
        try {
            f.settled()
            radioController.selectedDuration = io.kodera.android.proximity.ProximitySessionDuration.MINUTES_30
            f.controller.activateProximity()
            runMainUntil("initial check-in settled") { tokens.size == 1 && !f.controller.proximityPreparing }
            now = 1_800_000_900L
            ticks.last().invoke()
            runMainUntil("epoch rotation re-checkin settled") { tokens.size == 2 && !f.controller.proximityPreparing }
            assertEquals(2, bootstrapCalls.get())
            assertEquals(2, tokens.toSet().size)
            assertTrue(radioController.isSessionActive)
            f.controller.leaveProximitySession()
            assertTrue(departed.await(5, TimeUnit.SECONDS))
        } finally {
            f.controller.close()
        }
    }

    /** Runs the actual queued old publication callback, not merely a wait for a fixture to return. */
    private fun releaseAndPublish(step: ReadStep<*>) {
        runQueuedMainTasks()
        step.release.countDown()
        check(step.publicationQueued.await(5, TimeUnit.SECONDS)) { "old publication callback was never queued" }
        // Drain all queued work, including this known-present publication, before asserting.
        runQueuedMainTasks()
    }

    @Test fun slowRetrySupersedesEitherReadAndDropsItsLateAnswer() {
        for (holdMember in listOf(true, false)) {
            val oldMe = ReadStep<MeOutcome>(profile(organisationB), held = holdMember)
            val oldWorkspace = ReadStep(loaded("Abandoned"), held = true)
            val f = ChannelFixture(
                if (holdMember) listOf(oldMe, ReadStep(profile(organisationA)))
                else List(2) { ReadStep<MeOutcome>(profile(organisationA)) },
                if (holdMember) listOf(ReadStep(loaded("Fresh")))
                else listOf(oldWorkspace, ReadStep(loaded("Fresh"))))
            try {
                val abandoned = if (holdMember) oldMe else oldWorkspace
                if (!holdMember) runMainUntil("workspace in flight") { f.controller.workspace == WorkspaceViewState.Loading }
                abandoned.awaitEntered()
                assertEquals(R.string.session_retry,
                    blockingViewState(f.controller.member, f.controller.workspace, 5_000L).action)
                val attempt = f.controller.readAttemptId
                f.controller.retryMember()
                assertTrue(f.controller.readAttemptId > attempt)
                f.settled()
                assertEquals(2, f.me.calls.get())
                assertEquals("Fresh", f.label())
                releaseAndPublish(abandoned)
                assertEquals("Fresh", f.label())
                assertEquals(organisationA, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            } finally { oldMe.release.countDown(); oldWorkspace.release.countDown(); f.controller.close() }
        }
    }

    @Test fun selectingOrganisationImmediatelyClearsShellAndConversation() {
        val next = ReadStep<MeOutcome>(profile(organisationB), held = true)
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), next),
            listOf(ReadStep(loaded("General")), ReadStep(loaded("Other", organisationB))))
        try {
            f.settled()
            f.controller.openChannel(tree("General").categories.first().channels.first(), organisationA)
            assertTrue(f.controller.activeConversation != null)
            f.controller.selectOrganisation(organisationB)
            assertNull(f.controller.activeConversation)
            assertNull(shellPresentation(f.controller.member, f.controller.workspace))
            next.awaitEntered()
            releaseAndPublish(next); f.settled()
            assertEquals("Other", f.label())
        } finally { next.release.countDown(); f.controller.close() }
    }

    @Test fun memberOrganisationChangeDropsRetainedShellBeforeWorkspaceAnswers() {
        val next = ReadStep(loaded("Other", organisationB), held = true)
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(profile(organisationB))),
            listOf(ReadStep(loaded("General")), next))
        try {
            f.settled(); f.controller.retryWorkspace()
            runMainUntil("new organisation workspace") { f.channels.calls.get() == 2 }
            assertNull(shellPresentation(f.controller.member, f.controller.workspace))
            next.awaitEntered(); releaseAndPublish(next); f.settled()
            assertEquals("Other", f.label())
        } finally { next.release.countDown(); f.controller.close() }
    }

    @Test fun coreUnavailableRetainsOnlyDisplayAndRefusesChannelActions() {
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(MeOutcome.Unavailable(MeFailure.ServiceUnavailable))),
            listOf(ReadStep(loaded("General"))))
        try {
            f.settled(); f.controller.retryWorkspace()
            runMainUntil("member unavailable") { f.controller.member == MemberState.CoreUnavailable }
            val retained = requireNotNull(shellPresentation(f.controller.member, f.controller.workspace))
            assertEquals("General", retained.workspace.snapshot.categories.first().channels.first().name)
            assertTrue(f.controller.workspace is WorkspaceViewState.Unavailable)
            f.controller.openChannel(tree("General").categories.first().channels.first(), organisationA)
            assertNull(f.controller.activeConversation)
            assertNull(f.controller.proximityTextChannel)
        } finally { f.controller.close() }
    }

    @Test fun staleChannelIsRefusedAfterFreshSnapshotRemovesIt() {
        val fresh = tree("Other").copy(categories = emptyList())
        val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) },
            listOf(ReadStep(loaded("General")), ReadStep(WorkspaceOutcome.Loaded(fresh))))
        try {
            f.settled()
            val stale = tree("General").categories.first().channels.first()
            f.controller.openChannel(stale, organisationA)
            assertTrue(f.controller.activeConversation != null)
            f.controller.retryWorkspace(); f.settled()
            assertNull(f.controller.activeConversation)
            f.controller.openChannel(stale, organisationA)
            assertNull(f.controller.activeConversation)
        } finally { f.controller.close() }
    }

    @Test fun initialOrganisationDoesNotReplaceTheSessionFailedSendStore() {
        val first = ReadStep<MeOutcome>(profile(organisationA), held = true)
        val f = ChannelFixture(listOf(first), listOf(ReadStep(loaded("General"))))
        try {
            first.awaitEntered()
            val store = f.controller.failedSendStore
            releaseAndPublish(first); f.settled()
            assertSame(store, f.controller.failedSendStore)
        } finally { first.release.countDown(); f.controller.close() }
    }

    @Test fun wrongOrganisationWorkspaceResponseFailsClosedAfterShellWasVisible() {
        val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) },
            listOf(ReadStep(loaded("General")), ReadStep(loaded("Wrong", organisationB))))
        try {
            f.settled(); f.controller.retryWorkspace(); f.settled()
            assertNull(shellPresentation(f.controller.member, f.controller.workspace))
            assertEquals(WorkspaceViewState.Unavailable(R.string.workspace_invalid_response), f.controller.workspace)
        } finally { f.controller.close() }
    }

    @Test fun terminalAnswersRemoveTheRetainedShellAndTransientFailuresKeepIt() {
        val outcomes = listOf(
            WorkspaceOutcome.Unavailable(WorkspaceFailure.Forbidden),
            WorkspaceOutcome.Unavailable(WorkspaceFailure.NotFound),
            WorkspaceOutcome.Loaded(tree("Private").copy(state = WorkspaceState.NOT_INITIALISED)),
            WorkspaceOutcome.Unavailable(WorkspaceFailure.ServiceUnavailable),
            WorkspaceOutcome.Loaded(tree("Fresh pending").copy(setup = WorkspaceSetup(WorkspaceSetupState.PENDING, null))),
            WorkspaceOutcome.Loaded(tree("Fresh running").copy(setup = WorkspaceSetup(WorkspaceSetupState.RUNNING, null))),
            WorkspaceOutcome.Loaded(tree("Fresh failed").copy(setup = WorkspaceSetup(WorkspaceSetupState.FAILED, null))),
        )
        for ((index, outcome) in outcomes.withIndex()) {
            val f = ChannelFixture(List(2) { ReadStep(profile(organisationA)) },
                listOf(ReadStep(loaded("First")), ReadStep(outcome)))
            try {
                f.settled(); f.controller.retryWorkspace()
                runMainUntil("answer") { f.channels.calls.get() == 2 && f.controller.workspace !is WorkspaceViewState.Rereading }
                val shown = shellPresentation(f.controller.member, f.controller.workspace)
                assertEquals(index >= 3, shown != null)
                if (index < 2) assertEquals(blockingCases().getValue("no-workspace"),
                    blockingViewState(f.controller.member, f.controller.workspace, 0L))
                if (index >= 4) {
                    assertEquals((outcome as WorkspaceOutcome.Loaded).workspace.categories, shown!!.workspace.snapshot.categories)
                }
            } finally { f.controller.close() }
        }
    }

    @Test fun member403RemovesShellAndNamedProximityHasNoFallback() {
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(MeOutcome.Unavailable(MeFailure.Forbidden))),
            listOf(ReadStep(loaded("General"))))
        try {
            f.settled()
            assertNull(f.controller.proximityTextChannel)
            f.controller.openProximityChannel()
            assertNull(f.controller.activeConversation)
            f.controller.onBackground(); f.controller.onForeground()
            runMainUntil("403") { f.controller.member == MemberState.NoOrganisationYet }
            assertNull(shellPresentation(f.controller.member, f.controller.workspace))
            assertNull(f.controller.activeConversation)
        } finally { f.controller.close() }
    }

    @Test fun testEachSignedInForegroundEntryRevalidatesMeBeforeWorkspace() {
        val secondMe = ReadStep<MeOutcome>(profile(organisationA), held = true)
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), secondMe),
            listOf(ReadStep(loaded("First")), ReadStep(loaded("Second"))))
        f.settled()
        f.controller.onForeground()
        assertEquals(1, f.me.calls.get())
        val beforeBackground = f.controller.readAttemptId
        f.controller.onBackground()
        assertTrue(f.controller.readAttemptId > beforeBackground)
        val beforeForeground = f.controller.readAttemptId
        assertTrue(f.controller.workspace is WorkspaceViewState.Rereading)
        f.controller.onForeground()
        assertEquals(MemberState.Loading, f.controller.member)
        assertTrue(f.controller.readAttemptId > beforeForeground)
        assertTrue(f.controller.workspace is WorkspaceViewState.Rereading)
        val retained = requireNotNull(shellPresentation(f.controller.member, f.controller.workspace))
        assertEquals("First", retained.workspace.snapshot.categories.first().channels.first().name)
        f.controller.openChannel(retained.workspace.snapshot.categories.first().channels.first(), organisationA)
        assertNull(f.controller.activeConversation)
        assertNull(f.controller.proximityTextChannel)
        secondMe.awaitEntered()
        assertEquals(1, f.channels.calls.get())
        secondMe.release.countDown()
        f.settled()
        assertEquals("Second", f.label())
        assertEquals(2, f.me.calls.get())
        assertEquals(listOf(organisationA, organisationA), f.requestedIds)
        f.controller.close()
    }

    @Test fun testForegroundAndRetryWhileLoadingDoNotQueueAnotherRead() {
        val me = ReadStep<MeOutcome>(profile(organisationA), held = true)
        val channel = ReadStep(loaded("Current"), held = true)
        val f = ChannelFixture(listOf(me), listOf(channel))
        me.awaitEntered()
        repeat(3) { f.controller.onForeground(); f.controller.retryWorkspace(); f.controller.reloadMember(); f.controller.checkMemberAgain() }
        me.release.countDown()
        runMainUntil("workspace started") { f.controller.workspace == WorkspaceViewState.Loading }
        channel.awaitEntered()
        repeat(3) { f.controller.onForeground(); f.controller.retryWorkspace(); f.controller.reloadMember() }
        channel.release.countDown()
        f.settled()
        runQueuedMainTasks()
        assertEquals(1, f.me.calls.get())
        assertEquals(1, f.channels.calls.get())
        assertEquals("Current", f.label())
        f.controller.close()
    }

    @Test fun testRefusalWaitsForExplicitRetryOrANewForegroundEntry() {
        val refusal: WorkspaceOutcome = WorkspaceOutcome.Unavailable(WorkspaceFailure.Forbidden)
        val f = ChannelFixture(List(3) { ReadStep<MeOutcome>(profile(organisationA)) }, List(3) { ReadStep(refusal) })
        f.settled()
        runQueuedMainTasks()
        f.controller.onForeground()
        assertEquals(1, f.me.calls.get())
        assertEquals(1, f.channels.calls.get())
        f.controller.retryWorkspace()
        f.settled()
        assertEquals(2, f.me.calls.get())
        assertEquals(2, f.channels.calls.get())
        f.controller.onBackground(); f.controller.onForeground()
        f.settled()
        assertEquals(3, f.me.calls.get())
        assertEquals(3, f.channels.calls.get())
        assertTrue(f.controller.phase is SessionPhase.SignedIn)
        assertEquals(0, f.browser.revocations.get())
        f.controller.close()
    }

    @Test fun testBackgroundAndCloseInvalidatePendingPublication() {
        for (close in listOf(false, true)) {
            val old = ReadStep(loaded("Must disappear"), held = true)
            val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) },
                listOf(old, ReadStep(loaded("Foreground"))))
            runMainUntil("loading before departure") { f.controller.workspace == WorkspaceViewState.Loading }
            old.awaitEntered()
            if (close) f.controller.close() else f.controller.onBackground()
            releaseAndPublish(old)
            assertEquals(WorkspaceViewState.Hidden, f.controller.workspace)
            f.controller.onForeground()
            if (close) {
                f.controller.retryWorkspace(); f.controller.reloadMember()
                assertEquals(1, f.me.calls.get())
                assertEquals(1, f.channels.calls.get())
            } else {
                f.settled()
                assertEquals("Foreground", f.label())
                assertEquals(2, f.me.calls.get())
            }
            f.controller.close()
        }
    }

    @Test fun testOnlyOneMatchingMembershipCanStartWorkspace() {
        for (ids in listOf(emptyList(), listOf(organisationA, organisationB), listOf(organisationA))) {
            val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(*ids.toTypedArray()))), listOf(ReadStep(loaded("Matched"))))
            f.settled()
            assertEquals(if (ids.size == 1) 1 else 0, f.channels.calls.get())
            if (ids.size != 1) {
                assertEquals(MemberState.Loaded("Synthetic Member", null), f.controller.member)
                assertEquals(WorkspaceViewState.TargetUnavailable, f.controller.workspace)
                assertEquals(blockingCases().getValue("unavailable"),
                    blockingViewState(f.controller.member, f.controller.workspace, 0L))
            } else assertEquals(listOf(organisationA), f.requestedIds)
            f.controller.close()
        }
        val unrelated = profile(organisationB).profile.organisations.first().copy(realm = "other-realm")
        val matched = profile(organisationA)
        val mixed = matched.copy(profile = matched.profile.copy(organisations = listOf(unrelated) + matched.profile.organisations))
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(mixed)), listOf(ReadStep(loaded("Matched"))))
        f.settled()
        assertEquals(listOf(organisationA), f.requestedIds)
        f.controller.close()
    }

    @Test fun testOldOrganisationAnswerCannotOverwriteRevalidatedTarget() {
        val old = ReadStep(loaded("Old organisation"), held = true)
        val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA)), ReadStep<MeOutcome>(profile(organisationB))),
            listOf(old, ReadStep(loaded("New organisation", organisationB))))
        runMainUntil("old read held") { f.controller.workspace == WorkspaceViewState.Loading }
        old.awaitEntered()
        f.controller.onBackground(); f.controller.onForeground()
        f.settled()
        releaseAndPublish(old)
        assertEquals("New organisation", f.label())
        assertEquals(listOf(organisationA, organisationB), f.requestedIds)
        assertEquals(2, f.channels.calls.get())
        f.controller.close()
    }

    /** Can occur only after the old name actually crossed the completed publication callback. */
    private class OldGenerationPublishedAfterNewGeneration(cause: AssertionError) :
        AssertionError("Old generation replaced New generation", cause)

    @Test fun testSameRealmOldWorkspaceAnswerCannotReplaceNewGeneration() {
        val old = ReadStep(loaded("Old generation"), held = true)
        val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) }, listOf(old, ReadStep(loaded("New generation"))))
        runMainUntil("old read held") { f.controller.workspace == WorkspaceViewState.Loading }
        old.awaitEntered()
        val oldSession = f.controller.phase
        val first = f.controller.coreRequester
        f.reenter()
        assertEquals(oldSession, f.controller.phase)
        assertNotSame(first, f.controller.coreRequester)
        f.settled()
        assertEquals("New generation", f.label())
        releaseAndPublish(old)
        assertTrue(f.service.isSignedIn)
        val observed = f.label()
        try {
            assertEquals("Old generation must not overwrite New generation", "New generation", observed)
        } catch (failure: AssertionError) {
            if (observed == "Old generation") throw OldGenerationPublishedAfterNewGeneration(failure)
            throw failure
        }
        assertEquals(2, f.channels.calls.get())
        f.controller.close()
    }

    @Test fun testOldMeAnswerCannotStartWorkspaceForANewGeneration() {
        val old = ReadStep<MeOutcome>(profile(organisationB), held = true)
        val f = ChannelFixture(listOf(old, ReadStep<MeOutcome>(profile(organisationA))), listOf(ReadStep(loaded("Current"))))
        old.awaitEntered()
        f.reenter()
        f.settled()
        releaseAndPublish(old)
        assertEquals("Current", f.label())
        assertEquals(listOf(organisationA), f.requestedIds)
        assertEquals(1, f.channels.calls.get())
        f.controller.close()
    }

    @Test fun testSignOutReplacementAndEndedSessionClearWorkspace() {
        for (transition in listOf("sign-out", "replace", "ended")) for (held in listOf(false, true)) {
            val answer = ReadStep(loaded("Former"), held = held)
            val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))), listOf(answer))
            runMainUntil("read started") { f.controller.workspace != WorkspaceViewState.Hidden }
            answer.awaitEntered()
            if (!held) f.settled()
            val first = checkNotNull(f.controller.coreRequester)
            when (transition) {
                "sign-out" -> f.controller.signOut()
                "ended" -> { workers.submit { f.service.signOut() }.get(5, TimeUnit.SECONDS); runQueuedMainTasks() }
                else -> {
                    val replacing = workers.submit<Unit> { f.service.signIn(issuer); Unit }
                    f.browser.awaitOpened()
                    runQueuedMainTasks()
                    assertTrue("replacement must not fabricate sign-out", f.controller.phase is SessionPhase.SignedIn)
                    assertTrue(f.browser.answer("replacement"))
                    replacing.get(5, TimeUnit.SECONDS)
                }
            }
            assertEquals(WorkspaceViewState.Hidden, f.controller.workspace)
            assertTrue(first.isClosed)
            if (held) releaseAndPublish(answer)
            assertEquals(WorkspaceViewState.Hidden, f.controller.workspace)
            if (transition != "replace") assertEquals(SessionPhase.SignedOut, f.controller.phase)
            f.controller.close()
        }
    }

    @Test fun testWorkspaceOutcomesPreserveMemberAndSessionSemantics() {
        val cases: List<Pair<WorkspaceFailure, Int>> = listOf(WorkspaceFailure.Forbidden to R.string.workspace_unavailable,
            WorkspaceFailure.NotFound to R.string.workspace_unavailable,
            WorkspaceFailure.ProtocolViolation to R.string.workspace_invalid_response,
            WorkspaceFailure.ServiceUnavailable to R.string.workspace_service_unavailable,
            WorkspaceFailure.IdentityUnavailable to R.string.workspace_service_unavailable) +
            TransportFailure.entries.map { WorkspaceFailure.Transport(it) to R.string.workspace_connection_unavailable }
        for ((failure, message) in cases) {
            val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) },
                listOf(ReadStep(loaded("Previously visible")), ReadStep<WorkspaceOutcome>(WorkspaceOutcome.Unavailable(failure))))
            f.settled()
            assertEquals("Previously visible", f.label())
            f.controller.onBackground(); f.controller.onForeground()
            assertTrue(f.controller.workspace is WorkspaceViewState.Rereading)
            f.settled()
            assertEquals(message, (f.controller.workspace as WorkspaceViewState.Unavailable).message)
            assertEquals(failure != WorkspaceFailure.Forbidden && failure != WorkspaceFailure.NotFound,
                shellPresentation(f.controller.member, f.controller.workspace) != null)
            assertTrue(f.controller.member is MemberState.Loaded)
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertEquals(0, f.browser.revocations.get())
            assertEquals(2, f.channels.calls.get())
            f.controller.close()
        }
        val current = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))),
            listOf(ReadStep<WorkspaceOutcome>(WorkspaceOutcome.SignedOut)))
        current.settled()
        assertEquals(WorkspaceViewState.Unavailable(R.string.workspace_service_unavailable), current.controller.workspace)
        assertTrue(current.controller.phase is SessionPhase.SignedIn)
        current.controller.close()
        // A stale signed-out answer cannot sign out a newer, otherwise identical session.
        val old = ReadStep<WorkspaceOutcome>(WorkspaceOutcome.SignedOut, held = true)
        val f = ChannelFixture(List(2) { ReadStep<MeOutcome>(profile(organisationA)) }, listOf(old, ReadStep(loaded("Survivor"))))
        runMainUntil("signed-out answer held") { f.controller.workspace == WorkspaceViewState.Loading }
        old.awaitEntered(); f.reenter(); f.settled(); releaseAndPublish(old)
        assertEquals("Survivor", f.label())
        assertTrue(f.controller.phase is SessionPhase.SignedIn)
        f.controller.close()
    }

    @Test fun testWorkspaceMetadataStatesRetainOrderWithoutActions() {
        val base = tree("First")
        val second = base.categories.first().channels.first().copy(name = "Second", roomState = ChannelRoomState.FAILED)
        val ordered = base.copy(uncategorisedChannels = listOf(second))
        val snapshots = listOf(ordered, base.copy(categories = emptyList()), base.copy(
            state = WorkspaceState.NOT_INITIALISED, id = null, categories = emptyList())) +
            WorkspaceSetupState.entries.map { base.copy(setup = WorkspaceSetup(it, null)) }
        for (snapshot in snapshots) {
            val f = ChannelFixture(listOf(ReadStep<MeOutcome>(profile(organisationA))),
                listOf(ReadStep<WorkspaceOutcome>(WorkspaceOutcome.Loaded(snapshot))))
            f.settled()
            assertEquals(snapshot, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot)
            f.controller.close()
        }
        assertNull(workspaceRoomLabel(ChannelRoomState.READY))
        assertEquals(R.string.workspace_room_pending, workspaceRoomLabel(ChannelRoomState.PENDING))
        assertEquals(R.string.workspace_room_failed, workspaceRoomLabel(ChannelRoomState.FAILED))
    }

    @Test fun testWorkspaceUsesOnlyTheCurrentSessionsSharedRequester() {
        val f = ChannelFixture(List(3) { ReadStep<MeOutcome>(profile(organisationA)) },
            List(3) { ReadStep(loaded("Current")) })
        f.settled()
        val requester = f.controller.coreRequester
        f.controller.retryWorkspace(); f.settled()
        assertSame(requester, f.controller.coreRequester)
        assertSame(f.clients[0], f.clients[1])
        f.reenter(); f.settled()
        assertNotSame(requester, f.controller.coreRequester)
        assertNotSame(f.clients[0], f.clients[2])
        assertTrue(checkNotNull(requester).isClosed)
        f.controller.signOut()
        f.controller.retryWorkspace(); f.controller.onForeground()
        assertEquals(3, f.channels.calls.get())
        f.controller.close()
    }
    private fun seedFailedSend(controller: SessionController, organisationId: String = organisationA): FailedSendStore {
        val store = controller.failedSendStore
        val channel = tree("General").categories.first().channels.first()
        val conversation = ChannelConversationController(
            ChannelConversationScope(organisationId, channel.id, channel.name, "", ChannelKind.TEXT, ChannelRoomState.READY, false),
            transport = ConversationCallTransport().apply { sendFailure = io.kodera.android.client.MatrixClientError.TRANSPORT },
            failedSendStore = store,
        )
        conversation.bootstrap()
        conversation.updateComposerText("Unsent private message")
        conversation.sendComposerMessage()
        conversation.clear()
        assertEquals(1, store.entries(organisationId, channel.id).size)
        return store
    }

    private fun assertFailedStoreEmpty(store: FailedSendStore) {
        assertTrue(store.entries(organisationA, tree("General").categories.first().channels.first().id).isEmpty())
    }

    @Test fun failedSendsSurviveSameOwnerRenewalAndAreWiredAtChannelReopen() {
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(profile(organisationA))),
            listOf(ReadStep(loaded("General")), ReadStep(loaded("General"))))
        f.settled()
        val store = seedFailedSend(f.controller)
        val channel = tree("General").categories.first().channels.first()
        f.controller.openChannel(channel, organisationA)
        assertEquals("Unsent private message", f.controller.activeConversation!!.messages.single().body)
        f.controller.closeChannel()
        val owner = checkNotNull(f.service.captureAcceptedOwner())
        val refreshes = AtomicInteger()
        f.browser.refreshAnswer = { grant, forced ->
            assertTrue(forced)
            refreshes.incrementAndGet()
            FreshToken("synthetic-access", StoredGrant(grant.issuer, "renewed-grant"))
        }
        workers.submit { owner.refresh() }.get(5, TimeUnit.SECONDS)
        assertEquals(1, refreshes.get())
        assertSame(owner, f.service.captureAcceptedOwner())
        assertSame(store, f.controller.failedSendStore)
        f.reenter(); f.settled()
        assertSame(store, f.controller.failedSendStore)
        f.controller.openChannel(channel, organisationA)
        assertEquals("Unsent private message", f.controller.activeConversation!!.messages.single().body)
        f.controller.close()
        assertFailedStoreEmpty(store)
    }

    @Test fun signOutAndSignInWithSameOrDifferentAccountCannotRestoreFailedSends() {
        for (differentAccount in listOf(false, true)) {
            val nextProfile = profile(organisationA).let { answer ->
                if (differentAccount) MeOutcome.Member(answer.profile.copy(id = "22222222-2222-4222-8222-222222222222")) else answer
            }
            val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(nextProfile)),
                listOf(ReadStep(loaded("General")), ReadStep(loaded("General"))))
            f.settled()
            val store = seedFailedSend(f.controller)
            f.controller.signOut()
            assertFailedStoreEmpty(store)
            runMainUntil("service signed out") { !f.service.isSignedIn }
            f.controller.signIn(issuer)
            f.browser.awaitOpened(); assertTrue(f.browser.answer("next-account"))
            runMainUntil("signed in again") { f.controller.phase is SessionPhase.SignedIn }
            f.settled()
            assertNotSame(store, f.controller.failedSendStore)
            assertFailedStoreEmpty(f.controller.failedSendStore)
            val channel = tree("General").categories.first().channels.first()
            f.controller.openChannel(channel, organisationA)
            assertTrue(f.controller.activeConversation!!.messages.isEmpty())
            f.controller.close()
        }
    }

    @Test fun sessionReplacementPurgesFailedBodiesBeforeMainQueueAndNewAccountPublication() {
        for (differentAccount in listOf(false, true)) {
            val next = profile(organisationA).let { if (differentAccount) MeOutcome.Member(it.profile.copy(
                id = "22222222-2222-4222-8222-222222222222")) else it }
            val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(next)),
                listOf(ReadStep(loaded("General")), ReadStep(loaded("General"))))
            f.settled()
            val store = seedFailedSend(f.controller)
            val entry = store.entries(organisationA, tree("General").categories.first().channels.first().id).single()
            val pending = workers.submit<io.kodera.android.client.AcceptedOwner> { f.service.signInAccepted(issuer) }
            f.browser.awaitOpened(); assertTrue(f.browser.answer("replacement-account"))
            val replacement = pending.get(5, TimeUnit.SECONDS)
            assertFailedStoreEmpty(store) // No main-thread callback has run yet.
            f.controller.enter(replacement, refreshFirst = false); f.settled()
            store.put(organisationA, tree("General").categories.first().channels.first().id, entry)
            assertFailedStoreEmpty(store)
            assertFailedStoreEmpty(f.controller.failedSendStore)
            f.controller.close()
        }
    }

    @Test fun changedMemberIdentityWithinTheSameOwnerCannotKeepFailedBodies() {
        val next = MeOutcome.Member(profile(organisationA).profile.copy(id = "22222222-2222-4222-8222-222222222222"))
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(next)),
            listOf(ReadStep(loaded("General")), ReadStep(loaded("General"))))
        f.settled()
        val store = seedFailedSend(f.controller)
        f.controller.reloadMember(); f.settled()
        assertNotSame(store, f.controller.failedSendStore)
        assertFailedStoreEmpty(store)
        assertFailedStoreEmpty(f.controller.failedSendStore)
        f.controller.close()
    }

    @Test fun serviceSessionEndPurgesFailedBodiesBeforeUiPublication() {
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA))), listOf(ReadStep(loaded("General"))))
        f.settled()
        val store = seedFailedSend(f.controller)
        workers.submit { f.service.signOut() }.get(5, TimeUnit.SECONDS)
        assertFailedStoreEmpty(store)
        runMainUntil("session ended") { f.controller.phase == SessionPhase.SignedOut }
        assertFailedStoreEmpty(f.controller.failedSendStore)
        f.controller.close()
    }

    @Test fun changingOrganisationEndsTheFailedSendStore() {
        val f = ChannelFixture(listOf(ReadStep(profile(organisationA)), ReadStep(profile(organisationB))),
            listOf(ReadStep(loaded("General")), ReadStep(loaded("Other", organisationB))))
        f.settled()
        val store = seedFailedSend(f.controller)
        f.controller.reloadMember(); f.settled()
        assertNotSame(store, f.controller.failedSendStore)
        assertFailedStoreEmpty(store)
        assertFailedStoreEmpty(f.controller.failedSendStore)
        f.controller.close()
    }

    /** Software stand-ins for the vault's Keystore keys, counting every destruction. */
    private class ControllerVaultKeys {
        val destroyed = AtomicInteger()
        val legacy = Soft()
        private val issuers = java.util.concurrent.ConcurrentHashMap<String, Soft>()
        fun issuer(name: String): Soft = issuers.getOrPut(name) { Soft() }

        /** Every key refuses destruction, as a locked or failing Keystore does. */
        @Volatile var refuseDestroy = false
        /** Every key lookup fails, as a Keystore provider outage does. */
        @Volatile var failRead = false

        inner class Soft : io.kodera.android.client.SessionKeys {
            @Volatile var key: javax.crypto.SecretKey? = null
            override fun existing(): javax.crypto.SecretKey? {
                if (failRead) throw java.security.GeneralSecurityException("keystore unavailable")
                return key
            }
            override fun getOrCreate(): javax.crypto.SecretKey = existing() ?: generate().also { key = it }
            override fun destroy() {
                if (refuseDestroy) throw RuntimeException("keystore locked")
                destroyed.incrementAndGet(); key = null
            }
        }

        companion object {
            fun generate(): javax.crypto.SecretKey =
                javax.crypto.KeyGenerator.getInstance("AES").run { init(256); generateKey() }
        }
    }

    private val vaultSubject = "01935800-0000-7000-8000-0000000000aa"
    private val workspaceA = MemberOrganisation(organisationA, "acme-sa", "Acme", realm, "org_owner", "active")
    private val workspaceB = MemberOrganisation(organisationB, "beta-sa", "Beta", realm, "org_owner", "active")
    /** A second issuer of the same identity provider, and its one workspace. */
    private val issuerB = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/beta-sa")
    private val workspaceOfIssuerB = MemberOrganisation(organisationB, "beta-sa", "Beta", "beta-sa", "org_owner", "active")
    private fun memberOf(vararg organisations: MemberOrganisation) = MeOutcome.Member(MemberProfile(
        "11111111-2222-4333-8444-555555555555", "member@example.test", "Synthetic Member", organisations.toList()))

    /**
     * A controller over a file-backed `KDV2` vault and session directory, signed in with a real OIDC
     * subject. `/me` answers come from [members] in order, the last one repeating. Every worker task is
     * tracked, so a test can wait until all of them, a held one included, have finished.
     */
    private inner class VaultedController(
        vararg members: MeOutcome,
        private val onRegisterPush: (String) -> Unit = {},
        private val revokePush: (io.kodera.android.client.PushWakeupCoordinator, String) -> Unit = { _, _ -> },
        private val matrixHttpStub: io.kodera.android.client.MatrixHttpStub? = null,
        /** The wiring the next [restart] builds with: a new one stands for a new process's exchange store. */
        var exchange: MatrixSessionExchangeWiring = MatrixSessionExchangeWiring.disabled,
        private val tenants: (String) -> io.kodera.android.client.TenantResolution = { io.kodera.android.client.TenantResolution.Unavailable },
        private val ssoAuthorizer: io.kodera.android.client.MatrixSsoAuthorizer? = null,
        /** The session directory, when not [directory] itself. */
        stateDir: java.io.File? = null,
        private val durableSignOut: Boolean = false,
        private val clockMs: () -> Long = System::currentTimeMillis,
        private val pusher: io.kodera.android.client.MatrixPusherRegistration? = null,
    ) : AutoCloseable {
        /** Every directory sync the controller asked for; [syncDirectory] decides how each one goes. */
        val directorySyncs = java.util.concurrent.CopyOnWriteArrayList<java.nio.file.Path>()
        @Volatile var syncDirectory: (java.nio.file.Path) -> Unit = {}
        /** Core tenant reads the controller made. */
        val tenantReads = AtomicInteger()
        val directory: java.io.File = java.nio.file.Files.createTempDirectory("vaulted-controller").toFile()
        val sessionDir: java.io.File = stateDir ?: directory
        val keys = ControllerVaultKeys()
        val entries = java.io.File(directory, "vault-v2")
        val legacyFile = java.io.File(directory, "rust-vault.bin")
        @Volatile var intentSync: (java.io.File) -> Unit = io.kodera.android.client.RustSessionVault::fsync
        val intents = if (durableSignOut) io.kodera.android.client.SignOutIntentStore(java.io.File(sessionDir, "sign-out-intents"),
            keys.Soft(), checkNotNull(exchange.client), clockMs, sync = { intentSync(it) }) else null
        var vault = buildVault()
            private set
        private fun buildVault() = io.kodera.android.client.RustSessionVault(entries, keys::issuer, legacyFile, keys.legacy, clockMs)
        val browser = FakeBrowser().apply { subject = vaultSubject }
        @Volatile var failGrantWipe = false
        @Volatile var beforeGrantWipe: () -> Unit = {}
        val coreStore = object : TokenStore {
            private val memory = InMemoryTokenStore()
            override fun load() = memory.load()
            override fun save(data: ByteArray) = memory.save(data)
            override fun wipe() {
                beforeGrantWipe()
                if (failGrantWipe) throw io.kodera.android.client.TokenStoreException("storage unavailable")
                memory.wipe()
            }
        }
        var service = KoderaSignInService(configuration, coreStore, browser)
            private set
        @Volatile var beforeMember: () -> Unit = {}
        private val answers = LinkedBlockingQueue(members.toList())
        @Volatile private var lastAnswer: MeOutcome = members.last()
        private val submitted = java.util.concurrent.CopyOnWriteArrayList<java.util.concurrent.FutureTask<Unit>>()
        private val currentWorker = ThreadLocal<java.util.concurrent.FutureTask<Unit>>()
        private val revokingPushTasks = java.util.concurrent.ConcurrentHashMap.newKeySet<java.util.concurrent.FutureTask<Unit>>()
        private val core = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        /** Push registrations the controller made, by device ID. */
        val registeredPush = java.util.concurrent.CopyOnWriteArrayList<String>()
        var controller = build()
            private set

        private fun build() = SessionController(Deployment(null, configuration, core, null), browser, service,
            Executor { mainQueue.add(it) }, { Thread.currentThread() === testThread }, Executor { task ->
                lateinit var future: java.util.concurrent.FutureTask<Unit>
                future = java.util.concurrent.FutureTask(java.util.concurrent.Callable {
                    currentWorker.set(future)
                    try { task.run() } finally { currentWorker.remove() }
                })
                submitted += future
                workers.execute(future)
            },
            fetchMember = { beforeMember(); (answers.poll() ?: lastAnswer).also { lastAnswer = it } },
            fetchWorkspace = { _, id -> loaded("General", id) },
            rustSessionVault = vault, sessionStateDir = sessionDir,
            syncDirectory = { path -> directorySyncs.add(path); syncDirectory(path) },
            registerPush = { _, deviceId, _, _, _ -> registeredPush += deviceId; onRegisterPush(deviceId) },
            revokePush = { coordinator, deviceId ->
                val task = checkNotNull(currentWorker.get())
                revokingPushTasks += task
                try { revokePush(coordinator, deviceId) } finally { revokingPushTasks -= task }
            }, matrixHttpStub = matrixHttpStub, matrixSsoAuthorizer = ssoAuthorizer,
            matrixSessionExchange = exchange, signOutIntents = intents, clockUnixSeconds = { clockMs() / 1000L },
            fetchTenant = { _, id -> tenantReads.incrementAndGet(); tenants(id) },
            requestListBlocks = { _, _, _, _ ->
                io.kodera.android.client.SafetyOutcome.Accepted(
                    io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)
                )
            })
            .also { it.telecomCoordinator.provisionMatrixPusher(pusher) }

        init {
            controller.start()
            runMainUntil("vaulted restore") { controller.phase == SessionPhase.SignedOut }
            controller.onForeground()
        }

        /**
         * Relaunches the controller over the same files. By default the service and vault objects are
         * reused. Waits for launch and, when entering the foreground, the restored member and workspace.
         */
        fun restart(freshService: Boolean = false, freshVault: Boolean = false, foreground: Boolean = true) {
            drainWorkers()
            controller.close()
            // Closing queues retirement of detached grants. Finish it before reusing the service.
            drainWorkers()
            if (freshService) service = KoderaSignInService(configuration, coreStore, browser)
            if (freshVault) vault = buildVault()
            controller = build()
            controller.start()
            runMainUntil("vaulted cold start") { controller.phase !is SessionPhase.Restoring }
            if (foreground) controller.onForeground()
            if (foreground && controller.phase is SessionPhase.SignedIn) settle() else drainWorkers()
        }

        fun replaceColdStartController(): SessionController {
            drainWorkers()
            controller.close()
            drainWorkers()
            return build().also { controller = it }
        }

        fun signIn(grant: String, signInIssuer: String = issuer, organisationId: String? = null) {
            controller.signIn(signInIssuer, organisationId = organisationId)
            browser.awaitOpened()
            assertTrue(browser.answer(grant))
            runMainUntil("vaulted sign-in") { controller.phase is SessionPhase.SignedIn }
            settle()
        }

        /**
         * Signs in while push revocations are held. Other unfinished tasks are cleanup, not held work:
         * drain them before signing in, then wait for the replacement's member and workspace as well.
         * The revocation tasks are returned, still running.
         */
        fun signInWhileHeld(grant: String, signInIssuer: String = issuer): List<java.util.concurrent.FutureTask<Unit>> {
            val held = revokingPushTasks.toList()
            check(held.isNotEmpty()) { "nothing is held" }
            awaitWorkersExcept(held)
            controller.signIn(signInIssuer)
            browser.awaitOpened()
            assertTrue(browser.answer(grant))
            runMainUntil("replacement sign-in") { controller.phase is SessionPhase.SignedIn }
            runMainUntil("replacement member") { controller.member is MemberState.Loaded }
            runMainUntil("replacement workspace") { controller.workspace is WorkspaceViewState.Loaded }
            awaitWorkersExcept(held)
            return held
        }

        /** Waits until every worker task but [held] has finished, running main tasks meanwhile. */
        fun awaitWorkersExcept(held: List<java.util.concurrent.FutureTask<Unit>>) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                runQueuedMainTasks()
                val snapshot = submitted.toList()
                // A completed worker can leave a main callback that submits another worker. Require
                // both queues to settle, including tasks added after this snapshot was taken.
                if (snapshot.all { it.isDone || it in held } && submitted.size == snapshot.size && mainQueue.isEmpty()) return
                check(System.nanoTime() < end) { "replacement worker tasks still running" }
                mainQueue.poll(20, TimeUnit.MILLISECONDS)?.run()
            }
        }

        /** The member and its workspace are loaded, and every worker task queued so far has finished. */
        fun settle() {
            runMainUntil("vaulted member") { controller.member is MemberState.Loaded }
            runMainUntil("vaulted workspace") { controller.workspace is WorkspaceViewState.Loaded }
            drainWorkers()
        }

        /** Worker tasks still running now. */
        fun runningTasks(): List<java.util.concurrent.FutureTask<Unit>> = submitted.filter { !it.isDone }

        fun drainWorkers() = awaitWorkersExcept(emptyList())

        fun binding(
            organisation: MemberOrganisation,
            deviceId: String = "01935800-0000-7000-8000-000000000042",
            bindingIssuer: String = issuer,
        ): io.kodera.android.client.SessionVaultBinding {
            val domain = checkNotNull(MatrixRoomClient.deriveMatrixDomain(core, DevelopmentBuild.loopback))
            val server = "${organisation.slug}.$domain"
            return io.kodera.android.client.SessionVaultBinding(bindingIssuer,
                io.kodera.android.domain.VaultAccount(server, "@$vaultSubject:$server"), organisation.id, deviceId)
        }

        fun issuerKey(of: String = issuer) = keys.issuer(io.kodera.android.client.RustSessionVault.accountName(of)).key

        fun entryFileOf(of: String) = java.io.File(entries,
            io.kodera.android.client.RustSessionVault.accountName(of) + io.kodera.android.client.RustSessionVault.ENTRY_SUFFIX)

        fun persisted(binding: io.kodera.android.client.SessionVaultBinding, access: String) =
            io.kodera.android.client.PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "matrix.${binding.account.serverName}"),
                binding.account.serverName, binding.account.userId, "DEV01", access, "syr_$access").encodeVaultBytes()

        val entryFile get() = java.io.File(entries,
            io.kodera.android.client.RustSessionVault.accountName(issuer) + io.kodera.android.client.RustSessionVault.ENTRY_SUFFIX)

        val deviceIdFile get() = io.kodera.android.auth.SessionStorage.vaultDeviceIdFile(directory)
        val pushIdFile get() = io.kodera.android.auth.SessionStorage.pushDeviceIdFile(directory)
        val unwipedMarker get() = io.kodera.android.auth.SessionStorage.unwipedMarkerFile(directory)

        /** Writes the `KDV1` item an earlier version left for [binding]'s workspace on [deviceId]. */
        fun writeLegacy(binding: io.kodera.android.client.SessionVaultBinding, access: String, deviceId: String): ByteArray {
            deviceIdFile.writeText(deviceId)
            keys.legacy.key = ControllerVaultKeys.generate()
            val sealed = io.kodera.android.domain.Kdv1SessionVaultCodec.sealWithSecretKey(binding.organisationId, deviceId,
                checkNotNull(keys.legacy.key), plaintext = persisted(binding, access))
            legacyFile.writeBytes(sealed)
            return sealed
        }

        override fun close() {
            controller.close()
            directory.setReadable(true)
            directory.walk().forEach { it.setReadable(true) }
            directory.deleteRecursively()
        }
    }

    /**
     * Each workspace keeps its own `KDV2` slot: switching organisation A -> B -> A ends the previous
     * channel and its failed sends, but destroys no vault key and deletes no session. Both workspaces'
     * sessions and the issuer's `installation_id` survive intact.
     */
    @Test fun changingOrganisationKeepsEveryWorkspaceSessionInTheVault() {
        VaultedController(memberOf(workspaceA), memberOf(workspaceB), memberOf(workspaceA)).use { f ->
            f.signIn("grant-switch")
            // The first open of A has created the issuer's entry under the real subject's binding.
            assertTrue(f.entryFile.exists())
            val a = f.binding(workspaceA)
            val b = f.binding(workspaceB)
            assertNotEquals(a.account, b.account)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_alpha"), a) { true })
            assertTrue(f.vault.sealIfActive(f.persisted(b, "syt_beta"), b) { true })
            val installationId = checkNotNull(f.vault.open(a)).installationId
            val key = checkNotNull(f.keys.issuer(io.kodera.android.client.RustSessionVault.accountName(issuer)).key)
            val store = seedFailedSend(f.controller)

            f.controller.reloadMember(); f.settle()
            assertEquals(MemberState.Loaded("Synthetic Member", "Beta"), f.controller.member)
            assertFailedStoreEmpty(store)
            f.controller.reloadMember(); f.settle()
            assertEquals(MemberState.Loaded("Synthetic Member", "Acme"), f.controller.member)

            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertNull(f.controller.notice)
            assertEquals(0, f.keys.destroyed.get())
            assertSame(key, f.keys.issuer(io.kodera.android.client.RustSessionVault.accountName(issuer)).key)
            val alpha = checkNotNull(f.vault.open(a))
            val beta = checkNotNull(f.vault.open(b))
            assertEquals("syt_alpha", alpha.session?.accessToken)
            assertEquals("syt_beta", beta.session?.accessToken)
            assertEquals(installationId, alpha.installationId)
            assertEquals(installationId, beta.installationId)
        }
    }

    /**
     * A sign-out whose clean-up stalls (push revocation held) while the member signs back in and opens
     * the same workspace on the same issuer: the old worker is still held while the replacement opens and
     * seals its session, and once released it leaves the replacement's session, its `installation_id`,
     * its Keystore key and the shared device and push IDs intact.
     */
    @Test fun aDelayedSignOutNeverWipesTheReplacementSessionOfTheSameIssuer() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        VaultedController(memberOf(workspaceA), revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }).use { f ->
            f.signIn("grant-old")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old"), a) { true })
            val oldId = checkNotNull(f.vault.open(a)).installationId
            f.pushIdFile.writeText("push-device-old")
            val deviceId = f.deviceIdFile.readText()

            f.controller.signOut()
            assertTrue("the old sign-out worker is held in push revocation", revoking.await(5, TimeUnit.SECONDS))
            assertEquals(SessionPhase.SignedOut, f.controller.phase)

            val held = f.signInWhileHeld("grant-new")
            val replacement = checkNotNull(f.vault.open(a))
            assertNull("the replacement starts from a retired issuer entry", replacement.session)
            assertNotEquals(oldId, replacement.installationId)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_new"), a) { true })
            val newKey = checkNotNull(f.issuerKey())
            val destroyedBefore = f.keys.destroyed.get()
            assertEquals("the old worker is still held while the replacement is sealed", 1L, release.count)
            assertTrue(held.none { it.isDone })

            release.countDown()
            f.drainWorkers()
            assertEquals(destroyedBefore, f.keys.destroyed.get())
            assertSame(newKey, f.issuerKey())
            val after = checkNotNull(f.vault.open(a))
            assertEquals("syt_new", after.session?.accessToken)
            assertEquals(replacement.installationId, after.installationId)
            assertEquals(deviceId, f.deviceIdFile.readText())
            assertEquals("push-device-old", f.pushIdFile.readText())
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertNull(f.controller.notice)
        }
    }

    /**
     * A's sign-out stalls; B signs in under another issuer, opens its workspace and registers its push
     * ID; A's worker then finishes. It retires A's entry only, and leaves B's entry, the shared device ID
     * and B's push ID in place.
     */
    @Test fun aDelayedSignOutNeverDeletesTheIdentifiersOfAReplacementUnderAnotherIssuer() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        VaultedController(memberOf(workspaceA), memberOf(workspaceOfIssuerB), revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }).use { f ->
            f.signIn("grant-a")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_a"), a) { true })
            f.pushIdFile.writeText("push-device-a")

            f.controller.signOut()
            assertTrue(revoking.await(5, TimeUnit.SECONDS))
            val held = f.signInWhileHeld("grant-b", issuerB)
            assertEquals(io.kodera.android.client.Session(issuerB, "beta-sa"), (f.controller.phase as SessionPhase.SignedIn).session)
            val b = f.binding(workspaceOfIssuerB, bindingIssuer = issuerB)
            assertTrue("B's first open created its entry", f.entryFileOf(issuerB).exists())
            assertTrue(f.vault.sealIfActive(f.persisted(b, "syt_b"), b) { true })
            val deviceId = f.deviceIdFile.readText()
            val registered = CountDownLatch(1)
            f.controller.registerPushWakeup("push-device-b", url(ConnectionPolicy.HTTPS, "push.kodera.test/wake"), "p256dh", "auth") {
                assertTrue(it); registered.countDown()
            }
            runMainUntil("B's push registration") { registered.count == 0L }
            assertEquals("push-device-b", f.pushIdFile.readText())
            assertTrue("A's worker is still held", held.none { it.isDone })

            release.countDown()
            f.drainWorkers()
            assertFalse("A's own entry was retired", f.entryFile.exists())
            assertNull(f.issuerKey())
            assertEquals("syt_b", f.vault.open(b)?.session?.accessToken)
            assertEquals("B's device ID survives", deviceId, f.deviceIdFile.readText())
            assertEquals("B's push ID survives", "push-device-b", f.pushIdFile.readText())
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertNull(f.controller.notice)
        }
    }

    /**
     * After a cold start, the member signs out before any conversation opened, so the ending Matrix
     * session is only in the vault. Push revocation stalls and the replacement opens the same issuer,
     * running the retirement first: the old worker still logs the ending session out with its own token,
     * and the replacement's session survives.
     */
    @Test fun aDelayedSignOutStillLogsOutTheEndingMatrixSessionWhenAReplacementRetiredItFirst() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logouts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val stub = io.kodera.android.client.MatrixHttpStub { request ->
            if (request.url.endsWith("/_matrix/client/v3/logout")) {
                logouts += request.authorizationHeader.orEmpty()
                io.kodera.android.client.MatrixHttpReply(200)
            } else io.kodera.android.client.MatrixHttpReply(404)
        }
        VaultedController(memberOf(workspaceA), revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }, matrixHttpStub = stub).use { f ->
            f.signIn("grant-old")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old"), a) { true })
            f.restart()
            assertTrue("the session was restored from the vault, not memory", f.controller.phase is SessionPhase.SignedIn)
            f.pushIdFile.writeText("push-device-old")

            f.controller.signOut()
            assertTrue(revoking.await(5, TimeUnit.SECONDS))
            val held = f.signInWhileHeld("grant-new")
            assertNull("the replacement's open ran the old retirement", f.vault.open(a)?.session)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_new"), a) { true })
            assertTrue(logouts.isEmpty())
            assertTrue(held.none { it.isDone })

            release.countDown()
            f.drainWorkers()
            assertEquals("the ending session was logged out with its own token", listOf("Bearer syt_old"), logouts.toList())
            assertEquals("syt_new", f.vault.open(a)?.session?.accessToken)
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
        }
    }

    /**
     * A late worker fails to destroy the ending session's key while its replacement is already admitted,
     * and marks the vault not wiped. Once the provider recovers, the replacement's next open runs that
     * retirement and the marker goes: a cold start keeps the replacement instead of wiping it.
     */
    @Test fun aReplacementThatRunsAFailedRetirementClearsTheNotWipedMarker() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        VaultedController(memberOf(workspaceA), memberOf(workspaceA), memberOf(workspaceB), revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }).use { f ->
            f.signIn("grant-old")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old"), a) { true })
            f.pushIdFile.writeText("push-device-old")

            f.controller.signOut()
            assertTrue(revoking.await(5, TimeUnit.SECONDS))
            f.keys.refuseDestroy = true
            f.signInWhileHeld("grant-new")
            release.countDown()
            f.drainWorkers()
            assertTrue("the failed late wipe marked the vault", f.unwipedMarker.exists())
            assertTrue(f.controller.phase is SessionPhase.SignedIn)

            f.keys.refuseDestroy = false
            // The replacement opens another workspace of the same issuer: that open runs the retirement.
            f.controller.reloadMember(); f.settle()
            assertEquals(MemberState.Loaded("Synthetic Member", "Beta"), f.controller.member)
            assertFalse("the drained retirement cleared the marker", f.unwipedMarker.exists())
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_new"), a) { true })
            val key = checkNotNull(f.issuerKey())

            f.restart()
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertNull(f.controller.notice)
            assertEquals("syt_new", f.vault.open(a)?.session?.accessToken)
            assertSame(key, f.issuerKey())
        }
    }

    @Test fun foregroundRestoresThePreservedSessionAfterRetryingAnotherIssuersRetirement() {
        VaultedController(memberOf(workspaceA)).use { f ->
            f.signIn("grant-a")
            val a = f.binding(workspaceA)
            val b = f.binding(workspaceOfIssuerB, bindingIssuer = issuerB)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_a"), a) { true })
            assertTrue(f.vault.sealIfActive(f.persisted(b, "syt_b"), b) { true })
            val aGrant = checkNotNull(f.coreStore.load())
            val aEntry = f.entryFile.readBytes()
            val aKey = checkNotNull(f.issuerKey())
            val bEntry = f.entryFileOf(issuerB)
            val bKey = checkNotNull(f.issuerKey(issuerB))
            val bTombstone = java.io.File(f.entries, io.kodera.android.client.RustSessionVault.accountName(issuerB) +
                io.kodera.android.client.RustSessionVault.KEY_TOMBSTONE_SUFFIX)
            assertTrue(bEntry.isFile)
            f.unwipedMarker.writeText("v2\n$issuerB\n${workspaceOfIssuerB.id}")
            f.browser.restoredSubject = vaultSubject
            f.keys.refuseDestroy = true

            f.restart(freshService = true, freshVault = true, foreground = false)
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertEquals(R.string.session_not_wiped, f.controller.notice)
            assertTrue(f.controller.signOutFinishing)
            assertTrue(f.unwipedMarker.isFile)
            assertTrue(bTombstone.isFile)
            assertSame(bKey, f.issuerKey(issuerB))
            assertArrayEquals(aGrant, f.coreStore.load())

            f.keys.refuseDestroy = false
            f.controller.onForeground()
            f.drainWorkers()
            assertEquals(SessionPhase.SignedIn(io.kodera.android.client.Session(issuer, "acme-sa")), f.controller.phase)
            assertNull(f.controller.notice)
            assertFalse(f.controller.signOutFinishing)
            assertFalse(f.unwipedMarker.exists())
            assertFalse(bEntry.exists())
            assertFalse(bTombstone.exists())
            assertNull(f.issuerKey(issuerB))
            assertArrayEquals(aGrant, f.coreStore.load())
            assertSame(aKey, f.issuerKey())
            assertArrayEquals(aEntry, f.entryFile.readBytes())
            assertEquals("syt_a", f.vault.open(a)?.session?.accessToken)
        }
    }

    @Test fun aReplacementSurvivesRestartWhileAnotherIssuersRetirementIsPending() {
        val revokingA = CountDownLatch(1)
        val revokingB = CountDownLatch(1)
        val release = CountDownLatch(1)
        val world = ExchangeWorld()
        val retiringWorkspace = workspaceOfIssuerB.copy(id = "01935800-0000-7000-8000-000000000044")
        world.controller(
            memberOf(workspaceA), memberOf(retiringWorkspace), memberOf(workspaceA), memberOf(workspaceB),
            tenants = { id ->
                if (id == workspaceB.id) io.kodera.android.client.TenantResolution.Tenant(
                    io.kodera.android.client.ResolvedTenant("atelier", exchangeUrl))
                else io.kodera.android.client.TenantResolution.Unavailable
            },
            revokePush = { _, id ->
                when (id) {
                    "push-device-a" -> revokingA.countDown()
                    "push-device-b" -> revokingB.countDown()
                }
                check(release.await(10, TimeUnit.SECONDS))
            },
        ).use { f ->
            val a = f.binding(workspaceA)
            val b = f.binding(retiringWorkspace, bindingIssuer = issuerB)
            val bEntry = f.entryFileOf(issuerB)
            val oldBEntry: ByteArray
            try {
                f.signIn("grant-a")
                assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old_a"), a) { true })
                f.pushIdFile.writeText("push-device-a")
                f.controller.signOut()
                assertTrue(revokingA.await(5, TimeUnit.SECONDS))

                f.signInWhileHeld("grant-b", issuerB)
                assertTrue(f.vault.sealIfActive(f.persisted(b, "syt_old_b"), b) { true })
                oldBEntry = bEntry.readBytes()
                f.pushIdFile.writeText("push-device-b")
                f.controller.signOut()
                assertTrue(revokingB.await(5, TimeUnit.SECONDS))

                f.keys.refuseDestroy = true
                val held = f.signInWhileHeld("grant-replacement-a")
                assertEquals(2, held.size)
                assertTrue("both old sign-outs stay held while the replacement opens", held.none { it.isDone })
            } finally {
                release.countDown()
            }
            f.drainWorkers()
            val scopes = f.unwipedMarker.readLines()
            assertEquals("v3", scopes.first())
            assertEquals(setOf("$issuer\t${workspaceA.id}", "$issuerB\t${retiringWorkspace.id}"), scopes.drop(1).toSet())
            assertTrue(world.exchangeRequests.isEmpty())
            val bKey = checkNotNull(f.issuerKey(issuerB))
            val bTombstone = java.io.File(f.entries, io.kodera.android.client.RustSessionVault.accountName(issuerB) +
                io.kodera.android.client.RustSessionVault.KEY_TOMBSTONE_SUFFIX)
            assertTrue(bTombstone.isFile)

            f.keys.refuseDestroy = false
            val pendingMarker = java.io.File(f.unwipedMarker.parentFile, f.unwipedMarker.name + ".pending")
            val replacement = f.binding(workspaceB.copy(slug = "atelier"))
            assertTrue(pendingMarker.mkdir())
            try {
                f.controller.reloadMember(); f.settle()
                assertEquals(MemberState.Loaded("Synthetic Member", "Beta"), f.controller.member)
                assertNull("the replacement's open retired the old session", f.vault.open(a)?.session)
                assertEquals(WorkspaceMessagesState.Failed(MatrixClientError.SIGNED_OUT), f.controller.workspaceMessages)
                assertEquals(1, world.exchangeRequests.size)
                assertEquals(listOf("Bearer syt_exchanged_1"), world.logouts.filter { it.contains("syt_exchanged") })
                assertNull("the refused replacement was never sealed", f.vault.open(replacement)?.session)
                assertEquals(scopes, f.unwipedMarker.readLines())
            } finally {
                assertTrue(pendingMarker.delete())
            }
            f.controller.retryWorkspace(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals("syt_exchanged_2", f.vault.open(replacement)?.session?.accessToken)
            val replacementKey = checkNotNull(f.issuerKey())
            val replacementEntry = f.entryFile.readBytes()
            assertSame(bKey, f.issuerKey(issuerB))
            assertTrue(bTombstone.isFile)
            // Model a stop after recording B's tombstone and before unlinking B's entry.
            bEntry.writeBytes(oldBEntry)
            assertEquals(listOf("v2", issuerB, retiringWorkspace.id), f.unwipedMarker.readLines())
            f.pushIdFile.writeText("push-device-replacement-a")
            val replacementGrant = checkNotNull(f.coreStore.load())
            val revocations = f.browser.revocations.get()
            f.browser.restoredSubject = vaultSubject
            f.browser.refreshAnswer = { _, _ -> throw BackendException(BackendFailure.UNAVAILABLE) }

            f.restart(freshService = true, freshVault = true)
            assertEquals(SessionPhase.SignedIn(io.kodera.android.client.Session(issuer, "acme-sa")), f.controller.phase)
            assertArrayEquals(replacementGrant, f.coreStore.load())
            assertEquals(revocations, f.browser.revocations.get())
            assertEquals("push-device-replacement-a", f.pushIdFile.readText())
            assertNull(f.controller.notice)
            assertFalse(f.unwipedMarker.exists())
            assertNull(f.issuerKey(issuerB))
            assertFalse(bEntry.exists())
            assertFalse(bTombstone.exists())
            assertSame(replacementKey, f.issuerKey())
            assertArrayEquals(replacementEntry, f.entryFile.readBytes())
            assertEquals("syt_exchanged_2", f.vault.open(replacement)?.session?.accessToken)
        }
    }

    /**
     * Signing out never mints a local device ID: with the stored one missing and an unmatched legacy
     * item kept, no new ID appears that could never authenticate that item.
     */
    @Test fun signingOutNeverMintsALocalDeviceId() {
        VaultedController(memberOf(workspaceA)).use { f ->
            val device = "01935800-0000-7000-8000-0000000000d3"
            val legacy = f.writeLegacy(f.binding(workspaceB, device), "syt_beta_legacy", device)
            f.signIn("grant-a")
            assertTrue(f.deviceIdFile.delete())

            f.controller.signOut()
            assertFalse("signOut minted a device ID", f.deviceIdFile.exists())
            f.drainWorkers()
            assertFalse(f.deviceIdFile.exists())
            assertArrayEquals(legacy, f.legacyFile.readBytes())
            assertNull(f.controller.notice)
        }
    }

    /**
     * A provider failure while a Matrix session is sealed is an outage, reported as
     * [MatrixClientError.SERVICE_UNAVAILABLE] with the vault marked unreadable; only a payload of another
     * account is a protocol violation.
     */
    @Test fun aVaultFailureWhileSealingIsAnOutageNotAProtocolViolation() {
        VaultedController(memberOf(workspaceA)).use { f ->
            val a = f.binding(workspaceA)
            val readFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            assertTrue(SessionController.sealIntoVault(f.vault, f.persisted(a, "syt_ok"), a, { true }, readFailed))
            assertFalse(readFailed.get())

            f.keys.failRead = true
            val outage = org.junit.Assert.assertThrows(io.kodera.android.client.MatrixClientException::class.java) {
                SessionController.sealIntoVault(f.vault, f.persisted(a, "syt_refused"), a, { true }, readFailed)
            }
            assertEquals(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE, outage.reason)
            assertTrue("a later SSO step must not prompt over an unreadable vault", readFailed.get())

            f.keys.failRead = false
            assertTrue(SessionController.sealIntoVault(f.vault, f.persisted(a, "syt_recovered"), a, { true }, readFailed))
            assertFalse("a successful seal clears the stale vaultReadFailed outage flag", readFailed.get())
            val foreign = org.junit.Assert.assertThrows(io.kodera.android.client.MatrixClientException::class.java) {
                SessionController.sealIntoVault(f.vault, f.persisted(f.binding(workspaceB), "syt_foreign"), a, { true }, readFailed)
            }
            assertEquals(io.kodera.android.client.MatrixClientError.PROTOCOL_VIOLATION, foreign.reason)
            assertFalse(readFailed.get())
            assertEquals("syt_recovered", f.vault.open(a)?.session?.accessToken)
        }
    }

    /**
     * open A, sign out A, open B: A's sign-out keeps B's unmatched legacy item and the local device ID
     * that authenticates it, and B's first open then migrates it intact.
     */
    @Test fun signingOutKeepsAnotherWorkspacesLegacyItemAndItsDeviceId() {
        VaultedController(memberOf(workspaceA), memberOf(workspaceB)).use { f ->
            val device = "01935800-0000-7000-8000-0000000000d1"
            val b = f.binding(workspaceB, device)
            val legacy = f.writeLegacy(b, "syt_beta_legacy", device)
            f.signIn("grant-a")
            assertArrayEquals(legacy, f.legacyFile.readBytes())

            f.controller.signOut()
            f.drainWorkers()
            assertNull(f.controller.notice)
            assertArrayEquals("B's legacy item survives A's sign-out", legacy, f.legacyFile.readBytes())
            assertNotNull(f.keys.legacy.key)
            assertEquals("its device binding survives too", device, f.deviceIdFile.readText())

            f.signIn("grant-b")
            assertFalse("B's first open migrated it", f.legacyFile.exists())
            assertEquals("syt_beta_legacy", f.vault.open(b)?.session?.accessToken)
            assertEquals(device, f.deviceIdFile.readText())
        }
    }

    /**
     * A device ID that cannot be read is never replaced: nothing migrates and nothing is minted while it
     * fails, and once it reads again the legacy item it authenticates migrates intact.
     */
    @Test fun anUnreadableDeviceIdIsNeverReplacedAndTheLegacyItemMigratesOnceItReads() {
        VaultedController(memberOf(workspaceA), memberOf(workspaceB), memberOf(workspaceA)).use { f ->
            val device = "01935800-0000-7000-8000-0000000000d2"
            val a = f.binding(workspaceA, device)
            val legacy = f.writeLegacy(a, "syt_alpha_legacy", device)
            assertTrue(f.deviceIdFile.setReadable(false))
            org.junit.Assume.assumeFalse("the test runs as a user that permissions apply to", f.deviceIdFile.canRead())
            f.signIn("grant-unreadable")
            assertArrayEquals(legacy, f.legacyFile.readBytes())
            assertFalse("nothing was opened without the device binding", f.entryFile.exists())
            assertTrue(f.deviceIdFile.setReadable(true))
            assertEquals("the stored ID was not replaced", device, f.deviceIdFile.readText())

            // A -> B -> A: the next first open of A reads the ID again and migrates.
            f.controller.reloadMember(); f.settle()
            assertArrayEquals("B's open leaves A's item", legacy, f.legacyFile.readBytes())
            f.controller.reloadMember(); f.settle()
            assertFalse(f.legacyFile.exists())
            assertEquals("syt_alpha_legacy", f.vault.open(a)?.session?.accessToken)
            assertEquals(device, f.deviceIdFile.readText())
        }
    }

    @Test fun delayedServiceEndIsBoundToItsReceiptInsteadOfCurrentPublicSession() {
        val backend = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val scripted = ScriptedMe(member("acme-sa"), member("acme-sa"))
        val controller = signedInWithCore(backend, service, scripted)
        try {
            val initial = controller.phase as SessionPhase.SignedIn
            val result = workers.submit<io.kodera.android.client.AcceptedOwner> { service.signInAccepted(issuer) }
            backend.awaitOpened(); assertTrue(backend.answer("grant-replacement"))
            val replacement = result.get(5, TimeUnit.SECONDS)
            assertEquals(initial.session, replacement.session)
            assertTrue("old end must be queued", mainQueue.isNotEmpty())
            controller.enter(replacement, refreshFirst = false)
            val requester = controller.coreRequester
            runMainUntil("replacement member settled") { controller.member != MemberState.Loading }
            runQueuedMainTasks()
            assertEquals(SessionPhase.SignedIn(replacement.session), controller.phase)
            assertSame(requester, controller.coreRequester)
            assertFalse(checkNotNull(requester).isClosed)
        } finally { controller.close() }
    }

    @Test fun retiredRestoreAtEntryAdmissionSettlesPending() = pendingEntryRetirement(restore = true)
    @Test fun retiredSignInAtEntryAdmissionSettlesPending() = pendingEntryRetirement(restore = false)

    /** Defensive internal-entry contract; production's thread predicate does not reenter the controller. */
    @Test fun declinedOldEntryCannotClearAcceptedG2() = pendingEntryRetirement(restore = true, replace = true)

    private fun pendingEntryRetirement(restore: Boolean, replace: Boolean = false) {
        val backend = FakeBrowser()
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
        val submitted = java.util.concurrent.CopyOnWriteArrayList<java.util.concurrent.FutureTask<Unit>>()
        var armed: (() -> Unit)? = null
        val controller = SessionController(Deployment(null, configuration,
            url(ConnectionPolicy.HTTPS, "core.kodera.test"), null), backend, service,
            Executor { mainQueue.add(it) }, {
                val actualMainThread = Thread.currentThread() === testThread
                if (actualMainThread) {
                    val action = armed
                    armed = null // Disarm before the real service operation or defensive nested entry.
                    action?.invoke()
                }
                actualMainThread // Wrong-thread calls still fail the real requireMain assertion.
            }, Executor { task ->
                val future = java.util.concurrent.FutureTask<Unit>(java.util.concurrent.Callable { task.run(); Unit })
                submitted += future
                workers.execute(future)
            }, fetchMember = { member("acme-sa") })
        var browserWorker: java.util.concurrent.Future<io.kodera.android.client.AcceptedOwner>? = null
        var retirementWorker: java.util.concurrent.Future<*>? = null
        try {
            if (restore) {
                browserWorker = workers.submit<io.kodera.android.client.AcceptedOwner> { service.signInAccepted(issuer) }
                backend.awaitOpened(); assertTrue(backend.answer("grant-entry-G1"))
                browserWorker.get(5, TimeUnit.SECONDS)
                controller.start()
            } else {
                controller.start()
                runMainUntil("empty restore before pending sign-in") { controller.phase == SessionPhase.SignedOut }
                controller.signIn(issuer)
                backend.awaitOpened(); assertTrue(backend.answer("grant-entry-G1"))
            }
            val delivery = checkNotNull(mainQueue.poll(5, TimeUnit.SECONDS)) { "actual accepted owner main delivery missing" }
            submitted.toList().forEach { it.get(5, TimeUnit.SECONDS) }
            val first = checkNotNull(service.captureAcceptedOwner())
            assertFalse("precondition: G1 is live before outer pending handler", first.isRetired)
            assertEquals(if (restore) SessionPhase.Restoring else SessionPhase.SigningIn, controller.phase)
            assertNull(controller.coreRequester)
            var gateCount = 0
            var endedQueued = false
            var replacement: io.kodera.android.client.AcceptedOwner? = null
            var replacementRequester: io.kodera.android.client.CoreRequester? = null
            armed = {
                gateCount++
                assertSame(testThread, Thread.currentThread())
                assertFalse("precondition: outer retired read admitted live G1", first.isRetired)
                if (replace) {
                    browserWorker = workers.submit<io.kodera.android.client.AcceptedOwner> { service.signInAccepted(issuer) }
                    backend.awaitOpened(); assertTrue(backend.answer("grant-entry-G2"))
                    replacement = browserWorker!!.get(5, TimeUnit.SECONDS)
                    assertEquals(first.session, replacement!!.session)
                } else {
                    retirementWorker = workers.submit { service.signOut() }
                    retirementWorker!!.get(5, TimeUnit.SECONDS)
                }
                assertTrue("real service worker must retire G1 before inner admission", first.isRetired)
                endedQueued = mainQueue.isNotEmpty()
                assertTrue("exact G1 end delivery must be queued", endedQueued)
                if (replace) {
                    controller.enter(checkNotNull(replacement), refreshFirst = false)
                    replacementRequester = controller.coreRequester
                }
            }
            delivery.run() // Outer retired read -> existing thread predicate -> inner entry guard.
            submitted.toList().forEach { it.get(5, TimeUnit.SECONDS) }
            runQueuedMainTasks() // A discarded exact-owner end cannot rescue a null generation.
            assertEquals("existing predicate retirement action must run once", 1, gateCount)
            assertTrue(first.isRetired)
            assertTrue(endedQueued)
            if (replace) {
                val current = checkNotNull(replacement)
                assertEquals(SessionPhase.SignedIn(current.session), controller.phase)
                assertSame(current, service.captureAcceptedOwner())
                assertSame(replacementRequester, controller.coreRequester)
                assertFalse(checkNotNull(replacementRequester).isClosed)
                assertEquals(MemberState.Loaded("Synthetic Member", "Synthetic organisation"), controller.member)
            } else {
                val path = if (restore) "restore" else "sign-in"
                assertEquals("retired $path entry left controller pending", SessionPhase.SignedOut, controller.phase)
                assertNull(controller.coreRequester)
                assertEquals(MemberState.Loading, controller.member)
                assertEquals(R.string.session_ended, controller.notice)
            }
        } finally {
            armed = null
            controller.close()
            backend.cancelAuthorization()
            browserWorker?.get(5, TimeUnit.SECONDS)
            retirementWorker?.get(5, TimeUnit.SECONDS)
            submitted.toList().forEach { it.get(5, TimeUnit.SECONDS) }
            runQueuedMainTasks()
        }
    }

    @Test fun testSharedRealmSelectsActiveNonCommunityMembershipOrBoundOrganisation() {
        val commOrg = MemberOrganisation(
            id = "0192f3a4-5b6c-7d8e-9f01-000000000001",
            slug = "community",
            name = "Kodera Community",
            realm = "community",
            role = "org_member",
            state = "active",
        )
        val pmeOrg = MemberOrganisation(
            id = organisationA,
            slug = "atelier-bleu",
            name = "Atelier Bleu",
            realm = "community",
            role = "org_owner",
            state = "active",
        )
        val secondOrg = MemberOrganisation(
            id = organisationB,
            slug = "studio-bravo",
            name = "Studio Bravo",
            realm = "community",
            role = "org_owner",
            state = "active",
        )
        val profile = MemberProfile(
            id = "11111111-2222-4333-8444-555555555555",
            email = "owner@atelier.test",
            displayName = "Atelier Owner",
            organisations = listOf(commOrg, pmeOrg, secondOrg),
        )
        assertEquals(pmeOrg, profile.organisation(realm = "community"))
        assertEquals(commOrg, profile.organisation(realm = "community", preferredOrganisationId = commOrg.id))
        assertEquals(secondOrg, profile.organisation(realm = "community", preferredSlug = "studio-bravo"))
        assertNull(profile.organisation(realm = "community", preferredOrganisationId = "0192f3a4-5b6c-7d8e-9f01-999999999999"))

        val communityIssuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
        val backend = FakeBrowser()
        val scriptedMe = ScriptedMe().apply {
            repeat(3) { then(MeOutcome.Member(profile)) }
        }
        val session = controller(
            backend,
            core = url(ConnectionPolicy.HTTPS, "core.kodera.test"),
            me = scriptedMe,
        )
        session.start()
        runMainUntil("restored") { session.phase == SessionPhase.SignedOut }
        session.signIn(communityIssuer, organisationId = secondOrg.id, organisationSlug = secondOrg.slug)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-bravo"))
        runMainUntil("bravo member loaded") { session.member is MemberState.Loaded }
        assertEquals(MemberState.Loaded("Atelier Owner", "Studio Bravo"), session.member)

        session.selectOrganisation(slug = pmeOrg.slug)
        runMainUntil("atelier member loaded") {
            session.member == MemberState.Loaded("Atelier Owner", "Atelier Bleu")
        }

        // Sign-out clears preferredOrganisationId / preferredSlug so subsequent plain sign-in defaults cleanly:
        session.signOut()
        runMainUntil("signed out") { session.phase == SessionPhase.SignedOut }
        session.signIn(communityIssuer)
        backend.awaitOpened()
        assertTrue(backend.answer("grant-default"))
        runMainUntil("default member loaded") { session.member is MemberState.Loaded }
        assertEquals(MemberState.Loaded("Atelier Owner", "Atelier Bleu"), session.member)
        session.close()
    }

    /**
     * When drain captures the ending session but key destruction refuses (leaving retirement pending),
     * the held sign-out worker still receives the captured session for Matrix logout.
     */
    @Test fun aDelayedSignOutLogsOutEndingMatrixSessionEvenAfterPartiallyFailedDrain() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logouts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val stub = io.kodera.android.client.MatrixHttpStub { request ->
            if (request.url.endsWith("/_matrix/client/v3/logout")) {
                logouts += request.authorizationHeader.orEmpty()
                io.kodera.android.client.MatrixHttpReply(200)
            } else io.kodera.android.client.MatrixHttpReply(404)
        }
        VaultedController(memberOf(workspaceA), revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }, matrixHttpStub = stub).use { f ->
            f.signIn("grant-old")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_partial_drain"), a) { true })
            f.restart()
            f.pushIdFile.writeText("push-device-old")

            f.controller.signOut()
            assertTrue(revoking.await(5, TimeUnit.SECONDS))
            f.keys.refuseDestroy = true
            f.signInWhileHeld("grant-new")
            assertEquals(emptyList<String>(), logouts.toList())

            release.countDown()
            f.drainWorkers()
            assertEquals(listOf("Bearer syt_partial_drain"), logouts.toList())
        }
    }

    /**
     * If deleting the unwiped marker fails because sessionDir is temporarily read-only or
     * unsearchable during settlement, the next workspace open/seal retries and clears the marker
     * once writes and search permissions recover.
     */
    @Test fun failedMarkerDeletionRemainsPendingUntilASubsequentSettleClearsIt() {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        VaultedController(
            memberOf(workspaceA),
            memberOf(workspaceA),
            memberOf(workspaceB),
            memberOf(workspaceA),
            memberOf(workspaceB),
            revokePush = { _, _ ->
            revoking.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }).use { f ->
            f.signIn("grant-old")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_marker_retry"), a) { true })
            f.pushIdFile.writeText("push-device-old")

            f.controller.signOut()
            assertTrue(revoking.await(5, TimeUnit.SECONDS))
            f.keys.refuseDestroy = true
            f.signInWhileHeld("grant-new")
            release.countDown()
            f.drainWorkers()
            assertTrue(f.unwipedMarker.exists())

            f.keys.refuseDestroy = false
            assertTrue(f.directory.setWritable(false))
            try {
                org.junit.Assume.assumeFalse("the test runs as a user that permissions apply to", f.directory.canWrite())
                f.controller.reloadMember(); f.settle()
                assertTrue("marker could not be deleted while dir was read-only", f.unwipedMarker.exists())
            } finally {
                f.directory.setWritable(true)
            }

            // Unsearchable sessionDir: File.exists() returns false, yet settlement must keep cleanup pending.
            assertTrue(f.directory.setExecutable(false, false))
            try {
                org.junit.Assume.assumeFalse(
                    "unsearchable sessionDir makes marker lookup fail cleanly",
                    java.nio.file.Files.exists(f.unwipedMarker.toPath()) ||
                        java.nio.file.Files.notExists(f.unwipedMarker.toPath()),
                )
                SessionController::class.java.getDeclaredMethod(
                    "settleDrainedRetirements",
                    io.kodera.android.client.RustSessionVault::class.java,
                ).apply { isAccessible = true }.invoke(f.controller, f.vault)
            } finally {
                f.directory.setExecutable(true, false)
            }
            assertTrue("marker stayed present after unsearchable dir settle", f.unwipedMarker.exists())

            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_replacement"), a) { true })
            f.controller.reloadMember(); f.settle()
            assertFalse("marker deletion retried and succeeded once dir recovered", f.unwipedMarker.exists())

            f.restart()
            assertTrue("replacement session survived cold start", f.controller.phase is SessionPhase.SignedIn)
            assertEquals("syt_replacement", f.vault.open(a)?.session?.accessToken)
        }
    }

    /**
     * When sessionStateDir is temporarily unsearchable at cold start, marker inspection yields
     * UNAVAILABLE and startup defers with session_not_wiped without setting vaultNotWiped or
     * scheduling a destructive wipe; once directory searchability returns, a subsequent start()
     * restores the intact saved session cleanly.
     */
    @Test fun anUnsearchableSessionDirectoryDuringStartupDefersRestoreWithoutWipingSavedSession() {
        VaultedController(
            memberOf(workspaceA),
            memberOf(workspaceA),
            memberOf(workspaceA),
        ).use { f ->
            f.signIn("grant-keep")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_keep"), a) { true })

            val restarted = f.replaceColdStartController()
            assertTrue(f.directory.setExecutable(false, false))
            try {
                org.junit.Assume.assumeFalse(
                    "unsearchable sessionDir makes marker lookup fail cleanly",
                    java.nio.file.Files.exists(f.unwipedMarker.toPath()) ||
                        java.nio.file.Files.notExists(f.unwipedMarker.toPath()),
                )
                restarted.start()
                runMainUntil("deferred restore") { restarted.phase == SessionPhase.SignedOut }
                f.drainWorkers()
                assertEquals(R.string.session_not_wiped, restarted.notice)
            } finally {
                f.directory.setExecutable(true, false)
            }

            restarted.start()
            runMainUntil("recovered restore") { restarted.phase !is SessionPhase.Restoring }
            restarted.onForeground()
            f.settle()

            assertTrue("saved session must restore once dir becomes searchable", restarted.phase is SessionPhase.SignedIn)
            assertNull(restarted.notice)
            assertFalse(f.unwipedMarker.exists())
            assertEquals("syt_keep", f.vault.open(a)?.session?.accessToken)
        }
    }

    /**
     * A late push registration from an ending owner racing signOut cannot persist its ID or advance
     * the lifecycle epoch after signOut invalidated ownership, leaving both identifier files deleted
     * even under direct contention on vaultStateLock.
     */
    @Test fun latePushRegistrationFromEndingOwnerCannotSuppressIdentifierCleanupAfterSignOut() {
        val registerStarted = CountDownLatch(1)
        val releaseRegister = CountDownLatch(1)
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val workerThread = java.util.concurrent.atomic.AtomicReference<Thread?>()
        VaultedController(
            memberOf(workspaceA),
            onRegisterPush = {
                workerThread.set(Thread.currentThread())
                registerStarted.countDown()
                check(releaseRegister.await(10, TimeUnit.SECONDS))
            },
        ).use { f ->
            f.signIn("grant-push")
            val a = f.binding(workspaceA)
            assertNotNull(f.vault.open(a))
            assertTrue(f.deviceIdFile.exists())

            val lockField = SessionController::class.java.getDeclaredField("vaultStateLock").apply {
                isAccessible = true
            }
            val lock = requireNotNull(lockField.get(f.controller))
            synchronized(lock) {
                f.controller.registerPushWakeup("push-race-id", url(ConnectionPolicy.HTTPS, "push.test") + "/ep", "p256dh", "auth") {
                    outcomes += it
                }
                assertTrue(registerStarted.await(5, TimeUnit.SECONDS))
                val regThread = checkNotNull(workerThread.get())
                releaseRegister.countDown()

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (regThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.onSpinWait()
                }
                assertEquals("worker must contend on vaultStateLock inside persistPushDeviceId",
                    Thread.State.BLOCKED, regThread.state)

                f.controller.signOut()
            }
            f.drainWorkers()

            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertEquals(listOf(false), outcomes.toList())
            assertFalse("stale push ID must not survive signOut", f.pushIdFile.exists())
            assertFalse("device ID must be cleaned up cleanly", f.deviceIdFile.exists())
        }
    }


    // ---- Matrix session exchange (SRV-ADR-0027), enabled in production ----

    private val tenantServer = "atelier.kodera.test"
    private val exchangedDevice = "KDR" + "C".repeat(26)
    private val exchangeUrl = url(ConnectionPolicy.HTTPS, "$tenantServer/_kodera/matrix/session")
    private val exchangeChannel = WorkspaceChannel("0192f3a4-5b6c-7d8e-9f01-23456789abcf", ChannelKind.TEXT, "General", null, "",
        WorkspaceChannelLifecycle.ACTIVE, ChannelRoomState.READY, isConfidential = false)

    /** The exchange service and the tenant's homeserver, scripted; every request is recorded. */
    private inner class ExchangeWorld(var exchangeStatus: Int = 200, var fallbackAvailable: Boolean = false, var enabled: Boolean = true,
        store: io.kodera.android.client.MatrixSessionExchangeDeadlines = io.kodera.android.client.MatrixSessionExchangeDeadlines.InMemory()) {
        /** The `Retry-After` every answer other than `200` carries. */
        @Volatile var retryAfter = "1"
        val exchangeRequests = java.util.concurrent.CopyOnWriteArrayList<io.kodera.android.client.MatrixHttpInspection>()
        val matrixRequests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val logouts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ssoOpens = AtomicInteger()
        val forcedRefreshes = AtomicInteger()
        @Volatile var refusedTokens = setOf<String>()
        /** Statuses answered in turn before [exchangeStatus] applies. */
        val statusScript = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        /** Runs on the worker before an exchange is answered, with its 1-based number. */
        @Volatile var beforeAnswer: (Int) -> Unit = {}
        /** Runs on the worker when the workspace-wide `/sync` arrives, before it is answered. */
        @Volatile var onWorkspaceSync: () -> Unit = {}
        /** Runs once a room `/sync` has been answered (its answer already decided). */
        @Volatile var onRoomSync: () -> Unit = {}
        /** Matrix's answer to `/refresh`; every body sent there is recorded. */
        @Volatile var refreshReply: () -> io.kodera.android.client.MatrixHttpReply =
            { io.kodera.android.client.MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray()) }
        val refreshBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Runs on the worker when the homeserver is asked to log a token out, before it answers. */
        @Volatile var onLogout: () -> Unit = {}
        private var issued = 0
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        @Volatile var offline = false
        @Volatile var beforePause: (io.kodera.android.client.SessionFence) -> Unit = {}
        @Volatile var signOutReply: () -> io.kodera.android.client.MatrixHttpReply =
            { io.kodera.android.client.MatrixHttpReply(204) }
        val revocations = java.util.concurrent.CopyOnWriteArrayList<io.kodera.android.client.MatrixHttpInspection>()
        val pushers = java.util.concurrent.CopyOnWriteArrayList<io.kodera.android.client.MatrixHttpInspection>()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val exchangeService = io.kodera.android.client.MatrixHttpStub { request ->
            if (offline) throw java.io.IOException("offline")
            if (request.url.endsWith("/sign-out")) {
                revocations += request
                return@MatrixHttpStub signOutReply()
            }
            if (request.url.endsWith("/pushers/set")) {
                if (request.authorizationHeader?.removePrefix("Bearer ") in refusedTokens)
                    return@MatrixHttpStub io.kodera.android.client.MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                pushers += request; events += "pusher"
                return@MatrixHttpStub io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray())
            }
            if (request.url.endsWith("/_matrix/client/v3/logout")) {
                logouts += request.authorizationHeader.orEmpty()
                return@MatrixHttpStub io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray())
            }
            exchangeRequests += request
            events += "exchange"
            beforeAnswer(exchangeRequests.size)
            val status = statusScript.poll() ?: exchangeStatus
            if (status != 200) io.kodera.android.client.MatrixHttpReply(status, "{}".toByteArray(),
                mapOf("Content-Type" to "application/problem+json", "Retry-After" to retryAfter))
            else io.kodera.android.client.MatrixHttpReply(200, ("""{"user_id":"@$vaultSubject:$tenantServer","device_id":"$exchangedDevice",""" +
                """"access_token":"syt_exchanged_${++issued}","refresh_token":"syr_exchanged","expires_in_ms":300000}""").toByteArray())
        }
        private fun clientOver(store: io.kodera.android.client.MatrixSessionExchangeDeadlines) =
            io.kodera.android.client.MatrixSessionExchangeClient(exchangeService, { clock.get() }, { millis, fence ->
                beforePause(fence)
                clock.addAndGet(millis)
            }, { 0.0 }, store)
        val client = clientOver(store)
        val wiring get() = MatrixSessionExchangeWiring(enabled, client) { fallbackAvailable }
        /** The same service as a new process sees it: a new client over [store] (a new store over the same files). */
        fun wiringOver(store: io.kodera.android.client.MatrixSessionExchangeDeadlines) =
            MatrixSessionExchangeWiring(enabled, clientOver(store)) { fallbackAvailable }
        val matrix = io.kodera.android.client.MatrixHttpStub { request ->
            val uri = java.net.URI(request.url)
            val bearer = request.authorizationHeader?.removePrefix("Bearer ")
            // The workspace-wide sync asks for no timeline at all; a room's asks for its latest events.
            val workspaceSync = uri.path == "/_matrix/client/v3/sync" && "\"limit\":0" in uri.query.orEmpty()
            if (workspaceSync) { events += "ready"; onWorkspaceSync() }
            matrixRequests += "${uri.host}${uri.path} ${bearer.orEmpty()}"
            val room = "!room:$tenantServer"
            val reply = when {
                uri.path.endsWith("/logout") -> {
                    logouts += request.authorizationHeader.orEmpty(); onLogout()
                    io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray())
                }
                bearer != null && bearer in refusedTokens -> io.kodera.android.client.MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                uri.path == "/_matrix/client/v3/refresh" -> { refreshBodies += request.bodyUtf8.orEmpty(); refreshReply() }
                uri.path.startsWith("/_matrix/client/v3/directory/room/") || uri.path.endsWith("/join") ->
                    io.kodera.android.client.MatrixHttpReply(200, """{"room_id":"$room"}""".toByteArray())
                uri.path == "/_matrix/client/v3/sync" -> io.kodera.android.client.MatrixHttpReply(200,
                    """{"next_batch":"s1","rooms":{"join":{"$room":{"state":{"events":[]},"timeline":{"events":[]}}}}}""".toByteArray())
                else -> io.kodera.android.client.MatrixHttpReply(404)
            }
            if (uri.path == "/_matrix/client/v3/sync" && !workspaceSync) onRoomSync()
            reply
        }
        val sso = io.kodera.android.client.MatrixSsoAuthorizer {
            ssoOpens.incrementAndGet()
            throw io.kodera.android.client.MatrixClientException(io.kodera.android.client.MatrixClientError.SSO_CALLBACK_UNAVAILABLE)
        }

        fun controller(vararg members: MeOutcome, slug: String = "atelier", url: String? = exchangeUrl,
            tenants: (String) -> io.kodera.android.client.TenantResolution =
                { io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant(slug, url)) },
            stateDir: java.io.File? = null,
            durableSignOut: Boolean = false,
            clockMs: () -> Long = System::currentTimeMillis,
            pusher: io.kodera.android.client.MatrixPusherRegistration? = null,
            revokePush: (io.kodera.android.client.PushWakeupCoordinator, String) -> Unit = { _, _ -> },
        ) = VaultedController(*members,
            matrixHttpStub = matrix, exchange = wiring, ssoAuthorizer = sso,
            tenants = tenants, stateDir = stateDir, durableSignOut = durableSignOut, clockMs = clockMs, pusher = pusher, revokePush = revokePush,
        ).also { f ->
            var n = 0
            f.browser.refreshAnswer = { grant, force ->
                if (force) forcedRefreshes.incrementAndGet()
                n++
                io.kodera.android.client.FreshToken("access-$n", StoredGrant(grant.issuer, "state-$n", grant.subject), "idt-$n")
            }
        }
    }

    private fun VaultedController.tenantBinding(server: String = tenantServer) = io.kodera.android.client.SessionVaultBinding(issuer,
        io.kodera.android.domain.VaultAccount(server, "@$vaultSubject:$server"), organisationA, "01935800-0000-7000-8000-000000000042")

    private fun VaultedController.openExchangeChannel(): ChannelConversationController {
        controller.openChannel(exchangeChannel, organisationA)
        val conversation = checkNotNull(controller.activeConversation)
        conversation.bootstrap()
        drainWorkers()
        return conversation
    }

    /**
     * Switched off, `/refresh` answers an unusable `200` and the channel closes while its rotation is being logged
     * out. The channel's own seal is refused then, but the spent refresh token is still dropped from the vault row
     * (fenced by the realm session, not the channel), so the reopened channel never sends it a second time.
     */
    @Test fun withTheSwitchOffAChannelClosedMidRefreshStillDropsTheSpentRefreshToken() {
        val world = ExchangeWorld(enabled = false)
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-spent")
            val a = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old"), a) { true })
            val conversation = f.openExchangeChannel()
            assertNull(conversation.messagesNotice)
            assertEquals(0, world.ssoOpens.get())
            world.refusedTokens = setOf("syt_old")
            world.refreshReply = {
                io.kodera.android.client.MatrixHttpReply(200, """{"access_token":"syt_new","refresh_token":123}""".toByteArray())
            }
            val closed = CountDownLatch(1)
            world.onLogout = {
                world.onLogout = {}
                mainQueue.add { f.controller.closeChannel(); closed.countDown() }
                assertTrue(closed.await(5, TimeUnit.SECONDS))
            }
            conversation.refreshSync(); f.drainWorkers()
            assertNull(f.controller.activeConversation)
            assertEquals(listOf("Bearer syt_new"), world.logouts.toList())
            val kept = checkNotNull(f.vault.open(a)?.session)
            assertEquals("syt_old", kept.accessToken)
            assertNull("the spent refresh token is gone from the vault", kept.refreshToken)
            f.openExchangeChannel()
            assertEquals("no second /refresh", 1, world.refreshBodies.size)
            assertEquals("the reopened channel signs in again instead", 1, world.ssoOpens.get())
        }
    }

    /**
     * Explicitly switched off for this test, nothing of the exchange runs even where Core advertises a valid URL:
     * no tenant read, no forced ID-token refresh, no exchange request, and the channel signs in to Matrix as before.
     */
    @Test fun withTheSwitchOffNothingOfTheExchangeRunsEvenWhereCoreAdvertisesAUrl() {
        assertTrue(io.kodera.android.client.MatrixSessionExchangeSwitch.isCompiledOn)
        val world = ExchangeWorld(enabled = false)
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-off")
            assertEquals(WorkspaceMessagesState.Idle, f.controller.workspaceMessages)
            val conversation = f.openExchangeChannel()
            assertEquals(0, f.tenantReads.get())
            assertEquals(0, world.forcedRefreshes.get())
            assertTrue(world.exchangeRequests.isEmpty())
            assertEquals("today's Matrix sign-in opens on its own", 1, world.ssoOpens.get())
            assertNull(conversation.messagesNotice)
            assertEquals(R.string.conversation_signin_return_failed, conversation.timelineErrorRes)
        }
    }

    /**
     * Switched on, the workspace's session is exchanged and synced as soon as the workspace loads, before any
     * channel opens, on the tenant's homeserver (its slug differs from the organisation's), with no browser.
     */
    @Test fun firstLaunchReachesASyncedWorkspaceOnTheTenantsHomeserverWithNoBrowser() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-on")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertNull("no channel is open", f.controller.activeConversation)
            assertEquals(1, f.tenantReads.get())
            val exchange = world.exchangeRequests.single()
            assertEquals(exchangeUrl, exchange.url)
            assertEquals("Bearer idt-1", exchange.authorizationHeader)
            val installation = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            assertEquals("""{"installation_id":"$installation","role":"app"}""", exchange.bodyUtf8)
            assertEquals(listOf("$tenantServer/_matrix/client/v3/sync syt_exchanged_1"), world.matrixRequests.toList())
            assertEquals(0, world.ssoOpens.get())
            assertEquals("syt_exchanged_1", f.vault.open(f.tenantBinding())?.session?.accessToken)
            assertNull("nothing is stored under the organisation's slug", f.vault.open(f.binding(workspaceA))?.session)

            // The channel uses the stored session: no second exchange, no browser.
            val conversation = f.openExchangeChannel()
            assertTrue(conversation.isBootstrapped)
            assertEquals(1, world.exchangeRequests.size)
            assertEquals(0, world.ssoOpens.get())
        }
    }

    /**
     * `403`: only the tenant homeserver's session goes, in the vault and in memory. Another homeserver's session,
     * the `installation_id` and the realm grant stay; polls and a reopened channel never send the refused session.
     */
    @Test fun accessEndedForgetsOnlyThatHomeserverAndKeepsTheRealmGrant() {
        val world = ExchangeWorld(exchangeStatus = 403)
        world.controller(memberOf(workspaceA)).use { f ->
            val tenant = f.tenantBinding()
            val other = f.tenantBinding("other-hs.kodera.test")
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_refused"), tenant) { true })
            assertTrue(f.vault.sealIfActive(f.persisted(other, "syt_other"), other) { true })
            val installation = checkNotNull(f.vault.open(tenant)).installationId
            world.refusedTokens = setOf("syt_refused")

            f.signIn("grant-403")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.ACCESS_ENDED), f.controller.workspaceMessages)
            assertNull(f.vault.open(tenant)?.session)
            assertEquals("syt_other", f.vault.open(other)?.session?.accessToken)
            assertEquals(installation, f.vault.open(tenant)?.installationId)
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
            assertTrue(f.service.isSignedIn)
            assertEquals(0, f.browser.revocations.get())

            world.matrixRequests.clear()
            val conversation = f.openExchangeChannel()
            assertEquals(io.kodera.android.client.MatrixClientError.ACCESS_ENDED, conversation.messagesNotice)
            assertEquals(R.string.messages_access_ended, conversation.timelineErrorRes)
            assertNull(conversation.messagesActionRes)
            val exchanges = world.exchangeRequests.size
            conversation.refreshAutomatically(); conversation.onForegroundChanged(false); conversation.onForegroundChanged(true)
            f.drainWorkers()
            assertEquals("a poll sends no new token", exchanges, world.exchangeRequests.size)
            assertTrue(world.matrixRequests.none { "syt_refused" in it })
            assertEquals(0, world.ssoOpens.get())
        }
    }

    /**
     * Where Core advertises a URL, the Matrix callback path never opens on its own: not at start-up, not when
     * the channel opens, not on a poll or a return to the foreground. Only "Open messages" opens it, and only
     * where the device can receive it; elsewhere the member sees "not available yet" with Try again.
     */
    @Test fun theCallbackPathOpensOnlyBehindOpenMessagesWhereItWorks() {
        val world = ExchangeWorld(exchangeStatus = 404, fallbackAvailable = true)
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-fallback")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.OPEN_MESSAGES_REQUIRED),
                f.controller.workspaceMessages)
            val conversation = f.openExchangeChannel()
            assertEquals(io.kodera.android.client.MatrixClientError.OPEN_MESSAGES_REQUIRED, conversation.messagesNotice)
            assertEquals(R.string.messages_open, conversation.messagesActionRes)
            conversation.refreshAutomatically()
            conversation.onForegroundChanged(false); conversation.onForegroundChanged(true)
            f.drainWorkers()
            assertEquals(0, world.ssoOpens.get())
            val exchanges = world.exchangeRequests.size

            conversation.retryByMember(); f.drainWorkers()
            assertEquals(1, world.ssoOpens.get())
            assertEquals("the member's tap opens the fallback without another token", exchanges, world.exchangeRequests.size)
        }
        val unsupported = ExchangeWorld(exchangeStatus = 405, fallbackAvailable = false)
        unsupported.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-unsupported")
            val conversation = f.openExchangeChannel()
            assertEquals(io.kodera.android.client.MatrixClientError.MESSAGES_UNAVAILABLE, conversation.messagesNotice)
            assertEquals(R.string.messages_not_available, conversation.timelineErrorRes)
            assertEquals(R.string.conversation_retry_send, conversation.messagesActionRes)
            conversation.retryByMember(); f.drainWorkers()
            assertEquals(0, unsupported.ssoOpens.get())
        }
        // No usable URL: still both gates, and nothing is sent anywhere.
        val unadvertised = ExchangeWorld(fallbackAvailable = true)
        unadvertised.controller(memberOf(workspaceA), url = url(ConnectionPolicy.HTTPS, "$tenantServer:443/_kodera/matrix/session")).use { f ->
            f.signIn("grant-unadvertised")
            val conversation = f.openExchangeChannel()
            assertEquals(io.kodera.android.client.MatrixClientError.OPEN_MESSAGES_REQUIRED, conversation.messagesNotice)
            assertTrue(unadvertised.exchangeRequests.isEmpty())
            assertEquals(0, unadvertised.forcedRefreshes.get())
            assertEquals(0, unadvertised.ssoOpens.get())
        }
    }

    /** A refused Matrix refresh leads to a silent re-exchange with a fresh ID token, and no prompt. */
    @Test fun aRefusedMatrixRefreshIsReExchangedSilently() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA)).use { f ->
            val tenant = f.tenantBinding()
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_stale"), tenant) { true })
            world.refusedTokens = setOf("syt_stale")
            f.signIn("grant-stale")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals("Bearer idt-1", world.exchangeRequests.single().authorizationHeader)
            assertEquals("syt_exchanged_1", f.vault.open(tenant)?.session?.accessToken)
            assertEquals(0, world.ssoOpens.get())
            assertTrue(f.controller.phase is SessionPhase.SignedIn)
        }
    }

    private val accessEnded = io.kodera.android.client.MatrixClientError.ACCESS_ENDED

    /**
     * The channel closes while its re-exchange is in flight, and `403` arrives after: the realm session is still
     * live, so the tenant's vault row is removed all the same, and only it.
     */
    @Test fun accessEndedAfterTheChannelClosedStillPurgesTheVaultRow() {
        val world = ExchangeWorld()
        world.statusScript += listOf(404, 403)
        world.controller(memberOf(workspaceA)).use { f ->
            val tenant = f.tenantBinding()
            val other = f.tenantBinding("other-hs.kodera.test")
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_refused"), tenant) { true })
            assertTrue(f.vault.sealIfActive(f.persisted(other, "syt_other"), other) { true })
            world.refusedTokens = setOf("syt_refused")
            f.signIn("grant-closed")
            f.drainWorkers()
            assertEquals("start-up met an unavailable exchange", 1, world.exchangeRequests.size)
            assertEquals("syt_refused", f.vault.open(tenant)?.session?.accessToken)
            // The channel's own exchange is answered only once the channel has closed.
            val closed = java.util.concurrent.CountDownLatch(1)
            world.beforeAnswer = { n ->
                if (n == 2) {
                    mainQueue.add { f.controller.closeChannel(); closed.countDown() }
                    assertTrue(closed.await(5, TimeUnit.SECONDS))
                }
            }
            f.controller.openChannel(exchangeChannel, organisationA)
            checkNotNull(f.controller.activeConversation).bootstrap()
            f.drainWorkers()
            assertNull(f.controller.activeConversation)
            assertEquals(2, world.exchangeRequests.size)
            assertNull("the ended session is gone from the vault", f.vault.open(tenant)?.session)
            assertEquals("syt_other", f.vault.open(other)?.session?.accessToken)
            assertTrue(f.service.isSignedIn)
        }
    }

    /**
     * The vault cannot be written when `403` arrives: the removal stays pending. Polls and a reopened channel
     * still end at access ended with no stale token sent, and the removal finishes once storage recovers.
     */
    @Test fun aFailedPurgeStaysPendingAndFinishesOnceStorageRecovers() {
        val world = ExchangeWorld(exchangeStatus = 403, fallbackAvailable = true)
        world.controller(memberOf(workspaceA)).use { f ->
            val tenant = f.tenantBinding()
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_refused"), tenant) { true })
            world.refusedTokens = setOf("syt_refused")
            // The first exchange is answered once storage has failed.
            world.beforeAnswer = { check(f.entries.setWritable(false)) }
            try {
                f.signIn("grant-unwritable")
                f.drainWorkers()
                assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
                world.beforeAnswer = {}
                f.entries.setWritable(true)
                assertEquals("the removal failed: the row is still there", "syt_refused", f.vault.open(tenant)?.session?.accessToken)
                f.entries.setWritable(false)

                world.matrixRequests.clear()
                val conversation = f.openExchangeChannel()
                assertEquals(accessEnded, conversation.messagesNotice)
                conversation.refreshSync(); f.drainWorkers()
                f.controller.closeChannel()
                val reopened = f.openExchangeChannel()
                reopened.retryByMember(); f.drainWorkers()
                assertEquals(accessEnded, reopened.messagesNotice)
                assertTrue("no stale bearer is sent", world.matrixRequests.isEmpty())
                assertEquals(1, world.exchangeRequests.size)
                assertEquals(0, world.ssoOpens.get())

                // Storage recovers: the next use removes the row, and still sends nothing.
                f.entries.setWritable(true)
                reopened.refreshSync(); f.drainWorkers()
                assertEquals(accessEnded, reopened.messagesNotice)
                assertNull(f.vault.open(tenant)?.session)
                assertTrue(world.matrixRequests.isEmpty())
            } finally { f.entries.setWritable(true) }
        }
    }

    /**
     * Workspace start-up and an open channel restored the same session. Start-up then meets `403`: the channel's
     * next poll observes it with no request, and reopening stops there instead of offering the interactive sign-in.
     */
    @Test fun accessEndedAtStartUpEndsItForTheChannelThatSharesTheSession() {
        val world = ExchangeWorld(exchangeStatus = 403, fallbackAvailable = true)
        world.controller(memberOf(workspaceA)).use { f ->
            val tenant = f.tenantBinding()
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_shared"), tenant) { true })
            val channelSynced = java.util.concurrent.CountDownLatch(1)
            var first = true
            world.onWorkspaceSync = {
                if (first) {
                    first = false
                    // While start-up's sync is in flight, a channel opens on the same session.
                    mainQueue.add {
                        f.controller.openChannel(exchangeChannel, organisationA)
                        checkNotNull(f.controller.activeConversation).bootstrap()
                    }
                    assertTrue(channelSynced.await(5, TimeUnit.SECONDS))
                    world.refusedTokens = setOf("syt_shared")
                }
            }
            world.onRoomSync = { channelSynced.countDown() }
            f.signIn("grant-shared")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            val conversation = checkNotNull(f.controller.activeConversation)
            assertTrue("the channel had loaded on the shared session", conversation.isBootstrapped)
            assertNull(f.vault.open(tenant)?.session)

            world.matrixRequests.clear()
            conversation.refreshSync(); f.drainWorkers()
            assertEquals(accessEnded, conversation.messagesNotice)
            assertEquals(R.string.messages_access_ended, conversation.headerStatusRes)
            f.controller.closeChannel()
            val reopened = f.openExchangeChannel()
            reopened.retryByMember(); f.drainWorkers()
            assertEquals(accessEnded, reopened.messagesNotice)
            assertNull(reopened.messagesActionRes)
            assertTrue("no stale bearer is sent", world.matrixRequests.isEmpty())
            assertEquals(1, world.exchangeRequests.size)
            assertEquals(0, world.ssoOpens.get())
        }
    }

    /**
     * Core's tenant read fails. An older session is stored under the organisation's slug (`acme-sa`), whose
     * tenant is `atelier`: start-up and the channel send nothing to `acme-sa` and open no browser on their own.
     */
    @Test fun aFailedTenantReadNeverSyncsTheOrganisationSlugsHomeserver() {
        val world = ExchangeWorld(fallbackAvailable = true)
        world.controller(memberOf(workspaceA), tenants = { io.kodera.android.client.TenantResolution.Unavailable }).use { f ->
            val legacy = f.binding(workspaceA)
            assertTrue(f.vault.sealIfActive(f.persisted(legacy, "syt_acme"), legacy) { true })
            f.signIn("grant-core-down")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.OPEN_MESSAGES_REQUIRED),
                f.controller.workspaceMessages)
            val conversation = f.openExchangeChannel()
            conversation.refreshAutomatically(); f.drainWorkers()
            assertEquals(io.kodera.android.client.MatrixClientError.OPEN_MESSAGES_REQUIRED, conversation.messagesNotice)
            assertTrue(world.matrixRequests.none { "acme-sa" in it })
            assertTrue(world.matrixRequests.isEmpty())
            assertEquals(0, world.ssoOpens.get())
            assertTrue(world.exchangeRequests.isEmpty())
        }
    }

    /** The tenant's slot cannot be read: Retry where no URL is advertised never opens a new sign-in over it. */
    @Test fun anUnreadableTenantSlotIsAnOutageNotAnEmptySlot() {
        val world = ExchangeWorld(fallbackAvailable = true)
        world.controller(memberOf(workspaceA), url = null).use { f ->
            val tenant = f.tenantBinding()
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_kept"), tenant) { true })
            f.signIn("grant-unreadable")
            f.drainWorkers()
            world.matrixRequests.clear()
            try {
                check(f.entries.setReadable(false) && f.entries.setExecutable(false) && f.entries.setWritable(false))
                val conversation = f.openExchangeChannel()
                assertNull(conversation.messagesNotice)
                assertEquals(R.string.conversation_load_error, conversation.timelineErrorRes)
                conversation.retryByMember(); f.drainWorkers()
                assertFalse(conversation.isBootstrapped)
            } finally { f.entries.setReadable(true); f.entries.setExecutable(true); f.entries.setWritable(true) }
            assertEquals(0, world.ssoOpens.get())
            assertTrue(world.exchangeRequests.isEmpty())
            assertEquals("syt_kept", f.vault.open(tenant)?.session?.accessToken)
        }
    }

    // ---- Round 3 ----

    /**
     * `403` with the vault unwritable, then a cold start. The new controller never restores or sends the ended
     * session (even where Core stops advertising the URL), finishes the removal, and a same-owner rebuild keeps
     * the account ended with no request.
     */
    @Test fun anEndedAccessHoldsAcrossAColdStartAndASameOwnerRebuild() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-state").toFile()
        val world = ExchangeWorld(exchangeStatus = 403, fallbackAvailable = true,
            store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        val advertisedUrl = java.util.concurrent.atomic.AtomicReference<String?>(exchangeUrl)
        world.controller(memberOf(workspaceA), tenants = {
            io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisedUrl.get()))
        }).use { f ->
            val tenant = f.tenantBinding()
            assertTrue(f.vault.sealIfActive(f.persisted(tenant, "syt_refused"), tenant) { true })
            world.refusedTokens = setOf("syt_refused")
            world.beforeAnswer = { check(f.entries.setWritable(false)) }
            try {
                f.signIn("grant-restart")
                f.drainWorkers()
                assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            } finally { f.entries.setWritable(true) }
            world.beforeAnswer = {}
            assertEquals("the removal failed: the row is still there", "syt_refused", f.vault.open(tenant)?.session?.accessToken)

            advertisedUrl.set(null)
            world.matrixRequests.clear()
            f.restart()
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            val conversation = f.openExchangeChannel()
            conversation.retryByMember(); f.drainWorkers()
            assertEquals(accessEnded, conversation.messagesNotice)
            assertTrue("the ended session is never sent", world.matrixRequests.isEmpty())
            assertEquals(1, world.exchangeRequests.size)
            assertEquals(0, world.ssoOpens.get())
            assertNull("the earlier process's removal is finished", f.vault.open(tenant)?.session)

            advertisedUrl.set(exchangeUrl)
            f.controller.closeChannel()
            f.controller.enter(checkNotNull(f.service.captureAcceptedOwner()), refreshFirst = false)
            f.settle()
            assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            assertEquals(1, world.exchangeRequests.size)
            assertTrue(world.matrixRequests.isEmpty())
        }
    }

    /** Start-up met a long `429`: returning to the foreground after it is due runs the silent start-up again. */
    @Test fun aTransientStartUpFailureRunsAgainOnTheNextForegroundEntry() {
        val world = ExchangeWorld()
        world.statusScript += 429
        world.retryAfter = "600"
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-later")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.TRY_LATER), f.controller.workspaceMessages)
            assertEquals(1, world.exchangeRequests.size)

            // Back before the deadline: the start-up runs again, but nothing is sent before it is due.
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.TRY_LATER), f.controller.workspaceMessages)
            assertEquals(1, world.exchangeRequests.size)

            world.clock.addAndGet(600_000L)
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals(2, world.exchangeRequests.size)
            assertEquals(0, world.ssoOpens.get())
        }
    }

    // ---- Round 4 ----

    /**
     * Signed out while the exchange store is read-only: its clean-up cannot finish, and stays owed across a
     * restart. While it cannot finish, the next sign-in fails closed with nothing sent; once storage recovers,
     * the old records go first, and the ended access of the earlier session is not revived for the new one.
     */
    @Test fun aSignOutWhoseExchangeCleanUpFailsFinishesItBeforeTheNextSessionReadsTheStore() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-retire").toFile()
        val world = ExchangeWorld(exchangeStatus = 403, store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-ended")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            val recorded = exchangeState.listFiles()!!.size
            assertTrue("the ended access is recorded", recorded >= 2)
            fun flags() = f.directory.listFiles()!!.filter { it.name.startsWith("exchange-cleanup-") }
            try {
                check(exchangeState.setWritable(false, false))
                f.controller.signOut()
                f.drainWorkers()
                assertEquals("the clean-up could not remove the records", recorded, exchangeState.listFiles()!!.size)
                assertEquals("the clean-up is owed on disk", 1, flags().size)

                // A new process, storage still refusing: the next sign-in fails closed and sends nothing.
                world.exchangeStatus = 200
                f.exchange = world.wiringOver(io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
                f.restart()
                f.signIn("grant-blocked")
                f.drainWorkers()
                assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE),
                    f.controller.workspaceMessages)
                assertEquals(1, world.exchangeRequests.size)
                assertTrue(world.matrixRequests.isEmpty())
                assertEquals(1, flags().size)
            } finally { exchangeState.setWritable(true, false) }

            // Storage recovers: the old records go before anything is read, and the new session is not ended.
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals(2, world.exchangeRequests.size)
            assertTrue(flags().isEmpty())
            assertEquals(listOf("$tenantServer/_matrix/client/v3/sync syt_exchanged_1"), world.matrixRequests.toList())
        }
    }

    /** Within one process too: a clean-up that failed at sign-out is finished by the next sign-in once it can be. */
    @Test fun aFailedExchangeCleanUpIsFinishedByTheNextSignInOfTheSameProcess() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-retire-live").toFile()
        val world = ExchangeWorld(exchangeStatus = 403, store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-ended")
            f.drainWorkers()
            try {
                check(exchangeState.setWritable(false, false))
                f.controller.signOut()
                f.drainWorkers()
            } finally { exchangeState.setWritable(true, false) }
            assertTrue(exchangeState.listFiles()!!.isNotEmpty())
            world.exchangeStatus = 200
            f.signIn("grant-next")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertTrue(f.directory.listFiles()!!.none { it.name.startsWith("exchange-cleanup-") })
            // Only the new session's own records are left, and a new process reads no ended access from them.
            val reopened = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState)
            val scope = reopened.beginSession(issuer, vaultSubject)
            assertEquals(io.kodera.android.client.MatrixExchangeAccountState(), reopened.readAccount(scope, tenantServer))
        }
    }

    /** A transient workspace start-up that runs again on each return to the foreground leaves no registration behind. */
    @Test fun workspaceStartUpRetriesReleaseTheirSessionFenceRegistrations() {
        val world = ExchangeWorld(exchangeStatus = 429)
        world.retryAfter = "600"
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-retries")
            f.drainWorkers()
            val tryLater = WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.TRY_LATER)
            assertEquals(tryLater, f.controller.workspaceMessages)
            val baseline = f.controller.sessionFenceCancellations
            repeat(5) { f.controller.onBackground(); f.controller.onForeground(); f.settle() }
            assertEquals(tryLater, f.controller.workspaceMessages)
            assertEquals("each run released the previous run's registration", baseline, f.controller.sessionFenceCancellations)
        }
    }

    // ---- Round 5 ----

    private fun java.io.File.mode(mode: String) =
        java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString(mode))

    /** The session directory refuses the clean-up flag of [issuer] (a directory holds its name); nothing else. */
    private fun VaultedController.blockCleanUpFlag(): java.io.File = java.io.File(directory, "exchange-cleanup-" +
        java.security.MessageDigest.getInstance("SHA-256").digest(issuer.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) } + ".flag").also { check(it.mkdir()) }

    /**
     * Signed out while the session directory refuses the clean-up flag, the exchange store still writable: the
     * clean-up runs at once, so no stop before the worker can revive the ended access, and nothing is owed.
     */
    @Test fun aSignOutThatCannotFlagItsCleanUpRemovesTheExchangeStateAtOnce() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-unflagged").toFile()
        val world = ExchangeWorld(exchangeStatus = 403, store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-ended")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Failed(accessEnded), f.controller.workspaceMessages)
            assertTrue("the ended access is recorded", exchangeState.listFiles()!!.isNotEmpty())
            val blocker = f.blockCleanUpFlag()
            f.controller.signOut()
            assertTrue("removed before sign-out returns, not left to the worker", exchangeState.listFiles()!!.isEmpty())
            f.drainWorkers()
            assertFalse("nothing is owed", blocker.exists())
            assertNotEquals(R.string.session_not_wiped, f.controller.notice)

            // A new process: no stale access-ended comes back for the next session.
            world.exchangeStatus = 200
            f.exchange = world.wiringOver(io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
            f.restart()
            f.signIn("grant-next")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals(2, world.exchangeRequests.size)
        }
    }

    /**
     * Neither the clean-up flag nor the removal can be committed at sign-out: the sign-out says its wipe is
     * incomplete, and the next sign-in of the same process fails closed, sending nothing, until storage recovers.
     */
    @Test fun aSignOutThatCanNeitherFlagNorRemoveItsExchangeStateReportsAnIncompleteWipe() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-unflagged-ro").toFile()
        val world = ExchangeWorld(exchangeStatus = 403, store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-ended")
            f.drainWorkers()
            val recorded = exchangeState.listFiles()!!.size
            try {
                f.blockCleanUpFlag()
                exchangeState.mode("r-x------")
                f.controller.signOut()
                f.drainWorkers()
                runMainUntil("incomplete wipe reported") { f.controller.notice == R.string.session_not_wiped }
                assertEquals("nothing was removed", recorded, exchangeState.listFiles()!!.size)

                world.exchangeStatus = 200
                f.signIn("grant-blocked")
                f.drainWorkers()
                assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE),
                    f.controller.workspaceMessages)
                assertEquals("no exchange is sent over unretired state", 1, world.exchangeRequests.size)
                assertTrue(world.matrixRequests.isEmpty())
            } finally { exchangeState.mode("rwx------") }
            // Storage recovers: the old records go first, and the new session is not ended.
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals(2, world.exchangeRequests.size)
        }
    }

    /** A retired owner's late tenant is refused and never replaces the tenant a newer session remembers. */
    @Test fun aRetiredOwnersLateTenantNeverReplacesTheActiveSessionsTenant() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            val retired = checkNotNull(f.service.captureAcceptedOwner())
            f.controller.signOut()
            f.drainWorkers()
            f.signIn("grant-second")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals("atelier", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
            assertNotSame(retired, f.service.captureAcceptedOwner())

            assertFalse(f.controller.rememberExchangeTenant(retired, vaultSubject, organisationA, "stale-tenant"))
            assertEquals("atelier", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
            // The active owner still keeps its own.
            assertTrue(f.controller.rememberExchangeTenant(checkNotNull(f.service.captureAcceptedOwner()), vaultSubject,
                organisationA, "atelier-two"))
            assertEquals("atelier-two", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
        }
    }

    /** Delegates to [inner], counting every read of a tenant record. */
    private class CountingStore(private val inner: io.kodera.android.client.MatrixSessionExchangeDeadlines) :
        io.kodera.android.client.MatrixSessionExchangeDeadlines by inner {
        val tenantLoads = AtomicInteger()
        override fun load(scope: io.kodera.android.client.MatrixExchangeScope, record: String): String? {
            if (record.startsWith("tenant\n")) tenantLoads.incrementAndGet()
            return inner.load(scope, record)
        }
    }

    /**
     * Delegates to [inner]. An armed [pauseAfterTenant] runs once, right after a tenant slug was written; with
     * [failTenantWrites], a tenant slug that reached [inner] is then reported as not made durable.
     */
    private class FlakyTenantStore(private val inner: io.kodera.android.client.MatrixSessionExchangeDeadlines) :
        io.kodera.android.client.MatrixSessionExchangeDeadlines by inner {
        @Volatile var pauseAfterTenant: (() -> Unit)? = null
        @Volatile var failTenantWrites = false
        override fun store(scope: io.kodera.android.client.MatrixExchangeScope, record: String, value: String?): Boolean {
            val written = inner.store(scope, record, value)
            if (record.startsWith("tenant\n")) {
                synchronized(this) { pauseAfterTenant.also { pauseAfterTenant = null } }?.invoke()
                if (failTenantWrites) throw io.kodera.android.client.MatrixExchangeStorageException("directory sync failed")
            }
            return written
        }
    }

    /** Delegates to [inner]; an armed [pauseAfterTenant] runs once, right after a tenant slug was written. */
    private class PausingStore(private val inner: io.kodera.android.client.MatrixSessionExchangeDeadlines) :
        io.kodera.android.client.MatrixSessionExchangeDeadlines by inner {
        @Volatile var pauseAfterTenant: (() -> Unit)? = null
        /** The realm session that last wrote a tenant slug. */
        @Volatile var lastTenantScope: io.kodera.android.client.MatrixExchangeScope? = null
        override fun store(scope: io.kodera.android.client.MatrixExchangeScope, record: String, value: String?): Boolean {
            val written = synchronized(this) { inner.store(scope, record, value).also { if (it && record.startsWith("tenant\n")) lastTenantScope = scope } }
            if (record.startsWith("tenant\n")) synchronized(this) { pauseAfterTenant.also { pauseAfterTenant = null } }?.invoke()
            return written
        }
    }

    /**
     * Owner A's slug reaches the disk, and A pauses before publishing it. Sign-out retires A and clears the
     * shared state; owner B (the same member) signs in and remembers its own tenant. A resumes: it publishes
     * nothing, and B's tenant stands.
     */
    @Test fun aRetiredOwnerPausedAfterItsTenantWriteNeverOverwritesTheReplacementsTenant() {
        val store = PausingStore(io.kodera.android.client.MatrixSessionExchangeDeadlines.InMemory())
        val world = ExchangeWorld(store = store)
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            val retired = checkNotNull(f.service.captureAcceptedOwner())
            val written = java.util.concurrent.CountDownLatch(1)
            val resume = java.util.concurrent.CountDownLatch(1)
            store.pauseAfterTenant = { written.countDown(); resume.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val late = pool.submit<Boolean> { f.controller.rememberExchangeTenant(retired, vaultSubject, organisationA, "stale-tenant") }
                assertTrue("A's slug is on disk", written.await(10, java.util.concurrent.TimeUnit.SECONDS))
                f.controller.signOut()
                f.drainWorkers()
                f.signIn("grant-second")
                f.drainWorkers()
                assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
                assertNotSame(retired, f.service.captureAcceptedOwner())
                assertEquals("atelier", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
                resume.countDown()
                assertFalse("the retired owner publishes nothing", late.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("B's tenant stands", "atelier", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
            } finally {
                resume.countDown()
                pool.shutdownNow()
            }
        }
    }

    /**
     * Two resolutions of the same active owner keep different slugs at once: `old` reaches the disk and pauses
     * before it is published, while `new` is asked for. Whatever the order, the slug kept in memory is the one
     * the last write left on disk.
     */
    @Test fun concurrentTenantWritesOfOneOwnerKeepMemoryAndDiskTheSame() {
        val store = PausingStore(io.kodera.android.client.MatrixSessionExchangeDeadlines.InMemory())
        val world = ExchangeWorld(store = store)
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            val written = java.util.concurrent.CountDownLatch(1)
            val resume = java.util.concurrent.CountDownLatch(1)
            store.pauseAfterTenant = { written.countDown(); resume.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit<Boolean> { f.controller.rememberExchangeTenant(owner, vaultSubject, organisationA, "old") }
                assertTrue("`old` is on disk", written.await(10, java.util.concurrent.TimeUnit.SECONDS))
                val secondThread = java.util.concurrent.atomic.AtomicReference<Thread>()
                val second = pool.submit<Boolean> {
                    secondThread.set(Thread.currentThread())
                    f.controller.rememberExchangeTenant(owner, vaultSubject, organisationA, "new")
                }
                // `new` either finishes on its own (nothing serialises it) or waits behind `old`.
                val deadline = System.nanoTime() + 10_000_000_000L
                while (!second.isDone && secondThread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
                resume.countDown()
                assertTrue(first.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(second.get(10, java.util.concurrent.TimeUnit.SECONDS))
                val onDisk = store.readTenant(checkNotNull(store.lastTenantScope), organisationA)
                assertEquals("new", onDisk)
                assertEquals("memory matches the disk", onDisk,
                    f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
            } finally {
                resume.countDown()
                pool.shutdownNow()
            }
        }
    }

    /**
     * A retired owner asking for an account after sign-out is refused, and leaves nothing in the shared map: the
     * replacement session of the same member gets an account bound to its own realm session, which records.
     */
    @Test fun aRetiredOwnersAccountRequestNeverRegistersItsClosuresForTheReplacement() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            val retired = checkNotNull(f.service.captureAcceptedOwner())
            f.controller.signOut()
            f.drainWorkers()
            f.signIn("grant-second")
            f.drainWorkers()
            val active = checkNotNull(f.service.captureAcceptedOwner())
            assertNotSame(retired, active)
            val other = "other.kodera.test"
            val refused = org.junit.Assert.assertThrows(io.kodera.android.client.MatrixClientException::class.java) {
                f.controller.exchangeAccount(retired, vaultSubject, organisationA, other)
            }
            assertEquals(io.kodera.android.client.MatrixClientError.SIGNED_OUT, refused.reason)
            val account = f.controller.exchangeAccount(active, vaultSubject, organisationA, other)
            // Bound to the active realm session: its refusal is kept, never refused as a retired owner's would be.
            account.markRefused("syt-probe")
            assertTrue(account.isRefused("syt-probe"))
            assertFalse(account.isAccessEnded)
            assertSame(account, f.controller.exchangeAccount(active, vaultSubject, organisationA, other))
        }
    }

    // ---- Round 9 ----

    /**
     * Switched off, `/refresh` answers an unusable `200` and the logout of that rotation stays blocked. The channel
     * closes and reopens meanwhile: the reopened channel never sends the spent refresh token, whether the vault row
     * already lost it (stripped on the answer, before the logout) or the strip could not be written (the realm
     * session's shared record of spent tokens stands in).
     */
    @Test fun withTheSwitchOffAChannelReopenedWhileTheLogoutIsBlockedNeverResendsTheSpentToken() {
        for (stripLands in listOf(true, false)) {
            val world = ExchangeWorld(enabled = false)
            world.controller(memberOf(workspaceA)).use { f ->
                f.signIn("grant-blocked")
                val a = f.binding(workspaceA)
                assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_old"), a) { true })
                val conversation = f.openExchangeChannel()
                assertNull(conversation.messagesNotice)
                world.refusedTokens = setOf("syt_old")
                world.refreshReply = {
                    io.kodera.android.client.MatrixHttpReply(200, """{"access_token":"syt_new","refresh_token":123}""".toByteArray())
                }
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                world.onLogout = { world.onLogout = {}; entered.countDown(); release.await(10, TimeUnit.SECONDS) }
                try {
                    if (!stripLands) check(f.entries.setWritable(false, false))
                    conversation.refreshSync()
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    assertEquals("stripLands=$stripLands", if (stripLands) null else "syr_syt_old",
                        f.vault.open(a)?.session?.refreshToken)
                    val held = f.runningTasks()
                    f.controller.closeChannel()
                    f.controller.openChannel(exchangeChannel, organisationA)
                    checkNotNull(f.controller.activeConversation).bootstrap()
                    f.awaitWorkersExcept(held)
                    assertEquals("stripLands=$stripLands: no second /refresh", 1, world.refreshBodies.size)
                    assertTrue(world.matrixRequests.none { "/refresh" in it && "syt_old" in it })
                } finally {
                    release.countDown()
                    f.entries.setWritable(true, false)
                }
                f.drainWorkers()
                assertEquals(listOf("Bearer syt_new"), world.logouts.toList())
                assertEquals(1, world.refreshBodies.size)
            }
        }
    }

    /**
     * The remembered tenant read from disk once, as absent, is held as absent: a sibling's slug that reaches the disk
     * while a transport holds the publication read lock (the sibling waits to publish) stays unseen there, so two
     * reads of that section agree. Once the sibling publishes it, every read sees it, and the next sync of a channel
     * whose tenant read fails stops on that tenant's end with nothing sent.
     */
    @Test fun aTenantWrittenToDiskButNotYetPublishedStaysUnseenUnderThePublicationReadLock() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-tenant-cache").toFile()
        val store = CountingStore(io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState))
        val world = ExchangeWorld(store = store)
        world.controller(memberOf(workspaceA), tenants = { io.kodera.android.client.TenantResolution.Unavailable }).use { f ->
            f.signIn("grant-cache")
            f.drainWorkers()
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            assertNull("nothing is remembered yet", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisationA))
            val lock = f.controller.exchangeTenantPublishLock
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                lock.readLock().lock()
                val sibling = try {
                    assertNull("read once from disk: absent", f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisationA))
                    val loadsAfterFirstRead = store.tenantLoads.get()
                    assertTrue("the first lookup read the disk", loadsAfterFirstRead > 0)
                    val filesBefore = exchangeState.list().orEmpty().toSet()
                    val sibling = pool.submit<Boolean> {
                        f.controller.rememberExchangeTenant(owner, vaultSubject, organisationA, "atelier").also {
                            // Ended by the sibling right as it publishes.
                            f.controller.exchangeAccount(owner, vaultSubject, organisationA, tenantServer).markEndedNow()
                        }
                    }
                    val deadline = System.nanoTime() + 10_000_000_000L
                    while (!lock.hasQueuedThreads() && System.nanoTime() < deadline) Thread.sleep(5)
                    assertTrue("the sibling waits to publish", lock.hasQueuedThreads())
                    assertEquals("it waits before its slug reaches the disk", filesBefore, exchangeState.list().orEmpty().toSet())
                    assertNull("the second read of the section agrees with the first",
                        f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisationA))
                    assertEquals("known absent: no further disk read", loadsAfterFirstRead, store.tenantLoads.get())
                    sibling
                } finally { lock.readLock().unlock() }
                assertTrue(sibling.get(10, TimeUnit.SECONDS))
            } finally { pool.shutdownNow() }
            val loadsBeforePublishedRead = store.tenantLoads.get()
            assertEquals("atelier", f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisationA))
            assertEquals("a published tenant is read from memory", loadsBeforePublishedRead, store.tenantLoads.get())
            world.matrixRequests.clear()
            val conversation = f.openExchangeChannel()
            assertEquals(io.kodera.android.client.MatrixClientError.ACCESS_ENDED, conversation.messagesNotice)
            assertTrue("nothing is sent", world.matrixRequests.isEmpty())
        }
    }

    /**
     * A sign-out's clean-up flag is durable only once its directory is: the parents of every directory created for
     * it are synced outermost first, then the directory after the flag is written. Its deletion syncs the directory too.
     */
    @Test fun theCleanUpFlagsCreationAndDeletionSyncTheirDirectories() {
        val root = java.nio.file.Files.createTempDirectory("flag-dirs").toFile()
        val dir = java.io.File(root, "state/a")
        val world = ExchangeWorld(store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(
            java.nio.file.Files.createTempDirectory("flag-exchange").toFile()))
        world.controller(memberOf(workspaceA), stateDir = dir).use { f ->
            f.signIn("grant-flag")
            f.drainWorkers()
            // Gone before the sign-out: the flag's write creates it again.
            java.io.File(root, "state").deleteRecursively()
            val flagSyncs = java.util.concurrent.CopyOnWriteArrayList<Pair<java.nio.file.Path, Boolean>>()
            f.syncDirectory = { path -> flagSyncs += path to (dir.listFiles().orEmpty().any { it.name.startsWith("exchange-cleanup-") }) }
            f.controller.signOut()
            f.drainWorkers()
            val paths = flagSyncs.map { it.first }
            val created = listOf(root, java.io.File(root, "state"), dir).map { it.toPath() }
            assertEquals("the created directories' parents, outermost first, then the directory",
                created, paths.filter { it in created }.take(3))
            assertEquals("the directory is synced once the flag is in it", dir.toPath() to true,
                flagSyncs.first { it.first == dir.toPath() })
            assertTrue("the flag is gone", dir.listFiles().orEmpty().none { it.name.startsWith("exchange-cleanup-") })
            assertEquals("its deletion synced the directory", dir.toPath() to false, flagSyncs.last())
        }
    }

    /**
     * The flag's deletion lands but its directory sync fails: the clean-up stays owed. The next session's first use
     * retries that sync (failing closed while it fails), and only a sync that succeeds settles the debt.
     */
    @Test fun aFlagDeletionWhoseDirectorySyncFailsKeepsTheCleanUpOwed() {
        val world = ExchangeWorld(store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(
            java.nio.file.Files.createTempDirectory("flag-delete").toFile()))
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            fun flagged() = f.directory.listFiles()!!.any { it.name.startsWith("exchange-cleanup-") }
            val deletionSyncs = AtomicInteger()
            val failing = java.util.concurrent.atomic.AtomicBoolean(true)
            f.syncDirectory = { path ->
                if (path == f.directory.toPath() && !flagged()) {
                    deletionSyncs.incrementAndGet()
                    if (failing.get()) throw java.io.IOException("sync refused")
                }
            }
            f.controller.signOut()
            f.drainWorkers()
            assertFalse("the flag itself is deleted", flagged())
            assertEquals("its directory sync was tried", 1, deletionSyncs.get())

            f.signIn("grant-second")
            f.drainWorkers()
            assertEquals("the owed sync is retried before the store is read, and fails closed",
                WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE), f.controller.workspaceMessages)
            assertTrue(deletionSyncs.get() >= 2)
            val exchanges = world.exchangeRequests.size

            failing.set(false)
            val before = deletionSyncs.get()
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals("the owed sync ran once more, and settled the debt", before + 1, deletionSyncs.get())
            assertEquals(exchanges + 1, world.exchangeRequests.size)
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals("nothing more is owed", before + 1, deletionSyncs.get())
        }
    }
    // ---- Round 10 ----

    /**
     * Nothing is held in memory yet for the organisation when a writer's slug reaches the disk and the writer pauses
     * before publishing it. A first lookup meanwhile finds what was published before (none), never that incoming slug.
     */
    @Test fun aFirstLookupNeverReadsAWritersIncomingSlug() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-tenant-incoming").toFile()
        val disk = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState)
        val store = FlakyTenantStore(disk)
        val world = ExchangeWorld(store = store)
        val organisation = "0b7c1f2e-3d4a-4b5c-8d6e-7f8091a2b3c4"
        world.controller(memberOf(workspaceA), tenants = { io.kodera.android.client.TenantResolution.Unavailable }).use { f ->
            f.signIn("grant-incoming")
            f.drainWorkers()
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            assertEquals(io.kodera.android.client.MatrixTenantLookup.Unloaded,
                f.controller.exchangeTenantLookup(issuer, vaultSubject, organisation))
            val written = CountDownLatch(1)
            val resume = CountDownLatch(1)
            store.pauseAfterTenant = { written.countDown(); resume.await(10, TimeUnit.SECONDS) }
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val writer = pool.submit<Boolean> { f.controller.rememberExchangeTenant(owner, vaultSubject, organisation, "incoming") }
                assertTrue("the incoming slug is on disk", written.await(10, TimeUnit.SECONDS))
                // The lookup finds what was published before the write (none), never the unpublished slug.
                val reader = pool.submit<String?> { f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisation) }
                assertNull("the lookup never returns the unpublished slug", reader.get(10, TimeUnit.SECONDS))
                assertNull("nothing is published yet", f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisation))
                resume.countDown()
                assertTrue(writer.get(10, TimeUnit.SECONDS))
                assertEquals("published, then read", "incoming",
                    f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisation))
            } finally {
                resume.countDown()
                pool.shutdownNow()
            }
        }
    }

    /**
     * Nothing is held in memory yet when a writer's slug reaches the disk but its write fails (its directory sync).
     * The first lookup afterwards finds what was published before (none), never the slug of the failed write.
     */
    @Test fun aFirstLookupAfterAFailedWriteNeverReturnsItsSlug() {
        val exchangeState = java.nio.file.Files.createTempDirectory("exchange-tenant-failed").toFile()
        val disk = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(exchangeState)
        val store = FlakyTenantStore(disk)
        val world = ExchangeWorld(store = store)
        val organisation = "0b7c1f2e-3d4a-4b5c-8d6e-7f8091a2b3c5"
        world.controller(memberOf(workspaceA), tenants = { io.kodera.android.client.TenantResolution.Unavailable }).use { f ->
            f.signIn("grant-failed")
            f.drainWorkers()
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            assertEquals(io.kodera.android.client.MatrixTenantLookup.Unloaded,
                f.controller.exchangeTenantLookup(issuer, vaultSubject, organisation))
            store.failTenantWrites = true
            org.junit.Assert.assertThrows(io.kodera.android.client.MatrixExchangeStorageException::class.java) {
                f.controller.rememberExchangeTenant(owner, vaultSubject, organisation, "failed")
            }
            store.failTenantWrites = false
            val realm = disk.beginSession(issuer, vaultSubject)
            assertEquals("the failed slug did reach the disk", "failed", disk.readTenant(realm, organisation))
            assertNull("the first lookup finds what was published before",
                f.controller.readRememberedExchangeTenant(owner, vaultSubject, organisation))
            assertNull(f.controller.rememberedExchangeTenant(issuer, vaultSubject, organisation))
        }
    }

    /**
     * The flag's deletion lands but its directory sync fails, and the process stops. A fresh controller over the same
     * session directory finds no flag, yet still owes that sync: the next session's first use tries it and fails
     * closed while it fails, and settles once a sync succeeds.
     */
    @Test fun aFlagDeletionSyncOwedAcrossARestartIsRetriedBeforeTheStoreIsRead() {
        val world = ExchangeWorld(store = io.kodera.android.client.FileMatrixSessionExchangeDeadlines(
            java.nio.file.Files.createTempDirectory("flag-delete-restart").toFile()))
        world.controller(memberOf(workspaceA), memberOf(workspaceA)).use { f ->
            f.signIn("grant-first")
            f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            fun flagged() = f.directory.listFiles()!!.any { it.name.startsWith("exchange-cleanup-") }
            val deletionSyncs = AtomicInteger()
            val failing = java.util.concurrent.atomic.AtomicBoolean(true)
            f.syncDirectory = { path ->
                if (path == f.directory.toPath() && !flagged()) {
                    deletionSyncs.incrementAndGet()
                    if (failing.get()) throw java.io.IOException("sync refused")
                }
            }
            f.controller.signOut()
            f.drainWorkers()
            assertFalse("the flag itself is deleted", flagged())
            assertEquals("its directory sync was tried", 1, deletionSyncs.get())

            f.restart()
            val afterRestart = deletionSyncs.get()
            f.signIn("grant-second")
            f.drainWorkers()
            assertEquals("the fresh controller retries the owed sync, and fails closed",
                WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE), f.controller.workspaceMessages)
            assertTrue("the sync was attempted", deletionSyncs.get() > afterRestart)

            failing.set(false)
            val before = deletionSyncs.get()
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals("the owed sync ran once more, and settled", before + 1, deletionSyncs.get())
            f.controller.onBackground(); f.controller.onForeground(); f.settle()
            assertEquals("nothing more is owed", before + 1, deletionSyncs.get())
        }
    }
    @Test fun offlineSignOutSealsTheOldInstallationBeforeWipingAndFinishesOnNextStart() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-offline")
            val old = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            world.offline = true
            f.controller.signOut()
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertNull(f.controller.activeConversation)
            f.drainWorkers()
            assertFalse(f.entryFile.exists())
            assertEquals(old, checkNotNull(f.intents).pending().single().installationId)
            world.offline = false
            f.restart()
            assertTrue(f.intents.pending().isEmpty())
            assertEquals(listOf("Bearer syt_exchanged_1"), world.logouts.toList())
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertFalse(f.controller.signOutFinishing)
            assertTrue("a cold start has no retained grant for exchange sign-out", world.revocations.isEmpty())
        }
    }

    @Test fun twentyHourForegroundRenewalKeepsTheInstallationAndSetsPusherBeforeReady() {
        val world = ExchangeWorld()
        val pusher = io.kodera.android.client.MatrixPusherRegistration("test-pushkey", "io.kodera.app", url(ConnectionPolicy.HTTPS, "push.kodera.test/notify"))
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, pusher = pusher).use { f ->
            f.signIn("grant-renew")
            val first = checkNotNull(f.vault.open(f.tenantBinding()))
            world.events.clear()
            world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
            f.controller.onBackground(); f.controller.onForeground(); f.drainWorkers()
            val renewed = checkNotNull(f.vault.open(f.tenantBinding()))
            assertEquals(first.installationId, renewed.installationId)
            assertEquals(first.session!!.deviceId, renewed.session!!.deviceId)
            assertEquals(world.clock.get(), checkNotNull(renewed.session).issuedAtMs)
            assertEquals(2, world.exchangeRequests.size)
            assertEquals(listOf("exchange", "pusher", "ready"), world.events.toList())
            assertEquals("Bearer syt_exchanged_2", world.pushers.last().authorizationHeader)
        }
    }

    @Test fun restartResetsAnApplicablePusherWithoutRenewingAYoungSession() {
        val world = ExchangeWorld()
        val pusher = io.kodera.android.client.MatrixPusherRegistration("test-pushkey", "io.kodera.app", url(ConnectionPolicy.HTTPS, "push.kodera.test/notify"))
        world.controller(memberOf(workspaceA), pusher = pusher).use { f ->
            f.signIn("grant-pusher")
            val count = world.pushers.size
            f.restart()
            assertEquals(1, world.exchangeRequests.size)
            assertEquals(count + 1, world.pushers.size)
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
        }
    }

    @Test fun sessionWithoutPushkeyIsReadyWithoutRegisteringAPusher() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-no-push")
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertTrue(world.pushers.isEmpty())
        }
    }

    @Test fun lateDeviceDeletionRecoversSilentlyAndRestoresPusherBeforeReady() {
        val world = ExchangeWorld()
        val pusher = io.kodera.android.client.MatrixPusherRegistration("test-pushkey", "io.kodera.app", url(ConnectionPolicy.HTTPS, "push.kodera.test/notify"))
        world.controller(memberOf(workspaceA), pusher = pusher).use { f ->
            f.signIn("grant-deleted")
            val first = checkNotNull(f.vault.open(f.tenantBinding()))
            world.refusedTokens = setOf("syt_exchanged_1")
            f.controller.onBackground(); f.controller.onForeground(); f.drainWorkers()
            val next = checkNotNull(f.vault.open(f.tenantBinding()))
            assertEquals(first.installationId, next.installationId)
            assertEquals(first.session!!.deviceId, next.session!!.deviceId)
            assertEquals(2, world.exchangeRequests.size)
            assertEquals("Bearer syt_exchanged_2", world.pushers.last().authorizationHeader)
            assertEquals(0, world.ssoOpens.get())
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
        }
    }

    @Test fun signingOutOneWorkspaceKeepsOtherWorkspaceAndRealmGrant() {
        val world = ExchangeWorld(enabled = false)
        world.controller(memberOf(workspaceA, workspaceB), durableSignOut = true).use { f ->
            f.signIn("grant-scoped", organisationId = workspaceA.id)
            val a = f.binding(workspaceA)
            val b = f.binding(workspaceB)
            f.vault.sealIfActive(f.persisted(a, "alice-a"), a) { true }
            f.vault.sealIfActive(f.persisted(b, "alice-b"), b) { true }
            val installation = checkNotNull(f.vault.open(a)).installationId
            f.controller.signOutWorkspace(workspaceA.id)
            f.drainWorkers()
            assertNull(f.vault.open(a)?.session)
            assertEquals("alice-b", f.vault.open(b)?.session?.accessToken)
            assertEquals(installation, f.vault.open(b)?.installationId)
            assertTrue(f.service.isSignedIn)
            assertEquals(listOf("Bearer alice-a"), world.logouts.toList())
        }
    }

    @Test fun pendingEarlierSubjectBlocksNewAccountUntilItsOwnRevocationCompletes() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            val intents = checkNotNull(f.intents)
            intents.seal(io.kodera.android.client.SignOutIntent(issuer, "earlier-subject", url(ConnectionPolicy.HTTPS, tenantServer),
                tenantServer, "$exchangeUrl/sign-out", "01935800-0000-7000-8000-000000000042"))
            f.signIn("grant-next-member")
            assertTrue(world.exchangeRequests.isEmpty())
            assertTrue(f.controller.signOutFinishing)
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SIGN_OUT_FINISHING), f.controller.workspaceMessages)
            assertTrue(intents.replay(grant = io.kodera.android.client.SignOutGrant(issuer, "earlier-subject") { "fresh-earlier-subject" }))
            f.controller.retrySignOuts(); f.drainWorkers()
            assertFalse(f.controller.signOutFinishing)
            assertEquals(1, world.exchangeRequests.size)
            assertEquals("Bearer fresh-earlier-subject", world.revocations.single().authorizationHeader)
        }
    }

    @Test fun backgroundMaintenanceRenewsWithoutClosingTheForegroundSessionFence() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }).use { f ->
            f.signIn("grant-background")
            val old = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            f.controller.onBackground()
            world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
            var complete = false
            f.controller.runBackgroundMaintenance { complete = true }
            f.drainWorkers()
            assertTrue(complete)
            assertEquals(2, world.exchangeRequests.size)
            assertEquals(old, f.vault.open(f.tenantBinding())?.installationId)
            f.controller.onForeground(); f.drainWorkers()
            assertEquals(WorkspaceMessagesState.Synced, f.controller.workspaceMessages)
            assertEquals(0, world.ssoOpens.get())
        }
    }

    @Test fun anEndedWorkspaceDoesNotCreateATokenlessSignOutFromAHistoricalAdvertisement() {
        val world = ExchangeWorld(exchangeStatus = 403)
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-ended")
            assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.ACCESS_ENDED), f.controller.workspaceMessages)
            world.offline = true
            f.controller.signOut(); f.drainWorkers()
            assertTrue(checkNotNull(f.intents).pending().isEmpty())
            assertFalse(f.controller.signOutFinishing)
        }
    }

    @Test fun refusalMarkerOutlivesVaultRetirementUntilTheDiskGrantIsForgotten() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-atomic")
            f.beforeGrantWipe = {
                assertFalse(f.entryFile.exists())
                assertTrue(java.io.File(f.sessionDir, "vault-unwiped.flag").isFile)
            }
            f.failGrantWipe = true
            f.controller.signOut(); f.drainWorkers()
            assertNotNull(f.coreStore.load())
            assertTrue(java.io.File(f.sessionDir, "vault-unwiped.flag").isFile)
            f.restart()
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertEquals(R.string.session_not_wiped, f.controller.notice)
            f.failGrantWipe = false
            f.controller.retrySignOuts(); f.drainWorkers()
            assertNull(f.coreStore.load())
            assertFalse(java.io.File(f.sessionDir, "vault-unwiped.flag").exists())
            assertEquals(1, f.browser.revocations.get())
            f.beforeGrantWipe = {}
        }
    }

    @Test fun offlineDetachedOwnerFinishesThroughItsOwningRouteOnRetry() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-detached")
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            world.offline = true
            f.controller.signOut(); f.drainWorkers()
            assertFalse(owner.isRetired)
            assertNull(f.coreStore.load())
            assertFalse(checkNotNull(f.intents).pending().single().matrixLogout)
            world.offline = false
            f.controller.retrySignOuts(); f.drainWorkers()
            assertTrue(owner.isRetired)
            assertEquals(1, world.revocations.size)
            assertTrue(world.logouts.isEmpty())
            assertFalse(f.controller.signOutFinishing)
        }
    }

    @Test fun definiteNonIssuingExchangeAnswersLeaveNoDurableUnknownAdmission() {
        for (status in listOf(404, 405, 409, 400, 401, 403, 413, 415, 431)) {
            val world = ExchangeWorld(exchangeStatus = status)
            world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
                f.signIn("grant-non-issuing")
                assertTrue("status=$status", checkNotNull(f.intents).admissions().isEmpty())
                world.offline = true
                f.controller.signOut(); f.drainWorkers()
                assertTrue("status=$status", f.intents.pending().isEmpty())
            }
        }
    }

    @Test fun aRefusedRetryPreservesTheAdmissionOfAnExchangeWithALostResponse() {
        val world = ExchangeWorld(exchangeStatus = 401)
        world.beforeAnswer = { if (it == 1) throw java.io.IOException("response lost") }
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-lost-response")
            assertEquals(3, world.exchangeRequests.size)
            val intents = checkNotNull(f.intents)
            val admission = intents.admissions().single()
            assertNull(f.vault.open(f.tenantBinding())?.session)

            world.offline = true
            f.controller.signOut()
            f.drainWorkers()
            assertTrue(intents.admissions().isEmpty())
            assertEquals(admission.installationId, intents.pending().single().installationId)
            assertNull(intents.pending().single().accessToken)
            world.offline = false
            f.controller.retrySignOuts()
            f.drainWorkers()
            assertEquals(1, world.revocations.size)
            assertTrue(world.revocations.single().bodyUtf8.orEmpty().contains(checkNotNull(admission.installationId)))
            assertTrue(intents.pending().isEmpty())
        }
    }

    @Test fun workspaceSignOutSealsADurableUnknownAdmissionEvenWithoutAStoredSession() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-unknown")
            val binding = f.tenantBinding()
            val installation = checkNotNull(f.vault.open(binding)).installationId
            f.vault.removeSessionIfActive(binding) { true }
            checkNotNull(f.intents).admit(io.kodera.android.client.SignOutIntent(issuer, vaultSubject,
                url(ConnectionPolicy.HTTPS, tenantServer), tenantServer, "$exchangeUrl/sign-out", installation))
            world.offline = true
            f.controller.signOutWorkspace(workspaceA.id); f.drainWorkers()
            assertTrue(f.intents.admissions().isEmpty())
            assertEquals(installation, f.intents.pending().single().installationId)
            assertNull(f.intents.pending().single().accessToken)
            world.offline = false
            f.controller.retrySignOuts(); f.drainWorkers()
            assertTrue(f.intents.pending().isEmpty())
            assertEquals(1, world.revocations.size)
        }
    }

    @Test fun maintenanceNeverOpensAnUnvisitedWorkspaceOrRegistersItsPusher() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA, workspaceB), tenants = { id ->
            io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant(
                if (id == workspaceA.id) "atelier" else "unvisited", if (id == workspaceA.id) exchangeUrl else null))
        }).use { f ->
            f.signIn("grant-unvisited", organisationId = workspaceA.id)
            f.controller.onBackground()
            val exchanges = world.exchangeRequests.size
            var completed = 0
            f.controller.runBackgroundMaintenance { completed++ }; f.drainWorkers()
            assertEquals(1, completed)
            assertEquals(exchanges, world.exchangeRequests.size)
            assertTrue(world.pushers.isEmpty())
            assertTrue(world.matrixRequests.none { "unvisited" in it || "beta-sa" in it })
        }
    }

    @Test fun maintenanceCompletesImmediatelyWhenLoadingOrSignedOutAndHonoursCancellation() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA)).use { f ->
            var completed = 0
            f.controller.runBackgroundMaintenance { completed++ }
            runQueuedMainTasks()
            assertEquals(1, completed)
            f.signIn("grant-stop")
            val fence = io.kodera.android.client.SessionFence()
            fence.invalidate()
            f.controller.runBackgroundMaintenance(fence) { completed++ }; f.drainWorkers()
            assertEquals(2, completed)
        }
    }

    @Test fun ordinaryForegroundKeepsTheExistingTransportWithoutAnotherPusher() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA)).use { f ->
            f.signIn("grant-foreground")
            val scope = f.controller.workspaceMessages
            val exchanges = world.exchangeRequests.size
            f.controller.onBackground(); f.controller.onForeground(); f.drainWorkers()
            assertEquals(scope, f.controller.workspaceMessages)
            assertEquals(exchanges, world.exchangeRequests.size)
            assertTrue(world.pushers.isEmpty())
        }
    }

    @Test fun switchedOnWorkspaceSignOutUsesTheAdvertisedOwningRoute() {
        assertTrue(io.kodera.android.client.MatrixSessionExchangeSwitch.isCompiledOn)
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-workspace-route")
            f.controller.signOutWorkspace(workspaceA.id); f.drainWorkers()
            assertEquals(1, world.revocations.size)
            assertTrue(world.logouts.isEmpty())
            assertNull(f.vault.open(f.tenantBinding())?.session)
            assertTrue(f.service.isSignedIn)
        }
    }

    @Test fun anAdvertisedHostChangeFallsBackToTheStoredSessionsOwnOrigin() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-origin")
            val binding = f.tenantBinding()
            val different = io.kodera.android.client.PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "matrix.$tenantServer"), tenantServer,
                "@$vaultSubject:$tenantServer", exchangedDevice, "old-origin", "old-refresh")
            f.vault.sealExchangedIfActive(different.encodeVaultBytes(), binding) { true }
            f.controller.signOutWorkspace(workspaceA.id); f.drainWorkers()
            assertTrue(world.revocations.isEmpty())
            assertEquals(listOf("Bearer old-origin"), world.logouts.toList())
        }
    }

    @Test fun aSharedDurableTenantMappingPreventsSigningOutItsSiblingWorkspace() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA, workspaceB.copy(realm = "beta-sa")), durableSignOut = true).use { f ->
            f.signIn("grant-shared-tenant")
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            assertTrue(f.controller.rememberExchangeTenant(owner, vaultSubject, workspaceB.id, "atelier"))
            f.restart()
            f.controller.signOutWorkspace(workspaceA.id); f.drainWorkers()
            assertTrue(world.revocations.isEmpty())
            assertNotNull(f.vault.open(f.tenantBinding())?.session)
            assertEquals(R.string.workspace_sign_out_shared, f.controller.workspaceSignOutNotice)
        }
    }

    @Test fun failedWorkspaceSealingAlwaysReleasesItsIssuerReservation() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-reservation")
            val directory = java.io.File(f.sessionDir, "sign-out-intents")
            directory.deleteRecursively(); directory.writeText("unavailable")
            f.controller.signOutWorkspace(workspaceA.id); f.drainWorkers()
            assertTrue(f.controller.signOutFinishing)
            directory.delete(); directory.mkdirs()
            var exchanged = false
            checkNotNull(f.intents).beforeExchange(issuer, null) { exchanged = true }
            assertTrue(exchanged)
        }
    }

    @Test fun uncertainExchangesRemainSealableDuringBackoffAndAfterAStorageOutage() {
        for (resumeIntoStorageFailure in listOf(false, true)) {
            val failEndpointRead = java.util.concurrent.atomic.AtomicBoolean()
            val memory = io.kodera.android.client.MatrixSessionExchangeDeadlines.InMemory()
            val store = object : io.kodera.android.client.MatrixSessionExchangeDeadlines by memory {
                override fun load(scope: io.kodera.android.client.MatrixExchangeScope, record: String): String? {
                    if (failEndpointRead.get() && record.startsWith("endpoint\n"))
                        throw io.kodera.android.client.MatrixExchangeStorageException("unavailable")
                    return memory.load(scope, record)
                }
            }
            val world = ExchangeWorld(store = store).apply { offline = true }
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            world.beforePause = { paused.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
            world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
                try {
                    f.controller.signIn(issuer)
                    f.browser.awaitOpened()
                    assertTrue(f.browser.answer("grant-uncertain"))
                    runMainUntil("exchange backing off") { paused.count == 0L }
                    val intents = checkNotNull(f.intents)
                    val admission = intents.admissions().single()
                    val held = f.runningTasks()
                    if (resumeIntoStorageFailure) {
                        failEndpointRead.set(true)
                        release.countDown()
                        f.drainWorkers()
                        assertEquals(WorkspaceMessagesState.Failed(io.kodera.android.client.MatrixClientError.SERVICE_UNAVAILABLE),
                            f.controller.workspaceMessages)
                    }
                    assertEquals(admission.installationId, intents.admissions().single().installationId)
                    f.controller.signOut()
                    f.awaitWorkersExcept(if (resumeIntoStorageFailure) emptyList() else held)
                    val sealed = intents.pending().single()
                    assertEquals(admission.installationId, sealed.installationId)
                    assertNull(sealed.accessToken)
                    assertTrue(intents.admissions().isEmpty())
                } finally { release.countDown(); f.drainWorkers() }
            }
        }
    }

    @Test fun aForegroundExchangePausedAfterItsDeadlineReadCannotWritePastFullRetirement() {
        val pause = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reads = AtomicInteger()
        val memory = io.kodera.android.client.MatrixSessionExchangeDeadlines.InMemory()
        val store = object : io.kodera.android.client.MatrixSessionExchangeDeadlines by memory {
            override fun load(scope: io.kodera.android.client.MatrixExchangeScope, record: String): String? {
                val value = memory.load(scope, record)
                if (record.startsWith("endpoint\n") && reads.incrementAndGet() == 2) {
                    pause.countDown()
                    assertTrue(resume.await(5, TimeUnit.SECONDS))
                }
                return value
            }
        }
        val world = ExchangeWorld(store = store)
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            try {
                f.controller.signIn(issuer)
                f.browser.awaitOpened()
                assertTrue(f.browser.answer("grant-paused"))
                runMainUntil("exchange at its send boundary") { pause.count == 0L }
                val held = f.runningTasks()
                f.controller.signOut()
                f.awaitWorkersExcept(held)
                assertFalse(f.service.isSignedIn)
                assertFalse(f.unwipedMarker.exists())
                resume.countDown()
                f.drainWorkers()
                assertTrue(checkNotNull(f.intents).admissions().isEmpty())
                assertTrue(f.intents.pending().isEmpty())
                assertTrue(world.exchangeRequests.isEmpty())
            } finally { resume.countDown() }
        }
    }

    @Test fun workspaceSignOutRevokesBothTheStoredAndDifferentLegacySession() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-coexistence")
            val binding = f.tenantBinding()
            f.writeLegacy(binding, "syt_legacy", binding.deviceId)
            assertNotNull(f.vault.open(binding)?.session)
            assertTrue(f.legacyFile.exists())
            f.controller.signOutWorkspace(workspaceA.id)
            f.drainWorkers()
            assertEquals(1, world.revocations.size)
            assertEquals(listOf("Bearer syt_legacy"), world.logouts.toList())
            assertNull(f.vault.open(binding)?.session)
            assertNull(f.keys.legacy.key)
            assertFalse(f.legacyFile.exists())
        }
    }

    @Test fun markerRecoveryPreservesLegacyWhenTheMarkerOrDeviceBindingCannotBeRead() {
        for (failMarkerRead in listOf(false, true)) {
            val world = ExchangeWorld()
            world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
                val binding = f.tenantBinding()
                f.writeLegacy(binding, "syt_legacy", binding.deviceId)
                val key = f.keys.legacy.key
                val marker = "v2\n$issuer\n${workspaceA.id}"
                f.unwipedMarker.writeText(marker)
                val unreadable = if (failMarkerRead) f.unwipedMarker else f.deviceIdFile
                assertTrue(unreadable.delete())
                assertTrue(unreadable.mkdir())
                java.io.File(unreadable, "blocked").writeText("unavailable")
                f.restart(freshService = true)
                assertEquals(SessionPhase.SignedOut, f.controller.phase)
                assertEquals(R.string.session_not_wiped, f.controller.notice)
                assertTrue(f.controller.signOutFinishing)
                assertTrue(f.unwipedMarker.exists())
                assertSame(key, f.keys.legacy.key)
                assertTrue(f.legacyFile.exists())
            }
        }
    }

    @Test fun aFreshRealmOwnerFinishesTokenlessMarkerRecoveryBeforeWipingTheGrant() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-cold")
            f.browser.restoredSubject = vaultSubject
            val installation = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            checkNotNull(f.intents).seal(io.kodera.android.client.SignOutIntent(issuer, vaultSubject,
                url(ConnectionPolicy.HTTPS, tenantServer), tenantServer, "$exchangeUrl/sign-out", installation))
            f.unwipedMarker.writeText("v2\n$issuer\n${workspaceA.id}")
            f.beforeGrantWipe = {
                assertEquals(1, world.revocations.size)
                assertEquals(1, f.browser.revocations.get())
            }
            val oldService = f.service
            f.restart(freshService = true)
            assertNotSame(oldService, f.service)
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertFalse(f.controller.signOutFinishing)
            assertTrue(f.intents.pending().isEmpty())
            assertNull(f.coreStore.load())
            assertFalse(f.unwipedMarker.exists())
        }
    }

    @Test fun aWipedDiskGrantAllowsBrowserSignInBeforeTokenlessReplayFinishes() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-before-interruption")
            val installation = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            val intents = checkNotNull(f.intents)
            f.unwipedMarker.writeText("v2\n$issuer\n${workspaceA.id}")
            intents.seal(io.kodera.android.client.SignOutIntent(issuer, vaultSubject,
                url(ConnectionPolicy.HTTPS, tenantServer), tenantServer, "$exchangeUrl/sign-out", installation))
            f.vault.retireAndWipe(issuer)
            f.coreStore.wipe()
            // Restart from the disk state between grant deletion and refusal-marker removal.
            assertNull(f.coreStore.load())
            assertFalse(f.entryFile.exists())
            assertNull(intents.pending().single().accessToken)
            f.restart(freshService = true)
            assertFalse(f.unwipedMarker.exists())
            assertNull(f.controller.notice)
            assertTrue(f.controller.signOutFinishing)
            assertTrue(world.revocations.isEmpty())
            assertTrue(f.controller.canSignIn)

            world.events.clear()
            world.signOutReply = {
                world.events += "sign-out"
                io.kodera.android.client.MatrixHttpReply(204)
            }
            f.signIn("grant-after-interruption")
            assertEquals(2, f.browser.openCount.get())
            assertEquals(listOf("sign-out", "exchange", "ready"), world.events.toList())
            assertTrue(world.revocations.single().bodyUtf8.orEmpty().contains(installation))
            assertTrue(intents.pending().isEmpty())
            assertFalse(f.controller.signOutFinishing)
        }
    }

    @Test fun anotherIssuersTokenlessIntentDoesNotBlockWipingTheRecoveredGrant() {
        val world = ExchangeWorld()
        val origin = url(ConnectionPolicy.HTTPS, tenantServer)
        val oldInstallation = "01935800-0000-7000-8000-000000000043"
        world.controller(memberOf(workspaceOfIssuerB), memberOf(workspaceA), durableSignOut = true).use { f ->
            val intents = checkNotNull(f.intents)
            intents.seal(SignOutIntent(issuer, vaultSubject, origin, tenantServer, "$exchangeUrl/sign-out", oldInstallation))
            f.signIn("grant-issuer-b", signInIssuer = issuerB)
            assertEquals(issuerB, checkNotNull(f.service.captureAcceptedOwner()).session.issuer)
            assertEquals(1, world.exchangeRequests.size)
            // Stop after sealing B's retirement but before the stored grant is deleted.
            f.failGrantWipe = true
            f.controller.signOut()
            f.drainWorkers()
            assertNotNull(f.coreStore.load())
            assertTrue(f.unwipedMarker.exists())
            assertTrue(intents.pending(issuerB).isNotEmpty())
            intents.seal(SignOutIntent(issuer, vaultSubject, origin, tenantServer, accessToken = "syt_detached"))

            f.failGrantWipe = false
            f.browser.restoredSubject = vaultSubject
            f.restart(freshService = true)
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertFalse(f.unwipedMarker.exists())
            assertNull(f.coreStore.load())
            assertNull(f.controller.notice)
            assertTrue(f.controller.signOutFinishing)
            assertTrue(intents.pending(issuerB).isEmpty())
            assertTrue("Bearer syt_detached" in world.logouts)
            assertEquals(oldInstallation, intents.pending().single().installationId)
            assertThrows(SignOutPendingException::class.java) {
                intents.beforeExchange(issuer, grant = null) { error("exchange started before replay") }
            }

            world.events.clear()
            world.signOutReply = {
                world.events += "sign-out"
                io.kodera.android.client.MatrixHttpReply(204)
            }
            f.signIn("grant-issuer-a")
            assertEquals(2, f.browser.openCount.get())
            assertEquals(listOf("sign-out", "exchange", "ready"), world.events.toList())
            assertTrue(world.revocations.last().bodyUtf8.orEmpty().contains(oldInstallation))
            assertTrue(intents.pending().isEmpty())
            assertFalse(f.controller.signOutFinishing)
        }
    }

    @Test fun sessionEndedRetirementKeepsUnrelatedVaultEntriesOnRetryAndRestart() {
        val earlierIssuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/earlier-sa")
        val earlierWorkspace = MemberOrganisation("01935800-0000-7000-8000-000000000044", "earlier-sa", "Earlier",
            "earlier-sa", "org_owner", "active")
        for ((hasEarlierMarker, coldRestart) in listOf(false to true, true to true, false to false)) {
            VaultedController(memberOf(workspaceA)).use { f ->
                f.signIn("grant-ended")
                val a = f.binding(workspaceA)
                val b = f.binding(workspaceOfIssuerB, bindingIssuer = issuerB)
                val earlier = f.binding(earlierWorkspace, bindingIssuer = earlierIssuer)
                assertTrue(f.vault.sealIfActive(f.persisted(a, "syt_ended"), a) { true })
                assertTrue(f.vault.sealIfActive(f.persisted(b, "syt_other"), b) { true })
                val otherKey = checkNotNull(f.issuerKey(issuerB))
                val otherEntry = f.entryFileOf(issuerB).readBytes()
                assertFalse(f.unwipedMarker.exists())
                if (hasEarlierMarker) {
                    assertTrue(f.vault.sealIfActive(f.persisted(earlier, "syt_earlier"), earlier) { true })
                    f.unwipedMarker.writeText("v2\n$earlierIssuer\n${earlierWorkspace.id}")
                }

                f.keys.refuseDestroy = true
                workers.submit { f.service.signOut() }.get(5, TimeUnit.SECONDS)
                runMainUntil("the session ended") { f.controller.phase == SessionPhase.SignedOut }
                f.drainWorkers()
                assertEquals(R.string.session_not_wiped, f.controller.notice)
                assertNotNull(f.issuerKey())
                val expectedMarker = if (hasEarlierMarker) {
                    listOf("v3", "$earlierIssuer\t${earlierWorkspace.id}", "$issuer\t${workspaceA.id}")
                } else listOf("v2", issuer, workspaceA.id)
                assertEquals(expectedMarker, f.unwipedMarker.readLines())

                f.keys.refuseDestroy = false
                if (coldRestart) {
                    f.restart(freshService = true)
                } else {
                    f.controller.retrySignOuts()
                    f.drainWorkers()
                }
                assertFalse(f.unwipedMarker.exists())
                assertNull(f.issuerKey())
                assertFalse(f.entryFile.exists())
                assertNull(f.issuerKey(earlierIssuer))
                assertFalse(f.entryFileOf(earlierIssuer).exists())
                assertSame(otherKey, f.issuerKey(issuerB))
                assertArrayEquals(otherEntry, f.entryFileOf(issuerB).readBytes())
                assertEquals("syt_other", f.vault.open(b)?.session?.accessToken)
            }
        }
    }

    @Test fun retryingAnIssuerRetirementKeepsAnotherIssuersSessionAndKey() {
        for (coldRestart in listOf(false, true)) {
            val world = ExchangeWorld()
            world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
                f.signIn("grant-scoped-retirement")
                val other = f.binding(workspaceOfIssuerB, bindingIssuer = issuerB)
                assertTrue(f.vault.sealIfActive(f.persisted(other, "syt_other"), other) { true })
                val otherKey = checkNotNull(f.issuerKey(issuerB))
                val otherEntry = f.entryFileOf(issuerB).readBytes()

                f.keys.refuseDestroy = true
                f.controller.signOut()
                f.drainWorkers()
                assertTrue(f.unwipedMarker.isFile)
                assertTrue(f.controller.signOutFinishing)
                assertNotNull(f.issuerKey())
                assertSame(otherKey, f.issuerKey(issuerB))

                f.keys.refuseDestroy = false
                if (coldRestart) {
                    f.browser.restoredSubject = vaultSubject
                    f.restart(freshService = true)
                } else {
                    f.controller.retrySignOuts()
                    f.drainWorkers()
                }
                assertFalse(f.unwipedMarker.exists())
                assertFalse(f.entryFile.exists())
                assertNull(f.issuerKey())
                assertSame(otherKey, f.issuerKey(issuerB))
                assertArrayEquals(otherEntry, f.entryFileOf(issuerB).readBytes())
                assertEquals("syt_other", f.vault.open(other)?.session?.accessToken)
            }
        }
    }

    @Test fun retryCannotRetireTheDetachedOwnerWhileFullSignOutRevokesPush() {
        val world = ExchangeWorld()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.controller(memberOf(workspaceA), durableSignOut = true, revokePush = { _, _ ->
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
        }).use { f ->
            try {
                f.signIn("grant-push")
                f.pushIdFile.writeText("test-push")
                val owner = checkNotNull(f.service.captureAcceptedOwner())
                f.controller.signOut()
                assertEquals(SessionPhase.SignedOut, f.controller.phase)
                f.controller.retrySignOuts()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val held = f.runningTasks()
                f.controller.retrySignOuts()
                f.awaitWorkersExcept(held)
                assertFalse(owner.isRetired)
                assertEquals(0, f.browser.revocations.get())
                assertTrue(world.revocations.isEmpty())
                release.countDown()
                f.drainWorkers()
                assertTrue(owner.isRetired)
                assertEquals(1, f.browser.revocations.get())
                assertEquals(1, world.revocations.size)
            } finally { release.countDown() }
        }
    }

    @Test fun explicitSignOutRevokesTheLiveOwnerWithoutAVerifiedSubject() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.browser.subject = null
            f.signIn("grant-no-subject")
            val owner = checkNotNull(f.service.captureAcceptedOwner())
            assertNull(owner.authenticatedSubject())
            f.controller.signOut()
            f.drainWorkers()
            assertTrue(owner.isRetired)
            assertFalse(f.service.isSignedIn)
            assertNull(f.coreStore.load())
            assertEquals(1, f.browser.revocations.get())
        }
    }

    @Test fun retryRepeatsWorkspaceSignOutAfterDeviceBindingReadFails() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-device-binding")
            val binding = f.tenantBinding()
            val device = f.deviceIdFile.readText()
            assertTrue(f.deviceIdFile.delete())
            assertTrue(f.deviceIdFile.mkdir())
            f.controller.signOutWorkspace(workspaceA.id)
            f.drainWorkers()
            assertTrue(f.controller.signOutFinishing)
            assertNotNull(f.vault.open(binding)?.session)
            assertTrue(world.revocations.isEmpty())
            assertTrue(f.deviceIdFile.delete())
            f.deviceIdFile.writeText(device)
            f.controller.retrySignOuts()
            f.drainWorkers()
            assertNull(f.vault.open(binding)?.session)
            assertFalse(f.controller.signOutFinishing)
            assertEquals(1, world.revocations.size)
        }
    }

    @Test fun stoppingTheColdStartJobDuringMemberLoadCannotRunUnfencedMaintenance() {
        val world = ExchangeWorld()
        val pusher = io.kodera.android.client.MatrixPusherRegistration("test-pushkey", "io.kodera.app",
            url(ConnectionPolicy.HTTPS, "push.kodera.test/notify"))
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, pusher = pusher).use { f ->
            f.signIn("grant-job")
            world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
            val restarted = f.replaceColdStartController()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.beforeMember = { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
            val fence = io.kodera.android.client.SessionFence()
            var finished = 0
            val exchanges = world.exchangeRequests.size
            val pushers = world.pushers.size
            try {
                restarted.runBackgroundMaintenance(fence) { finished++ }
                runMainUntil("job restoring its member") { entered.count == 0L }
                fence.invalidate()
                release.countDown()
                f.drainWorkers()
                assertEquals(1, finished)
                assertEquals(exchanges, world.exchangeRequests.size)
                assertEquals(pushers, world.pushers.size)
            } finally { release.countDown() }
        }
    }

    internal fun assertStoppingTheColdStartJobCancelsTheSignOutRetryDelay(
        startJob: (SessionController, () -> Unit) -> (() -> Unit),
    ) {
        for (hasMarker in listOf(false, true)) {
            val world = ExchangeWorld()
            world.controller(memberOf(workspaceA), durableSignOut = true, clockMs = { world.clock.get() }).use { f ->
                f.signIn("grant-job-replay")
                val installation = checkNotNull(f.vault.open(f.tenantBinding())).installationId
                val intents = checkNotNull(f.intents)
                intents.seal(io.kodera.android.client.SignOutIntent(issuer, vaultSubject,
                    url(ConnectionPolicy.HTTPS, tenantServer), tenantServer, "$exchangeUrl/sign-out", installation))
                if (hasMarker) f.unwipedMarker.writeText("v2\n$issuer\n${workspaceA.id}")
                world.signOutReply = { io.kodera.android.client.MatrixHttpReply(503) }
                val paused = CountDownLatch(1)
                val release = CountDownLatch(1)
                world.beforePause = { replayFence ->
                    val registration = replayFence.registerCancellation { release.countDown() }
                    try {
                        paused.countDown()
                        check(release.await(5, TimeUnit.SECONDS)) { "stopping the job did not release its replay delay" }
                    } finally { replayFence.unregisterCancellation(registration) }
                }
                val restarted = f.replaceColdStartController()
                var finished = 0
                val stopJob = startJob(restarted) { finished++ }
                var stopped = false
                try {
                    runMainUntil("cold-start sign-out replay paused") { paused.count == 0L }
                    assertEquals(SessionPhase.Restoring, restarted.phase)
                    assertEquals(1, world.revocations.size)
                    stopped = true
                    stopJob()
                    assertEquals("the job's fence releases the replay delay", 0L, release.count)
                    f.drainWorkers()
                    assertEquals(1, finished)
                    assertEquals(1, world.revocations.size)
                    assertEquals(installation, intents.pending().single().installationId)
                    assertTrue(restarted.signOutFinishing)
                } finally {
                    if (!stopped) stopJob()
                    release.countDown()
                    f.drainWorkers()
                }
            }
        }
    }

    @Test fun maintenanceSkipsAnEmptyResolvedTenantEvenWhenTheRememberedTenantHasASession() {
        val world = ExchangeWorld()
        var tenant = io.kodera.android.client.ResolvedTenant("atelier", exchangeUrl)
        val pusher = io.kodera.android.client.MatrixPusherRegistration("test-pushkey", "io.kodera.app",
            url(ConnectionPolicy.HTTPS, "push.kodera.test/notify"))
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, pusher = pusher,
            tenants = { io.kodera.android.client.TenantResolution.Tenant(tenant) }).use { f ->
            f.signIn("grant-tenant-changed")
            f.controller.onBackground()
            tenant = io.kodera.android.client.ResolvedTenant("unvisited", url(ConnectionPolicy.HTTPS,
                "unvisited.kodera.test/_kodera/matrix/session"))
            world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
            val pushers = world.pushers.size
            val exchanges = world.exchangeRequests.size
            f.controller.runBackgroundMaintenance { }
            f.drainWorkers()
            assertEquals(exchanges, world.exchangeRequests.size)
            assertEquals(pushers, world.pushers.size)
            assertNotNull(f.vault.open(f.tenantBinding())?.session)
        }
    }

    @Test fun foregroundRenewalUsesTheCurrentExchangeAdvertisement() {
        val rotated = url(ConnectionPolicy.HTTPS, "matrix.$tenantServer/_kodera/matrix/session")
        for (replacement in listOf(null, rotated)) {
            val world = ExchangeWorld()
            var advertisement: String? = exchangeUrl
            world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, tenants = {
                io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisement))
            }).use { f ->
                f.signIn("grant-host-change")
                f.controller.onBackground()
                advertisement = replacement
                world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
                f.controller.onForeground()
                f.drainWorkers()
                assertEquals(listOfNotNull(exchangeUrl, replacement), world.exchangeRequests.map { it.url })
                assertEquals(0, world.ssoOpens.get())
            }
        }
    }

    @Test fun aRefusedChannelCredentialUsesTheCurrentExchangeAdvertisementBeforeRenewalIsDue() {
        val rotated = url(ConnectionPolicy.HTTPS, "matrix.$tenantServer/_kodera/matrix/session")
        for (replacement in listOf(null, rotated)) {
            val world = ExchangeWorld()
            var advertisement: String? = exchangeUrl
            world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, tenants = {
                io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisement))
            }).use { f ->
                f.signIn("grant-refused-channel")
                val conversation = f.openExchangeChannel()
                val before = world.exchangeRequests.size
                assertEquals(1, before)
                advertisement = replacement
                world.refusedTokens = setOf("syt_exchanged_1")

                conversation.refreshAutomatically()
                f.drainWorkers()
                assertEquals(1, world.refreshBodies.size)
                assertEquals(listOfNotNull(replacement), world.exchangeRequests.drop(before).map { it.url })
                assertEquals(0, world.ssoOpens.get())
            }
        }
    }

    @Test fun channelPollRechecksTheAdvertisementAfterARefreshTransportError() {
        val world = ExchangeWorld()
        val advertisement = AtomicReference<String?>(exchangeUrl)
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, tenants = {
            io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisement.get()))
        }).use { f ->
            f.signIn("grant-refresh-interrupted")
            val conversation = f.openExchangeChannel()
            assertEquals(listOf(exchangeUrl), world.exchangeRequests.map { it.url })
            val freshTokens = world.forcedRefreshes.get()
            advertisement.set(null)
            world.refusedTokens = setOf("syt_exchanged_1")
            world.refreshReply = { throw java.io.IOException("offline") }

            conversation.refreshAutomatically()
            f.drainWorkers()
            assertEquals(1, world.refreshBodies.size)
            val reads = f.tenantReads.get()
            conversation.refreshAutomatically()
            f.drainWorkers()
            assertTrue(f.tenantReads.get() > reads)
            assertEquals(1, world.refreshBodies.size)
            assertEquals(listOf(exchangeUrl), world.exchangeRequests.map { it.url })
            assertEquals(freshTokens, world.forcedRefreshes.get())
        }
    }

    @Test fun channelPollRechecksTheAdvertisementAfterAnExchangeTransportError() {
        val world = ExchangeWorld()
        val advertisement = AtomicReference<String?>(exchangeUrl)
        world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, tenants = {
            io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisement.get()))
        }).use { f ->
            f.signIn("grant-exchange-interrupted")
            val conversation = f.openExchangeChannel()
            assertEquals(listOf(exchangeUrl), world.exchangeRequests.map { it.url })
            val readsBeforeRefusal = f.tenantReads.get()
            world.refusedTokens = setOf("syt_exchanged_1")
            world.beforeAnswer = { throw java.io.IOException("exchange response lost") }

            conversation.refreshAutomatically()
            f.drainWorkers()
            assertTrue(conversation.hasRefreshFailure)
            assertEquals(1, world.refreshBodies.size)
            assertTrue(f.tenantReads.get() > readsBeforeRefusal)
            val failedRequests = world.exchangeRequests.drop(1)
            assertEquals(List(4) { exchangeUrl }, failedRequests.map { it.url })
            assertTrue(failedRequests.all { it.authorizationHeader?.startsWith("Bearer idt-") == true })

            advertisement.set(null)
            world.beforeAnswer = {}
            val readsAfterFailure = f.tenantReads.get()
            val freshTokens = world.forcedRefreshes.get()
            conversation.refreshAutomatically()
            f.drainWorkers()

            assertEquals("the next poll sent no exchange request", 1 + failedRequests.size, world.exchangeRequests.size)
            assertEquals(freshTokens, world.forcedRefreshes.get())
            assertTrue(f.tenantReads.get() > readsAfterFailure)
        }
    }

    @Test fun aChannelExchangeRetryUsesTheAdvertisementAfterItsWait() {
        val rotated = url(ConnectionPolicy.HTTPS, "matrix.$tenantServer/_kodera/matrix/session")
        for (replacement in listOf(null, rotated)) {
            val world = ExchangeWorld()
            val advertisement = AtomicReference<String?>(exchangeUrl)
            world.controller(memberOf(workspaceA), clockMs = { world.clock.get() }, tenants = {
                io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", advertisement.get()))
            }).use { f ->
                f.signIn("grant-rate-limited-channel")
                val conversation = f.openExchangeChannel()
                assertEquals(listOf(exchangeUrl), world.exchangeRequests.map { it.url })
                world.refusedTokens = setOf("syt_exchanged_1")
                world.statusScript += 429
                val pauses = AtomicInteger()
                world.beforePause = { pauses.incrementAndGet(); advertisement.set(replacement) }

                conversation.refreshAutomatically()
                f.drainWorkers()
                assertEquals(1, world.refreshBodies.size)
                assertEquals(1, pauses.get())
                assertEquals(listOfNotNull(exchangeUrl, exchangeUrl, replacement), world.exchangeRequests.map { it.url })
                val sent = world.exchangeRequests.map { it.authorizationHeader }
                assertTrue(sent.all { it?.startsWith("Bearer idt-") == true })
                assertEquals(sent.size, sent.distinct().size)
            }
        }
    }

    @Test fun anOverLengthIdTokenLeavesStartupReplayPendingAndRetryable() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            f.signIn("grant-long-replay")
            f.browser.restoredSubject = vaultSubject
            val installation = checkNotNull(f.vault.open(f.tenantBinding())).installationId
            checkNotNull(f.intents).seal(io.kodera.android.client.SignOutIntent(issuer, vaultSubject,
                url(ConnectionPolicy.HTTPS, tenantServer), tenantServer, "$exchangeUrl/sign-out", installation))
            f.unwipedMarker.writeText("v2\n$issuer\n${workspaceA.id}")
            f.browser.refreshAnswer = { grant, _ ->
                FreshToken("access", StoredGrant(grant.issuer, "long-replay", vaultSubject), "x".repeat(8193))
            }
            f.restart(freshService = true)
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertTrue(f.controller.signOutFinishing)
            assertTrue(world.revocations.isEmpty())
            assertNotNull(f.coreStore.load())
            assertEquals(1, f.intents.pending().size)
            f.browser.refreshAnswer = { grant, _ ->
                FreshToken("access", StoredGrant(grant.issuer, "valid-replay", vaultSubject), "valid-id")
            }
            f.controller.retrySignOuts()
            f.drainWorkers()
            assertEquals(1, world.revocations.size)
            assertTrue(f.intents.pending().isEmpty())
            assertFalse(f.controller.signOutFinishing)
        }
    }

    @Test fun maintenanceContinuesToTheNextWorkspaceAfterATenantReadFails() {
        val world = ExchangeWorld()
        var failFirst = false
        val attempted = java.util.concurrent.CopyOnWriteArrayList<String>()
        world.controller(memberOf(workspaceA, workspaceB), clockMs = { world.clock.get() }, tenants = { id ->
            attempted += id
            if (id == workspaceA.id && failFirst) throw IllegalStateException("tenant unavailable")
            io.kodera.android.client.TenantResolution.Tenant(io.kodera.android.client.ResolvedTenant("atelier", exchangeUrl))
        }).use { f ->
            f.signIn("grant-maintenance-isolation", organisationId = workspaceB.id)
            f.controller.onBackground()
            world.clock.addAndGet(MatrixReexchangeJobService.INTERVAL_MS)
            failFirst = true
            attempted.clear()
            val before = world.exchangeRequests.size
            f.controller.runBackgroundMaintenance { }
            f.drainWorkers()
            assertEquals(listOf(workspaceA.id, workspaceB.id), attempted.toList())
            assertEquals(before + 1, world.exchangeRequests.size)
        }
    }

    @Test fun anAdmissionSyncFailureBeforeHttpClearsTheNonIssuingRecord() {
        val world = ExchangeWorld()
        world.controller(memberOf(workspaceA), durableSignOut = true).use { f ->
            var failed = false
            f.intentSync = { file ->
                if (!failed && file.name == "sign-out-intents" && file.listFiles().orEmpty().any { it.extension == "admission" }) {
                    failed = true
                    throw java.io.IOException("directory unavailable")
                }
                io.kodera.android.client.RustSessionVault.fsync(file)
            }
            f.signIn("grant-admission-storage")
            assertTrue(failed)
            assertTrue(world.exchangeRequests.isEmpty())
            assertTrue(checkNotNull(f.intents).admissions().isEmpty())
        }
    }

    @Test fun anUnavailableGrantOwnerNeverClearsAnInterruptedSignOutMarker() {
        val directory = java.nio.file.Files.createTempDirectory("grant-owner-unavailable").toFile()
        val marker = java.io.File(directory, "vault-unwiped.flag").apply { writeText("1") }
        val controller = SessionController(Deployment(null, null, null, null), null, null,
            Executor { mainQueue.add(it) }, { Thread.currentThread() === testThread }, workers,
            sessionStateDir = directory)
        try {
            controller.start()
            runMainUntil("unavailable grant owner") { controller.phase == SessionPhase.SignedOut }
            assertTrue(marker.isFile)
            assertEquals(R.string.session_not_wiped, controller.notice)
            assertTrue(controller.signOutFinishing)
        } finally { controller.close(); directory.deleteRecursively() }
    }

}
