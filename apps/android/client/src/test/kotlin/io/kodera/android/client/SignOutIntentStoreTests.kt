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
        assertTrue(store().replay(grant = grant()))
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
        assertEquals("$origin/_matrix/client/v3/logout", requests.single().url)
        assertEquals("Bearer expired-alice", requests.single().authorizationHeader)
        answer = { MatrixHttpReply(200) }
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

}
