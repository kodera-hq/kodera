package io.kodera.android.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.*
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.entry.Deployment
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class SafetyTaskQueue : Executor {
    private val tasks = ArrayDeque<Runnable>()
    var reject = false
    val size: Int get() = tasks.size
    override fun execute(command: Runnable) {
        if (reject) throw RejectedExecutionException()
        tasks.add(command)
    }
    fun next() = tasks.removeFirst().run()
    fun drain() { while (tasks.isNotEmpty()) next() }
}

/** Real accepted-owner admission with deterministic worker and main publication boundaries. */
internal class SafetyControllerFixture {
    val workers = SafetyTaskQueue()
    val main = SafetyTaskQueue()
    var deletionCalls = 0
    var reportCalls = 0
    var deletionAnswer: () -> SafetyOutcome<AccountDeletionReceipt> = { SafetyOutcome.Refused(SafetyFailure.Unavailable) }
    var reportAnswer: () -> SafetyOutcome<AbuseReportReceipt> = { SafetyOutcome.Accepted(reportReceipt) }
    val deletionBodies = mutableListOf<Pair<String?, String>>()
    val reportBodies = mutableListOf<Pair<String, String>>()
    private val client = "test-client"
    private val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
    private val core = url(ConnectionPolicy.HTTPS, "core.kodera.test")
    private val configuration = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
    private val backend = object : AuthorizationBackend {
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) = StoredGrant(issuer.issuer, "test-grant")
        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("test-token", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
    }
    private val service = KoderaSignInService(configuration, InMemoryTokenStore(), backend)
    val controller = SessionController(
        Deployment(null, configuration, core, null), null, service, main, { true }, workers,
        fetchMember = { MeOutcome.Member(MemberProfile(receiptId, "member@example.test", "Member", listOf(
            MemberOrganisation(organisationId, "acme-sa", "Acme", "acme-sa", "member", "active")))) },
        requestDeletion = { _, reason, key -> deletionCalls++; deletionBodies.add(reason to key); deletionAnswer() },
        requestReport = { _, _, _, reason, key, _, _ -> reportCalls++; reportBodies.add(reason to key); reportAnswer() },
    )
    init {
        check(controller.enter(service.signInAccepted(issuer), refreshFirst = false))
        workers.drain()
        main.drain()
        check(controller.member is MemberState.Loaded)
    }
    fun complete() { workers.drain(); main.drain() }
    fun report(key: String = attemptKey, completion: (SafetyOutcome<AbuseReportReceipt>) -> Unit = {}) =
        controller.reportAbuse(membershipId, null, null, "spam", key, completion)

    companion object {
        const val organisationId = "11111111-2222-4333-8444-555555555555"
        const val membershipId = "22222222-2222-4333-8444-555555555555"
        const val receiptId = "44444444-2222-4333-8444-555555555555"
        const val attemptKey = "55555555-2222-4333-8444-555555555555"
        const val otherKey = "66666666-2222-4333-8444-555555555555"
        val reportReceipt = AbuseReportReceipt(receiptId, membershipId, "spam", AbuseReportStatus.Open)
    }
}

class SafetySessionControllerTests {
    @Test fun deletionJoinsAnActiveKeyAndRefusesAnotherKeyWithoutTerminalConflict() {
        val f = SafetyControllerFixture()
        val answers = mutableListOf<SafetyOutcome<AccountDeletionReceipt>>()
        f.controller.requestAccountDeletion("reason", SafetyControllerFixture.attemptKey) {
            assertFalse(f.controller.requestingAccountDeletion)
            answers.add(it)
        }
        val running = f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey)
        assertNotNull(running)
        assertNull(running?.outcome)
        f.controller.requestAccountDeletion("reason", SafetyControllerFixture.attemptKey) { answers.add(it) }
        var other: SafetyOutcome<AccountDeletionReceipt>? = null
        f.controller.requestAccountDeletion(null, SafetyControllerFixture.otherKey) { other = it }
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Unavailable), other)
        assertEquals(1, f.workers.size)
        assertTrue(f.controller.requestingAccountDeletion)
        f.complete()
        assertEquals(1, f.deletionCalls)
        assertEquals(listOf(SafetyOutcome.Refused(SafetyFailure.Unavailable), SafetyOutcome.Refused(SafetyFailure.Unavailable)), answers)
        assertNotSame(running, f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey))
        assertEquals(answers.first(), f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        f.controller.requestAccountDeletion("reason", SafetyControllerFixture.attemptKey) {}
        assertNull(f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        f.complete()
        assertEquals(2, f.deletionCalls)
        assertEquals(f.deletionBodies[0], f.deletionBodies[1])
    }

    @Test fun reportJoinsActiveWorkAndReplaysTerminalAcceptanceWithoutAnotherPost() {
        val f = SafetyControllerFixture()
        val answers = mutableListOf<SafetyOutcome<AbuseReportReceipt>>()
        f.report { answers.add(it) }
        f.report { answers.add(it) }
        assertEquals(1, f.workers.size)
        assertNull(f.controller.abuseReportAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        f.complete()
        f.report { answers.add(it) }
        assertEquals(1, f.reportCalls)
        assertEquals(0, f.workers.size)
        assertEquals(3, answers.size)
        answers.forEach { assertEquals(SafetyOutcome.Accepted(SafetyControllerFixture.reportReceipt), it) }
    }

    @Test fun workerExceptionsAndExecutorRefusalsAreRetryableAndClearDeletionAdmission() {
        val f = SafetyControllerFixture()
        f.deletionAnswer = { error("unavailable decoder") }
        f.reportAnswer = { error("unavailable decoder") }
        f.controller.requestAccountDeletion(null, SafetyControllerFixture.attemptKey) {}
        f.complete()
        assertFalse(f.controller.requestingAccountDeletion)
        assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
            f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        f.report()
        f.complete()
        assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
            f.controller.abuseReportAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        f.workers.reject = true
        f.controller.requestAccountDeletion(null, SafetyControllerFixture.attemptKey) { assertFalse(f.controller.requestingAccountDeletion) }
        f.report()
        assertFalse(f.controller.requestingAccountDeletion)
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Unavailable),
            f.controller.accountDeletionAttempt(SafetyControllerFixture.attemptKey)?.outcome)
        assertEquals(SafetyOutcome.Refused(SafetyFailure.Unavailable),
            f.controller.abuseReportAttempt(SafetyControllerFixture.attemptKey)?.outcome)
    }

    @Test fun rejectedMainPublicationClearsTheWorkerDeletionFence() {
        val f = SafetyControllerFixture()
        f.controller.requestAccountDeletion(null, SafetyControllerFixture.attemptKey) {}
        f.main.reject = true
        f.workers.next()
        val field = SessionController::class.java.getDeclaredField("requestingAccountDeletionOnWorker").apply { isAccessible = true }
        assertEquals(false, field.get(f.controller))
    }

    @Test fun reportCompletionAfterSignOutCannotPublishAcceptance() {
        val f = SafetyControllerFixture()
        var answer: SafetyOutcome<AbuseReportReceipt>? = null
        f.report { answer = it }
        f.controller.signOut()
        f.complete()
        assertEquals(SafetyOutcome.SignedOut, answer)
    }

    @Test fun deletionFenceInvalidatesSnapshotReadsAndSignInRecoversAfterAcceptedDeletion() {
        val f = SafetyControllerFixture()
        val observer = SnapshotStateObserver { it() }
        var changed = false
        observer.start()
        try {
            observer.observeReads(Unit, { changed = true }) { assertFalse(f.controller.requestingAccountDeletion) }
            f.deletionAnswer = { SafetyOutcome.Accepted(AccountDeletionReceipt(SafetyControllerFixture.receiptId, AccountDeletionStatus.Queued)) }
            f.controller.requestAccountDeletion(null, SafetyControllerFixture.attemptKey) { assertFalse(f.controller.requestingAccountDeletion) }
            Snapshot.sendApplyNotifications()
            assertTrue(changed)
            f.complete()
            // Sign-out cleanup is a separate task posted by the acceptance publication.
            f.complete()
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertTrue(f.controller.canSignIn)
        } finally { observer.stop() }
    }
}
