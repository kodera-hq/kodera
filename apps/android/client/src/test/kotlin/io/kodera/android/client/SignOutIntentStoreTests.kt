package io.kodera.android.client

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SignOutIntentStoreTests {
    @get:Rule val temporary = TemporaryFolder()
    private val issuer = "https://id.kodera.test/realms/acme"
    private val server = "acme.kodera.test"
    private val origin = "https://$server"
    private val endpoint = "$origin/_kodera/matrix/session/sign-out"
    private val installation = "01935800-0000-7000-8000-000000000042"
    private var now = 1_000_000L
    private val requests = ArrayList<MatrixHttpInspection>()
    private var answer: (MatrixHttpInspection) -> MatrixHttpReply = { MatrixHttpReply(204) }
    private val client = MatrixSessionExchangeClient(MatrixHttpStub { request -> requests += request; answer(request) },
        { now }, { millis, _ -> now += millis }, { 0.0 })
    private val keys = VaultTestKeys().Soft()
    private fun store() = SignOutIntentStore(File(temporary.root, "session/sign-out-intents"), keys, client, { now })
    private fun intent(subject: String = "alice", access: String? = "expired-alice", id: String = installation) =
        SignOutIntent(issuer, subject, origin, server, endpoint, id, access)
    private fun grant(subject: String = "alice") = SignOutGrant(issuer, subject) { "fresh-$subject" }

    @Test fun offlineQueueSurvivesProcessAndVaultKeyDestructionWithoutDroppingAnyEntry() {
        val store = store()
        store.seal(intent())
        store.seal(intent("bob", "expired-bob"))
        store.seal(intent(id = "01935800-0000-7000-8000-000000000043"))
        answer = { throw IOException("offline") }
        assertFalse(store.replay(grant = grant()))
        assertEquals(3, store().pending(issuer).size)
        for (file in File(temporary.root, "session/sign-out-intents").listFiles().orEmpty()) {
            assertFalse(file.readText().contains("expired-alice"))
            assertFalse(file.readText().contains(installation))
        }
        answer = { MatrixHttpReply(if (it.url == endpoint) 204 else 200) }
        assertFalse(store().replay(grant = grant()))
        assertTrue(store().replay(grant = grant("bob")))
        assertTrue(store().pending().isEmpty())
    }

    @Test fun anotherSubjectsGrantCannotDischargeAnIntentOrStartAnExchange() {
        val store = store()
        store.seal(intent(access = null))
        assertThrows(SignOutPendingException::class.java) { store.beforeExchange(issuer, grant("bob")) { fail("exchange started") } }
        assertTrue(requests.isEmpty())
        assertEquals(1, store.pending().size)
        var exchanged = false
        store.beforeExchange(issuer, grant()) { exchanged = true }
        assertTrue(exchanged)
        assertEquals(listOf("Bearer fresh-alice"), requests.map { it.authorizationHeader })
        assertTrue(store.pending().isEmpty())
    }

    @Test fun anotherSubjectCanCompleteOnlyTheOldSessionsOwnLogoutBeforeExchanging() {
        val store = store()
        store.seal(intent())
        answer = { MatrixHttpReply(500) }
        assertThrows(SignOutPendingException::class.java) { store.beforeExchange(issuer, grant("bob")) { fail("exchange started") } }
        assertTrue(requests.isEmpty())
        assertFalse(store.replay(grantDefinitelyAbsent = true))
        assertEquals("$origin/_matrix/client/v3/logout", requests.single().url)
        assertEquals("Bearer expired-alice", requests.single().authorizationHeader)
        answer = { MatrixHttpReply(200) }
        assertTrue(store().replay(grantDefinitelyAbsent = true))
        store().beforeExchange(issuer, grant("bob")) { assertEquals(2, requests.size) }
        assertTrue(requests.none { it.authorizationHeader == "Bearer fresh-bob" })
    }

    @Test fun expiredLogoutAt25HoursCompletesOnlyOnTheContractStatuses() {
        val cases = listOf(200 to "{}", 401 to """{"errcode":"M_UNKNOWN_TOKEN"}""",
            401 to """{"errcode":"M_UNKNOWN_TOKEN","soft_logout":false}""",
            401 to """{"errcode":"M_UNKNOWN_TOKEN","soft_logout":true}""", 500 to "{}",
            401 to """{"errcode":"M_UNKNOWN_TOKEN","soft_logout":"false"}""")
        for ((index, response) in cases.withIndex()) {
            val store = store()
            val target = SignOutIntent(issuer, "member-$index", origin, server, accessToken = "expired-$index")
            store.seal(target)
            now += 25 * 3600 * 1000L
            answer = { if (it.authorizationHeader == "Bearer expired-$index") MatrixHttpReply(response.first, response.second.toByteArray()) else MatrixHttpReply(500) }
            store.replay()
            assertEquals(index >= 3, store.pending().any { it.subject == target.subject })
            assertTrue(requests.any { it.authorizationHeader == "Bearer expired-$index" })
        }
    }

    @Test fun persistent503WaitsAcrossRestartAndRetriesOnceWithAFreshIdentityThenFallsBack() {
        var fresh = 0
        val grant = SignOutGrant(issuer, "alice") { "fresh-${++fresh}" }
        val store = store()
        store.seal(intent())
        answer = { MatrixHttpReply(if (it.url == endpoint) 503 else 500, "{}".toByteArray(), mapOf("Retry-After" to "15")) }
        assertFalse(store.replay(grant = grant))
        assertFalse(store().replay(grant = grant))
        assertEquals(1, fresh)
        now += 15_000L
        assertFalse(store().replay(grant = grant))
        assertEquals(listOf("Bearer fresh-1", "Bearer fresh-2", "Bearer expired-alice"), requests.map { it.authorizationHeader })
        assertTrue(store.pending().single().matrixLogout)
        answer = { MatrixHttpReply(200) }
        assertTrue(store().replay(grant = grant))
        assertEquals(2, fresh)
    }

    @Test fun retryAfterCanBeWaitedWithoutReusingAnIdentityToken() {
        var fresh = 0
        val grant = SignOutGrant(issuer, "alice") { "fresh-${++fresh}" }
        store().seal(intent())
        answer = { if (requests.size == 1) MatrixHttpReply(503, headers = mapOf("Retry-After" to "15")) else MatrixHttpReply(204) }
        assertTrue(store().replay(grant = grant, waitForRetry = true))
        assertEquals(1_015_000L, now)
        assertEquals(2, fresh)
    }

    @Test fun rotatedInstallationCompletesOldDeviceBeforeTheReplacementStarts() {
        val store = store()
        store.seal(intent())
        store.beforeExchange(issuer, grant()) {
            assertEquals("""{"installation_id":"$installation"}""", requests.single().bodyUtf8)
            assertTrue(store.pending(issuer).isEmpty())
        }
        assertTrue(store.replay(grant = grant("bob")))
        assertEquals(1, requests.size)
    }

    @Test fun pendingOtherIssuerNeverBlocksOrDischargesThisIssuer() {
        store().seal(intent())
        store().beforeExchange("https://other.kodera.test/realms/other", null) { assertTrue(requests.isEmpty()) }
        assertEquals(1, store().pending(issuer).size)
    }

    @Test fun corruptCiphertextAndMissingKeyFailClosed() {
        store().seal(intent())
        val file = File(temporary.root, "session/sign-out-intents").listFiles()!!.single()
        val original = file.readBytes()
        file.writeBytes(original.also { it[it.lastIndex] = (it.last() + 1).toByte() })
        assertThrows(TokenStoreException::class.java) { store().beforeExchange(issuer, grant()) { fail("exchange started") } }
        assertTrue(file.exists())
        assertTrue(requests.isEmpty())
    }
    @Test fun reservationBlocksExchangesBeforeDiskSealingAndIsReleasedOnlyOnce() {
        val store = store()
        val release = store.reserveIssuer(issuer)
        assertThrows(SignOutPendingException::class.java) { store.beforeExchange(issuer, grant()) { fail("exchange started") } }
        assertTrue(requests.isEmpty())
        store.seal(intent())
        release(); release()
        store.beforeExchange(issuer, grant()) { assertTrue(store.pending().isEmpty()) }
    }


    @Test fun missingOrOfflineIdentityNeverPermanentlyDowngradesTheOwningRoute() {
        store().seal(intent())
        assertFalse(store().replay())
        assertFalse(store().replay(grant = SignOutGrant(issuer, "alice") { null }))
        assertFalse(store().pending().single().matrixLogout)
        assertTrue(requests.isEmpty())
        assertTrue(store().replay(grant = grant()))
        assertEquals(endpoint, requests.single().url)
    }

    @Test fun signOutAcceptsAFiveKiBIdentityAndClassifiesPusherNetworkFailure() {
        store().seal(intent())
        assertTrue(store().replay(grant = SignOutGrant(issuer, "alice") { "i".repeat(5120) }))
        assertEquals(5127, requests.single().authorizationHeader?.length)
        answer = { throw IOException("offline") }
        val session = PersistedMatrixSession(origin, server, "@alice:$server", "KDRdevice", "access", null)
        val registration = MatrixPusherRegistration("push", "io.kodera.app", "https://push.kodera.test/notify")
        assertEquals(MatrixClientError.NETWORK, assertThrows(MatrixClientException::class.java) {
            client.setPusher(session, registration)
        }.reason)
    }

    @Test fun existingIntentRetriesTheFailedDirectorySyncBeforeRetirementCanProceed() {
        val directory = File(temporary.root, "session/sign-out-intents")
        var fail = true
        var syncs = 0
        val store = SignOutIntentStore(directory, keys, client, { now }, sync = { file ->
            syncs++
            if (file == directory && fail) throw IOException("directory unavailable")
            RustSessionVault.fsync(file)
        })
        assertThrows(TokenStoreException::class.java) { store.seal(intent()) }
        val first = syncs
        assertThrows(TokenStoreException::class.java) { store.seal(intent()) }
        assertTrue(syncs > first)
        fail = false
        store.seal(intent())
        assertEquals(1, store.pending().size)
    }

    @Test fun unknownAdmissionsAreEncryptedDurableAndCanBeSealedWithoutASession() {
        val admission = intent(access = null)
        store().admit(admission)
        assertEquals(installation, store().admissions(issuer).single().installationId)
        val file = File(temporary.root, "session/sign-out-intents").listFiles()!!.single()
        assertFalse(file.readText().contains(installation))
        assertFalse(file.readText().contains("alice"))
        store().seal(store().admissions().single())
        store().forgetAdmission(admission)
        assertTrue(store().admissions().isEmpty())
        assertTrue(store().replay(grant = grant()))
    }

    @Test fun aBlockedRequestDoesNotHoldTheDiskGateOrAllowADuplicateReplay() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        store().seal(intent())
        answer = { entered.countDown(); assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); MatrixHttpReply(204) }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val replay = pool.submit<Boolean> { store().replay(grant = grant()) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val disk = pool.submit<Int> {
                store().seal(intent("bob", "other"))
                assertFalse(store().replay(issuer, grant()))
                store().pending().size
            }
            assertEquals(2, disk.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, requests.size)
            release.countDown()
            assertFalse(replay.get(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun completedDeviceSignOutLeavesTheOldRefreshCredentialRefused() {
        var revoked = false
        var replacementIssued = false
        val exchangeUrl = endpoint.removeSuffix("/sign-out")
        answer = { request ->
            when {
                request.url == endpoint -> { revoked = true; MatrixHttpReply(204) }
                request.url == exchangeUrl && revoked -> {
                    replacementIssued = true
                    MatrixHttpReply(200, ("""{"user_id":"@alice:$server","device_id":"KDR${"A".repeat(26)}",""" +
                        """"access_token":"syt_replacement","refresh_token":"syr_replacement","expires_in_ms":300000}""").toByteArray())
                }
                request.url.endsWith("/refresh") && revoked && replacementIssued ->
                    if ("syr_replacement" in request.bodyUtf8.orEmpty()) {
                        MatrixHttpReply(200, """{"access_token":"syt_rotated","refresh_token":"syr_rotated"}""".toByteArray())
                    } else MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                else -> MatrixHttpReply(500)
            }
        }
        store().seal(intent())
        val issued = store().beforeExchange(issuer, grant()) { admit ->
            val replacementInstallation = "01935800-0000-7000-8000-000000000043"
            val fence = SessionFence()
            client.exchange(checkNotNull(MatrixSessionExchangeEndpoint.validate(exchangeUrl, server)), server,
                "@alice:$server", replacementInstallation, { "fresh-alice" }, fence,
                beforeAttempt = { admit(intent(access = null, id = replacementInstallation), fence) })
        } as MatrixExchangeOutcome.Issued
        assertTrue(revoked)
        assertTrue(replacementIssued)
        assertEquals(listOf(endpoint, exchangeUrl), requests.map { it.url })
        assertEquals("syt_replacement", issued.session.accessToken)
        val matrix = MatrixRoomClient(CoreRequester("https://core.kodera.test", io.kodera.android.domain.LoopbackPolicy.REFUSE, FakeTokens()),
            io.kodera.android.domain.LoopbackPolicy.REFUSE, httpStub = MatrixHttpStub { request -> requests += request; answer(request) })
        assertEquals(MatrixClientError.UNAUTHORIZED, assertThrows(MatrixClientException::class.java) {
            matrix.refreshSession(origin, "old-refresh")
        }.reason)
        assertTrue(requests.last().bodyUtf8.orEmpty().contains("old-refresh"))
        assertEquals("syt_rotated", matrix.refreshSession(origin, checkNotNull(issued.session.refreshToken)).first)
    }

    @Test fun aCompletedRetirementRefusesAWorkerPausedBeforeAdmission() {
        val store = store()
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val fence = SessionFence()
        try {
            val exchange = pool.submit<Throwable?> {
                runCatching {
                    store.beforeExchange(issuer, grant()) { admit ->
                        val url = endpoint.removeSuffix("/sign-out")
                        client.exchange(checkNotNull(MatrixSessionExchangeEndpoint.validate(url, server)), server, "@alice:$server",
                            installation, idToken = {
                                entered.countDown()
                                assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                "fresh-alice"
                            }, fence = fence, beforeAttempt = { admit(intent(access = null), fence) })
                    }
                }.exceptionOrNull()
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val freshInstance = store()
            val release = freshInstance.reserveIssuer(issuer)
            try {
                assertTrue(freshInstance.admissions(issuer).isEmpty())
                freshInstance.seal(intent())
                assertTrue(freshInstance.replay(issuer, grant()))
            } finally { release() }
            resume.countDown()
            assertTrue(exchange.get(5, java.util.concurrent.TimeUnit.SECONDS) is SignOutPendingException)
            assertTrue(freshInstance.admissions(issuer).isEmpty())
            assertEquals(listOf(endpoint), requests.map { it.url })
        } finally { resume.countDown(); pool.shutdownNow() }
    }

    @Test fun exchangeBlockAndRetrySleepLeaveTheDiskGateAvailable() {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            store().beforeExchange(issuer, null) {
                pool.submit { store().seal(intent()) }.get(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertEquals(1, store().pending().size)
        } finally { pool.shutdownNow() }
    }

}
