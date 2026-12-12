package io.kodera.android.client

import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import okio.buffer
import okio.source
import java.util.concurrent.CopyOnWriteArrayList

/** The transport's exchange mode, with the exchange and the vault scripted and Matrix answered by a stub. */
class MatrixExchangeTransportTests {
    private val orgId = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private val subject = "sub-1"
    private val tenantServer = "atelier.kodera.test"
    private val device = "KDR" + "B".repeat(26)

    private fun session(token: String, refresh: String? = "syr-$token", server: String = tenantServer) =
        PersistedMatrixSession("https://$server", server, "@$subject:$server", device, token, refresh)

    private inner class Fixture(
        var outcomes: MutableList<MatrixExchangeOutcome> = mutableListOf(),
        var fallbackAvailable: Boolean = false,
        var advertised: Boolean = true,
        var tenantReadable: Boolean = true,
        /** With a store, each account's end and the remembered tenant are kept there, as the app keeps them. */
        val store: MatrixSessionExchangeDeadlines? = null,
        val accounts: MatrixExchangeAccounts = MatrixExchangeAccounts(),
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val reasons = CopyOnWriteArrayList<MatrixExchangeReason>()
        val ssoRequests = CopyOnWriteArrayList<MatrixSsoRedirectRequest>()
        val saved = CopyOnWriteArrayList<PersistedMatrixSession>()
        val legacySaved = CopyOnWriteArrayList<ByteArray>()
        val logouts = CopyOnWriteArrayList<String>()
        val refreshBodies = CopyOnWriteArrayList<String>()
        val pauses = CopyOnWriteArrayList<Long>()
        @Volatile var ended = 0
        @Volatile var stored: PersistedMatrixSession? = null
        /** The organisation slug's slot (today's homeserver), read only by the interactive fallback. */
        @Volatile var legacyStored: PersistedMatrixSession? = null
        var save: (ByteArray) -> Boolean = { bytes -> saved += PersistedMatrixSession.decodeVaultBytes(bytes); stored = saved.last(); true }
        var load: () -> ByteArray? = { stored?.encodeVaultBytes() }
        /** The vault removal on `403`; true once the session is gone. */
        var remove: () -> Boolean = { stored = null; true }
        @Volatile var refusedTokens = setOf<String>()
        var onExchange: () -> Unit = {}
        var onSync: (String?) -> Unit = {}
        var onRefresh: () -> Unit = {}
        var refreshReply: () -> MatrixHttpReply = { MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray()) }
        /** Null: the browser step is unavailable; otherwise its login token, and Matrix answers `/login` with [ssoSession]. */
        var ssoGrant: String? = null
        var ssoSession: PersistedMatrixSession = session("syt-sso")
        var pause: (Long) -> Unit = { pauses += it }
        val fence = SessionFence()
        val scope = store?.beginSession("https://id.kodera.test/realms/kodera", subject)
        /** Removals an account ran from its kept record (an earlier process's pending one). */
        @Volatile var recordRemovals = 0
        /** Runs when the homeserver's discovery is asked, before it is answered. */
        var onDiscover: () -> Unit = {}
        /** Runs while the browser is open, before it returns its login token. */
        var onAuthorize: () -> Unit = {}
        /** Runs when Matrix is asked to redeem the login token, before it answers. */
        var onLogin: () -> Unit = {}
        /** Runs as Matrix is asked to log a token out, before it answers. */
        var onLogout: (String) -> Unit = {}
        /** Runs as an account starts writing its refused digests. */
        var onWriteRefused: () -> Unit = {}
        val mode get() = MatrixExchangeMode(resolve = { if (tenantReadable) binding else null },
            fallbackAvailable = { fallbackAvailable },
            accountFor = { server -> accounts.account(server) {
                if (store == null || scope == null) MatrixExchangeAccount()
                else MatrixExchangeAccount(MatrixExchangeAccountRecord(
                    read = { store.readAccount(scope, server) },
                    write = { state -> store.writeAccount(scope, server, state) },
                    remove = { recordRemovals++; remove() },
                    readRefused = { store.readRefused(scope, server) },
                    writeRefused = { digests -> onWriteRefused(); store.writeRefused(scope, server, digests) },
                ))
            } },
            rememberTenant = { slug -> accounts.rememberTenant(orgId, slug); if (store != null && scope != null) store.writeTenant(scope, orgId, slug) else true },
            rememberedTenant = { if (rememberedHook()) null else accounts.tenant(orgId) ?: scope?.let { store?.readTenant(it, orgId) } },
            rememberedTenantNow = { accounts.tenant(orgId)?.let { accounts.existingAccount("$it.kodera.test") } },
            tenantPublishReadLock = accounts.tenantPublishLock.readLock())
        /** Set: the binding's exchange is this call (a real exchange client) instead of the scripted [outcomes]. */
        var realExchange: ((onAccessEnded: () -> Unit, owedLogouts: MutableList<() -> Unit>) -> MatrixExchangeOutcome)? = null
        /** Runs each time the remembered tenant is read; true answers that read as if none were remembered yet. */
        var rememberedHook: () -> Boolean = { false }
        private val requester = CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens())
        private val stub = MatrixHttpStub { request ->
            val uri = java.net.URI(request.url)
            requests += "${uri.host}${uri.path} ${request.authorizationHeader.orEmpty()}"
            val bearer = request.authorizationHeader?.removePrefix("Bearer ")
            when (uri.path) {
                "/_matrix/client/v3/sync" -> {
                    onSync(bearer)
                    if (bearer in refusedTokens) MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                    else MatrixHttpReply(200, """{"next_batch":"s-$bearer"}""".toByteArray())
                }
                "/_matrix/client/v3/refresh" -> { refreshBodies += request.bodyUtf8.orEmpty(); onRefresh(); refreshReply() }
                "/_matrix/client/v3/login" -> onLogin().let { MatrixHttpReply(200, ("""{"user_id":"${ssoSession.userId}","device_id":"$device",""" +
                    """"access_token":"${ssoSession.accessToken}","refresh_token":"syr-sso"}""").toByteArray()) }
                "/_matrix/client/v3/logout" -> { logouts += bearer.orEmpty(); onLogout(bearer.orEmpty()); MatrixHttpReply(200) }
                "/.well-known/matrix/client" -> { onDiscover(); MatrixHttpReply(404) }
                else -> MatrixHttpReply(404)
            }
        }
        val binding get() = MatrixExchangeBinding(
            serverSlug = "atelier",
            exchange = if (!advertised) null else realExchange?.let { real -> { reason, onAccessEnded, owed -> reasons += reason; real(onAccessEnded, owed) } }
                ?: { reason, onAccessEnded, _ ->
                reasons += reason
                onExchange()
                synchronized(outcomes) { outcomes.removeAt(0) }.also { if (it == MatrixExchangeOutcome.AccessEnded) onAccessEnded() }
            },
            loadVault = { load() },
            saveVault = { save(it) },
            endAccess = { ended++; remove() },
            logout = { onBindingLogout(it); logouts += it.accessToken },
            pause = { pause(it) },
        )
        private val built = CopyOnWriteArrayList<AutoCloseable>()

        /** Another transport of the same member in the same process: its own Matrix client, the shared state. */
        /** Seals into the organisation slug's slot. */
        var legacySave: (ByteArray) -> Boolean = { bytes -> legacySaved += bytes; true }
        /** Reads the organisation slug's slot. */
        var legacyLoad: () -> ByteArray? = { legacyStored?.encodeVaultBytes() }
        /** Runs as the binding logs an issued session out, before it is recorded. */
        var onBindingLogout: (PersistedMatrixSession) -> Unit = {}

        fun newTransport(fence: SessionFence = SessionFence(), exchanged: Boolean = true,
            strip: ((String, String, String) -> Boolean)? = null,
            spent: MatrixSpentRefreshTokens? = null,
            established: ((PersistedMatrixSession) -> Unit)? = null): MatrixChannelConversationTransport {
            val room = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, fence, stub)
            return MatrixChannelConversationTransport(
                roomClient = room,
                organisationId = orgId,
                organisationSlug = "acme-sa",
                matrixDomain = "kodera.test",
                vaultDeviceId = "device-1",
                initialExpectedSubject = subject,
                expectedSubjectProvider = { subject },
                ssoAuthorizer = { request ->
                    ssoRequests += request
                    val grant = ssoGrant ?: throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE)
                    onAuthorize()
                    MatrixSsoTokenGrant(grant, "kodera://matrix")
                },
                loadVault = { _, _ -> legacyLoad() },
                saveVault = { _, _, bytes -> legacySave(bytes) },
                onSessionEstablished = established,
                exchange = if (exchanged) mode else null,
                stripSpentRefreshToken = strip,
                spentRefreshTokens = spent,
            ).also { built += it }
        }

        val transport = newTransport(fence)

        fun failure(block: () -> Unit): MatrixClientError = assertThrows(MatrixClientException::class.java) { block() }.reason

        override fun close() { built.forEach { it.close() }; requester.close() }
    }

    @Test fun firstLaunchReachesASyncedWorkspaceOnTheTenantsHomeserverWithNoBrowser() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1")))).use { f ->
            assertEquals("s-syt-1", f.transport.syncWorkspace())
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
            assertEquals(listOf("syt-1"), f.saved.map { it.accessToken })
            assertEquals(listOf("$tenantServer/_matrix/client/v3/sync Bearer syt-1"), f.requests.toList())
            assertEquals("@$subject:$tenantServer", f.transport.ownUserId)
            assertTrue(f.ssoRequests.isEmpty())
            // A stored session of the tenant's homeserver is used as is: no second exchange.
            Fixture().use { again ->
                again.stored = session("syt-stored")
                assertEquals("s-syt-stored", again.transport.syncWorkspace())
                assertTrue(again.reasons.isEmpty())
            }
        }
    }

    @Test fun aRefusedMatrixRefreshLeadsToASilentReExchangeWithNoPrompt() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-new")))).use { f ->
            f.stored = session("syt-old")
            f.refusedTokens = setOf("syt-old")
            assertEquals("s-syt-new", f.transport.syncWorkspace())
            assertEquals(listOf(MatrixExchangeReason.REFRESH_REFUSED), f.reasons.toList())
            assertTrue(f.requests.any { it.endsWith("/_matrix/client/v3/refresh ") })
            assertEquals("syt-new", f.stored?.accessToken)
            assertTrue(f.ssoRequests.isEmpty())
        }
    }

    @Test fun accessEndedForgetsThisHomeserverAndNoPollReusesTheRefusedSession() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1")), MatrixExchangeOutcome.AccessEnded,
            MatrixExchangeOutcome.AccessEnded)).use { f ->
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-1")
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals(1, f.ended)
            f.requests.clear()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertTrue("nothing is sent once access ended", f.requests.isEmpty())
            assertEquals("terminal: no exchange is tried again", listOf(MatrixExchangeReason.NO_SESSION,
                MatrixExchangeReason.REFRESH_REFUSED), f.reasons.toList())
            assertTrue(f.ssoRequests.isEmpty())
        }
    }

    @Test fun theFallbackOpensOnlyWhereItWorksAndOnlyAsTheMembersAction() {
        // Unavailable, on a device that cannot receive the callback: "not available yet"; Retry tries the exchange again.
        Fixture(mutableListOf(MatrixExchangeOutcome.Unavailable, MatrixExchangeOutcome.Unavailable)).use { f ->
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertEquals("a poll sends no new token", 1, f.reasons.size)
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals(2, f.reasons.size)
            assertTrue(f.ssoRequests.isEmpty())
        }
        // Where it works: "Open messages" first; a poll or a return to the foreground never opens it.
        Fixture(mutableListOf(MatrixExchangeOutcome.Unavailable), fallbackAvailable = true).use { f ->
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.ssoRequests.isEmpty())
            assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals("https://$tenantServer", f.ssoRequests.single().homeserverOrigin)
            assertEquals(1, f.reasons.size)
        }
    }

    @Test fun noUsableUrlOrAFailedTenantReadStillNeedsBothGates() {
        Fixture(advertised = false).use { f ->
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            f.fallbackAvailable = true
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue(f.reasons.isEmpty())
            f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } }
            assertEquals("https://$tenantServer", f.ssoRequests.single().homeserverOrigin)
        }
        Fixture(tenantReadable = false).use { f ->
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            f.fallbackAvailable = true
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.ssoRequests.isEmpty())
            f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } }
            assertEquals("https://acme-sa.kodera.test", f.ssoRequests.single().homeserverOrigin)
            assertTrue(f.reasons.isEmpty())
        }
    }

    @Test fun answersThatNeverFallBackMapToTheirOwnNotices() {
        val cases = listOf(MatrixExchangeOutcome.IdentityUnavailable to MatrixClientError.TRY_LATER,
            MatrixExchangeOutcome.RateLimited to MatrixClientError.TRY_LATER,
            MatrixExchangeOutcome.Deferred(5) to MatrixClientError.TRY_LATER,
            MatrixExchangeOutcome.Transport(TransportFailure.OFFLINE) to MatrixClientError.TRANSPORT)
        for ((outcome, expected) in cases) Fixture(mutableListOf(outcome), fallbackAvailable = true).use { f ->
            assertEquals(expected, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertEquals(0, f.ended)
        }
    }

    @Test fun anIssuedSessionThatCannotBeKeptIsLoggedOutBeforeTheFailureSurfaces() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-throw")))).use { f ->
            f.save = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertEquals(listOf("syt-throw"), f.logouts.toList())
        }
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-refused")))).use { f ->
            f.save = { false }
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { f.transport.syncWorkspace() })
            assertEquals(listOf("syt-refused"), f.logouts.toList())
        }
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-late")))).use { f ->
            f.onExchange = { f.fence.invalidate() }
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { f.transport.syncWorkspace() })
            assertEquals(listOf("syt-late"), f.logouts.toList())
            assertTrue(f.saved.isEmpty())
            assertFalse(f.requests.any { "/sync" in it })
        }
    }

    private val rotated = { MatrixHttpReply(200, """{"access_token":"syt-rot","refresh_token":"syr-rot"}""".toByteArray()) }

    /** Runs [block] on its own thread; the result or the failure comes back from [Future.get]. */
    private fun <T> async(block: () -> T): java.util.concurrent.Future<T> =
        java.util.concurrent.Executors.newSingleThreadExecutor().let { pool -> pool.submit(block).also { pool.shutdown() } }

    private fun outcomeOf(future: java.util.concurrent.Future<String>): Any = try {
        future.get(10, java.util.concurrent.TimeUnit.SECONDS)
    } catch (error: java.util.concurrent.ExecutionException) {
        (error.cause as? MatrixClientException)?.reason ?: throw error
    }

    @Test fun aRequestRejectedByTheExchangeNeverOffersTheFallback() {
        Fixture(mutableListOf(MatrixExchangeOutcome.RequestRejected), fallbackAvailable = true).use { f ->
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
        }
    }

    /**
     * The workspace transport and an open channel's transport restored the same session. The workspace's
     * start-up meets `403`: the channel's next poll observes it with no request at all, and reopening stops
     * there instead of offering the interactive sign-in.
     */
    @Test fun accessEndedSeenByOneTransportEndsItForEveryTransportOnThatHomeserver() {
        Fixture(mutableListOf(MatrixExchangeOutcome.AccessEnded), fallbackAvailable = true).use { f ->
            f.stored = session("syt-old")
            val channel = f.newTransport()
            assertEquals("s-syt-old", channel.syncWorkspace())
            assertEquals("s-syt-old", f.transport.syncWorkspace())
            f.refusedTokens = setOf("syt-old")
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertNull(f.stored)
            f.requests.clear()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { channel.syncRoom("!room:$tenantServer", "s1", null) })
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { channel.asMemberAction { channel.syncWorkspace() } })
            val reopened = f.newTransport()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { reopened.asMemberAction { reopened.syncWorkspace() } })
            assertTrue("no stale bearer is sent", f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
            assertEquals(1, f.reasons.size)
            assertEquals(1, f.ended)
        }
    }

    /** A vault removal that fails stays pending: no use restores the ended session, and the removal finishes later. */
    @Test fun aFailedRemovalIsRetriedAndNothingRestoresTheEndedSessionMeanwhile() {
        Fixture(mutableListOf(MatrixExchangeOutcome.AccessEnded)).use { f ->
            f.stored = session("syt-old")
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            var attempts = 0
            f.remove = { attempts++; if (attempts == 1) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) else false }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            val account = f.accounts.account(tenantServer)
            assertTrue(account.isRemovalPending)
            assertEquals("syt-old", f.stored?.accessToken)
            f.requests.clear()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.newTransport().syncWorkspace() })
            assertTrue("the ended session is never restored or sent", f.requests.isEmpty())
            assertEquals(3, attempts)
            assertTrue(account.isRemovalPending)
            // Storage recovers: the next use finishes the removal, and still sends nothing.
            f.remove = { attempts++; f.stored = null; true }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertNull(f.stored)
            assertFalse(account.isRemovalPending)
            assertTrue(f.requests.isEmpty())
            assertEquals(1, f.reasons.size)
        }
    }

    /**
     * Stored session → `/sync` `401` → `/refresh` `401` → exchange unavailable (`404`) → the member's Retry where
     * the fallback works: the browser opens once and the refused token is never sent again.
     */
    @Test fun theFallbackNeverRestoresTheSessionWhoseRefreshWasRefused() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Unavailable), fallbackAvailable = true).use { f ->
            f.stored = session("syt-old")
            f.refusedTokens = setOf("syt-old")
            f.ssoGrant = "login-1"
            var afterExchange = -1
            f.onExchange = { afterExchange = f.requests.size }
            assertEquals("s-syt-sso", f.transport.asMemberAction { f.transport.syncWorkspace() })
            assertEquals(1, f.ssoRequests.size)
            assertEquals(listOf(MatrixExchangeReason.REFRESH_REFUSED), f.reasons.toList())
            assertTrue(f.requests.drop(afterExchange).none { "/sync" in it && "syt-old" in it })
            assertEquals("syt-sso", f.stored?.accessToken)
        }
        // A poll stops at "Open messages", and neither it nor another transport resends the refused token.
        Fixture(mutableListOf(MatrixExchangeOutcome.Unavailable), fallbackAvailable = true).use { f ->
            f.stored = session("syt-old")
            f.refusedTokens = setOf("syt-old")
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            f.requests.clear()
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            f.outcomes = mutableListOf(MatrixExchangeOutcome.Unavailable)
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.newTransport().syncWorkspace() })
            assertTrue(f.requests.none { "syt-old" in it })
            assertTrue(f.ssoRequests.isEmpty())
        }
    }

    /** Core's tenant read failed: the organisation slug's stored session is neither synced nor signed in to without both gates. */
    @Test fun aFailedTenantReadNeverUsesTheOrganisationSlugSlotWithoutBothGates() {
        Fixture(tenantReadable = false).use { f ->
            f.legacyStored = session("syt-acme", server = "acme-sa.kodera.test")
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            f.fallbackAvailable = true
            assertEquals(MatrixClientError.OPEN_MESSAGES_REQUIRED, f.failure { f.transport.syncWorkspace() })
            assertTrue("nothing is sent to the organisation slug's homeserver", f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
            // Both gates: the member's own action, where the callback works.
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            assertEquals(listOf("acme-sa.kodera.test/_matrix/client/v3/sync Bearer syt-acme"), f.requests.toList())
        }
    }

    /** Back-off waits run with the account's lock released: a sibling is never stalled, and nothing is exchanged twice. */
    @Test fun aBackOffWaitNeverHoldsTheAccountLock() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Wait(30_000L), MatrixExchangeOutcome.Issued(session("syt-b")))).use { f ->
            val paused = java.util.concurrent.CountDownLatch(1)
            val resume = java.util.concurrent.CountDownLatch(1)
            f.pause = { millis -> f.pauses += millis; paused.countDown(); resume.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val waiting = async { f.transport.syncWorkspace() }
            assertTrue(paused.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val sibling = async { f.newTransport().syncWorkspace() }
            assertEquals("the sibling is served while the first one waits", "s-syt-b", sibling.get(5, java.util.concurrent.TimeUnit.SECONDS))
            resume.countDown()
            assertEquals("the waiter takes the sibling's session, with no second exchange", "s-syt-b", outcomeOf(waiting))
            assertEquals(2, f.reasons.size)
            assertEquals(listOf(30_000L), f.pauses.toList())
            assertEquals(listOf("syt-b"), f.saved.map { it.accessToken })
        }
    }

    /** Two transports meet the same expired session at once: one `/refresh` of its single-use token, one save. */
    @Test fun concurrentRecoveriesRefreshTheSingleUseTokenOnce() {
        Fixture().use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            val channel = f.newTransport()
            f.transport.syncWorkspace(); channel.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val bothRefused = java.util.concurrent.CountDownLatch(2)
            f.onSync = { bearer -> if (bearer == "syt-old") { bothRefused.countDown(); bothRefused.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
            val inFlight = java.util.concurrent.atomic.AtomicInteger()
            val most = java.util.concurrent.atomic.AtomicInteger()
            f.onRefresh = { most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf); Thread.sleep(100); inFlight.decrementAndGet() }
            val first = async { f.transport.syncWorkspace() }
            val second = async { channel.syncWorkspace() }
            assertEquals("s-syt-rot", outcomeOf(first))
            assertEquals("s-syt-rot", outcomeOf(second))
            assertEquals(listOf("""{"refresh_token":"syr-old"}"""), f.refreshBodies.toList())
            assertEquals(1, most.get())
            assertEquals(listOf("syt-rot"), f.saved.map { it.accessToken })
            assertTrue(f.reasons.isEmpty())
        }
        // The refresh refused and access ended meanwhile: no stale save repopulates the purged slot.
        Fixture(mutableListOf(MatrixExchangeOutcome.AccessEnded)).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            val channel = f.newTransport()
            f.transport.syncWorkspace(); channel.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            val bothRefused = java.util.concurrent.CountDownLatch(2)
            f.onSync = { bearer -> if (bearer == "syt-old") { bothRefused.countDown(); bothRefused.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
            val first = async { f.transport.syncWorkspace() }
            val second = async { channel.syncWorkspace() }
            assertEquals(MatrixClientError.ACCESS_ENDED, outcomeOf(first))
            assertEquals(MatrixClientError.ACCESS_ENDED, outcomeOf(second))
            assertEquals(1, f.refreshBodies.size)
            assertEquals(1, f.reasons.size)
            assertTrue(f.saved.isEmpty())
            assertNull(f.stored)
        }
    }

    @Test fun aFallbackSessionThatCannotBeStoredIsLoggedOut() {
        Fixture(advertised = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.save = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals(listOf("syt-sso"), f.logouts.toList())
        }
    }

    /** The retried request after a silent refresh keeps the foreground cycle's fence: backgrounding stops it. */
    @Test fun aSilentRefreshKeepsTheSyncCyclesFence() {
        Fixture().use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val cycle = SessionFence()
            f.onRefresh = { cycle.invalidate() }
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { f.transport.syncRoom("!room:$tenantServer", "s1", cycle) })
            assertEquals("syt-rot", f.stored?.accessToken)
            assertTrue("the backgrounded cycle sends nothing more", f.requests.none { "/sync" in it && "syt-rot" in it })
        }
    }

    @Test fun anUnreadableVaultIsAnOutageNeverAnEmptySlot() {
        Fixture(advertised = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.load = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue(f.saved.isEmpty())
        }
    }

    /** A tenant read with no URL is read again on the member's Retry, so a URL Core advertised since is used. */
    @Test fun retryRereadsATenantThatHadNoUrl() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1"))), advertised = false).use { f ->
            var reads = 0
            val transport = MatrixChannelConversationTransport(
                roomClient = MatrixRoomClient(CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()),
                    LoopbackPolicy.REFUSE, SessionFence(), MatrixHttpStub { request ->
                        f.requests += request.url
                        MatrixHttpReply(200, """{"next_batch":"s-${request.authorizationHeader?.removePrefix("Bearer ")}"}""".toByteArray())
                    }),
                organisationId = orgId, organisationSlug = "acme-sa", matrixDomain = "kodera.test", vaultDeviceId = "device-1",
                initialExpectedSubject = subject, expectedSubjectProvider = { subject },
                ssoAuthorizer = { throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE) },
                loadVault = { _, _ -> null }, saveVault = { _, _, _ -> true },
                exchange = MatrixExchangeMode(resolve = { reads++; f.binding }, fallbackAvailable = { false }),
            )
            assertEquals(MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { transport.syncWorkspace() })
            f.advertised = true
            assertEquals("a poll keeps what it read", MatrixClientError.MESSAGES_UNAVAILABLE, f.failure { transport.syncWorkspace() })
            assertEquals(1, reads)
            assertEquals("s-syt-1", transport.asMemberAction { transport.syncWorkspace() })
            assertEquals(2, reads)
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
            transport.close()
        }
    }

    // ---- Round 3 ----

    /**
     * `403` with the vault unwritable, then the process ends. The next process (new accounts, a new store over
     * the same files) never restores or sends the ended session, even where Core no longer advertises a URL,
     * and finishes the removal once storage recovers.
     */
    @Test fun anEndedAccessAndItsPendingRemovalSurviveARestart() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-accounts").toFile()
        var vaultRow: PersistedMatrixSession? = session("syt-old")
        Fixture(mutableListOf(MatrixExchangeOutcome.AccessEnded), store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.load = { vaultRow?.encodeVaultBytes() }
            f.remove = { false }
            f.refusedTokens = setOf("syt-old")
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true),
                f.store!!.readAccount(f.scope!!, tenantServer))
        }
        for (advertised in listOf(true, false)) {
            Fixture(advertised = advertised, fallbackAvailable = true, store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
                f.load = { vaultRow?.encodeVaultBytes() }
                f.remove = { false }
                f.ssoGrant = "login-1"
                assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
                assertTrue("the ended session is never sent", f.requests.isEmpty())
                assertTrue(f.reasons.isEmpty())
                assertTrue(f.ssoRequests.isEmpty())
                assertTrue("the earlier process's removal is retried", f.recordRemovals >= 1)
            }
        }
        // Storage recovers: the removal completes, and only then is the pending mark cleared.
        Fixture(store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.load = { vaultRow?.encodeVaultBytes() }
            f.remove = { vaultRow = null; true }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertNull(vaultRow)
            assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = false), f.store!!.readAccount(f.scope!!, tenantServer))
            assertTrue(f.requests.isEmpty())
        }
    }

    /** The ended tenant is remembered: a later failed tenant read never falls back to the organisation slug's homeserver. */
    @Test fun aFailedTenantReadAfterAnEndedAccessStaysEnded() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-tenants").toFile()
        Fixture(mutableListOf(MatrixExchangeOutcome.AccessEnded), fallbackAvailable = true, store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.legacyStored = session("syt-acme", server = "acme-sa.kodera.test")
            f.ssoGrant = "login-1"
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            f.tenantReadable = false
            val reopened = f.newTransport()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { reopened.asMemberAction { reopened.syncWorkspace() } })
            assertTrue(f.requests.none { "acme-sa" in it })
            assertTrue(f.ssoRequests.isEmpty())
        }
        // Next process: the tenant read fails from the start, and the kept tenant still decides.
        Fixture(tenantReadable = false, fallbackAvailable = true, store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.legacyStored = session("syt-acme", server = "acme-sa.kodera.test")
            f.ssoGrant = "login-1"
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
        }
    }

    /** An ended homeserver named after the organisation's slug never blocks the tenant's own, healthy homeserver. */
    @Test fun theOrganisationSlugsEndedHomeserverNeverBlocksADifferentTenant() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1")))).use { f ->
            f.accounts.account("acme-sa.kodera.test").endAccess { true }
            assertEquals("s-syt-1", f.transport.syncWorkspace())
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
        }
    }

    /** Access ends (in a sibling) while discovery runs: the browser never opens. */
    @Test fun anAccessThatEndsDuringDiscoveryOpensNoBrowser() {
        Fixture(advertised = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.onDiscover = { f.accounts.account(tenantServer).endAccess { true } }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue(f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
    }

    /** A sibling had Matrix refuse the session both hold: the warm transport never sends it, and takes the sibling's new one. */
    @Test fun aWarmSiblingNeverResendsASessionAnotherTransportHadRefused() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-new")))).use { f ->
            f.stored = session("syt-old")
            val channel = f.newTransport()
            f.transport.syncWorkspace(); channel.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            assertEquals("s-syt-new", channel.syncWorkspace())
            f.requests.clear()
            assertEquals("s-syt-new", f.transport.syncWorkspace())
            assertEquals(listOf("$tenantServer/_matrix/client/v3/sync Bearer syt-new"), f.requests.toList())
            assertEquals("one re-exchange in all", 1, f.reasons.size)
        }
    }

    /** `/refresh` succeeded but the rotated session could not be saved: no sibling spends the old refresh token again. */
    @Test fun aSpentRefreshTokenIsNeverResubmittedWhenItsSaveFails() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-new")))).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            val channel = f.newTransport()
            f.transport.syncWorkspace(); channel.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val saveOk = f.save
            f.save = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { channel.syncWorkspace() })
            assertEquals("the unsaved rotation is logged out", listOf("syt-rot"), f.logouts.toList())
            f.save = saveOk
            f.requests.clear()
            assertEquals("s-syt-new", f.transport.syncWorkspace())
            assertEquals("the single-use refresh token went out once", listOf("""{"refresh_token":"syr-old"}"""), f.refreshBodies.toList())
            assertTrue(f.requests.none { "syt-old" in it })
            assertEquals(listOf(MatrixExchangeReason.REFRESH_REFUSED), f.reasons.toList())
        }
    }

    @Test fun anUnreadableExchangeStateIsAnOutageWithNoFallback() {
        Fixture(mutableListOf(MatrixExchangeOutcome.StorageUnavailable), fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
        }
        // The account's kept state cannot be read: nothing is restored or sent.
        Fixture(store = object : MatrixSessionExchangeDeadlines by MatrixSessionExchangeDeadlines.InMemory() {
            override fun load(scope: MatrixExchangeScope, record: String): String? = throw MatrixExchangeStorageException("unreadable")
        }).use { f ->
            f.stored = session("syt-kept")
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.requests.isEmpty())
            assertTrue(f.reasons.isEmpty())
        }
    }

    // ---- Round 4 ----

    private val realmIssuer = "https://id.kodera.test/realms/kodera"
    private val tenantEndpoint = checkNotNull(MatrixSessionExchangeEndpoint.validate("https://$tenantServer/_kodera/matrix/session", tenantServer))

    /** A real exchange client over [store], every request answered [status], with [retryAfter] for the n-th (1-based). */
    private fun exchangeClient(store: MatrixSessionExchangeDeadlines, sent: MutableList<String>, vararg status: Int,
        clock: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(1_000_000L),
        retryAfter: (Int) -> String = { "1" }): MatrixSessionExchangeClient {
        return MatrixSessionExchangeClient(MatrixHttpStub { request ->
            sent += request.url
            val code = status[(sent.size - 1).coerceAtMost(status.size - 1)]
            MatrixHttpReply(code, "{}".toByteArray(), mapOf("Content-Type" to "application/problem+json", "Retry-After" to retryAfter(sent.size)))
        }, { clock.get() }, { millis, _ -> clock.addAndGet(millis) }, { 0.0 }, store)
    }

    /**
     * The process stops right after the exchange answered `403`, before any account was ended. The next process
     * (Core advertises no URL any more, the vault row survives) never restores or sends the ended session.
     */
    @Test fun aStopRightAfterAccessEndedStillNeverSendsTheEndedSession() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-stop-403").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val sent = CopyOnWriteArrayList<String>()
        val outcome = exchangeClient(store, sent, 403).exchange(tenantEndpoint, tenantServer, "@$subject:$tenantServer",
            "AAAAAAAAAAAAAAAAAAAAAA", { "idt-1" }, SessionFence(), scope = store.beginSession(realmIssuer, subject))
        assertEquals(MatrixExchangeOutcome.AccessEnded, outcome)
        Fixture(advertised = false, fallbackAvailable = true, store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = session("syt-old")
            f.remove = { false }
            f.ssoGrant = "login-1"
            assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true), f.store!!.readAccount(f.scope!!, tenantServer))
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertTrue("nothing is sent with the ended session", f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue("the removal is owed and tried", f.recordRemovals >= 1)
            assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true), f.store.readAccount(f.scope, tenantServer))
        }
    }

    /** The store's directory cannot be searched: a fresh transport fails closed and sends nothing. */
    @Test fun anUnsearchableExchangeDirectoryFailsClosedForAFreshTransport() {
        val parent = java.nio.file.Files.createTempDirectory("exchange-transport-perm").toFile()
        val directory = java.io.File(parent, "state")
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val scope = store.beginSession(realmIssuer, subject)
        store.writeAccount(scope, tenantServer, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        store.write(scope, tenantEndpoint.url, MatrixExchangeHold(notBeforeMillis = Long.MAX_VALUE / 2, recordedAtMillis = 1L))
        for (locked in listOf(directory, parent)) {
            try {
                check(locked.setReadable(false, false) && locked.setWritable(false, false) && locked.setExecutable(false, false))
                Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-new"))), fallbackAvailable = true,
                    store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
                    f.stored = session("syt-old")
                    f.ssoGrant = "login-1"
                    assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
                    f.tenantReadable = false
                    assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.newTransport().syncWorkspace() })
                    assertTrue(f.requests.isEmpty())
                    assertTrue(f.reasons.isEmpty())
                    assertTrue(f.ssoRequests.isEmpty())
                }
            } finally {
                locked.setReadable(true, false); locked.setWritable(true, false); locked.setExecutable(true, false)
            }
        }
    }

    /** The tenant cannot be kept durably: the resolution fails closed, and nothing of it (or of today's homeserver) is used. */
    @Test fun aTenantThatCannotBeKeptIsNeverUsed() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-tenant-write").toFile()
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1"))), fallbackAvailable = true,
            store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.legacyStored = session("syt-acme", server = "acme-sa.kodera.test")
            f.ssoGrant = "login-1"
            try {
                check(directory.setWritable(false, false))
                assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
                assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            } finally { directory.setWritable(true, false) }
            assertTrue("no exchange", f.reasons.isEmpty())
            assertTrue("nothing is sent anywhere", f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
            assertEquals("the transport stays where it was", "@$subject:acme-sa.kodera.test", f.transport.ownUserId)
            // Writable again: the tenant is kept on disk before it is used, so the next process finds it.
            assertEquals("s-syt-1", f.transport.syncWorkspace())
            val reopened = FileMatrixSessionExchangeDeadlines(directory)
            assertEquals("atelier", reopened.readTenant(reopened.beginSession(realmIssuer, subject), orgId))
        }
        // The realm session ended before the tenant was kept: signed out, nothing used.
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-1")))).use { f ->
            val transport = MatrixChannelConversationTransport(
                roomClient = MatrixRoomClient(CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()),
                    LoopbackPolicy.REFUSE, SessionFence(), MatrixHttpStub { request -> f.requests += request.url; MatrixHttpReply(404) }),
                organisationId = orgId, organisationSlug = "acme-sa", matrixDomain = "kodera.test", vaultDeviceId = "device-1",
                initialExpectedSubject = subject, expectedSubjectProvider = { subject },
                ssoAuthorizer = { throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE) },
                loadVault = { _, _ -> null }, saveVault = { _, _, _ -> true },
                exchange = MatrixExchangeMode(resolve = { f.binding }, fallbackAvailable = { true }, rememberTenant = { false }),
            )
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { transport.syncWorkspace() })
            assertTrue(f.reasons.isEmpty())
            assertTrue(f.requests.isEmpty())
            transport.close()
        }
    }

    /**
     * Core's tenant read fails; the organisation last resolved to `atelier`, whose access ends while today's
     * homeserver is being discovered: no browser, no sign-in, nothing sent to the organisation slug's homeserver.
     */
    @Test fun theRememberedTenantsEndDuringDiscoveryStopsTheFallback() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.legacyStored = null
            f.ssoGrant = "login-1"
            f.onDiscover = { f.accounts.account(tenantServer).endAccess { true } }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue("no sign-in", f.requests.none { "/login" in it })
            assertTrue("nothing synced on the organisation slug's homeserver", f.requests.none { "/sync" in it })
            assertTrue(f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
        // It ends once the browser was asked for, before it shows: nothing is shown, and nothing is kept.
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            var presented = 0
            val transport = MatrixChannelConversationTransport(
                roomClient = MatrixRoomClient(CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()),
                    LoopbackPolicy.REFUSE, SessionFence(), MatrixHttpStub { request -> f.requests += request.url; MatrixHttpReply(404) }),
                organisationId = orgId, organisationSlug = "acme-sa", matrixDomain = "kodera.test", vaultDeviceId = "device-1",
                initialExpectedSubject = subject, expectedSubjectProvider = { subject },
                ssoAuthorizer = object : MatrixSsoAuthorizer {
                    override fun authorize(request: MatrixSsoRedirectRequest) = authorize(request) {}
                    override fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
                        // Queued for the main thread; a sibling records the end meanwhile.
                        f.accounts.account(tenantServer).endAccess { true }
                        beforePresent()
                        presented++
                        return MatrixSsoTokenGrant("login-1", "kodera://matrix")
                    }
                },
                loadVault = { _, _ -> null }, saveVault = { _, _, bytes -> f.legacySaved += bytes; true },
                exchange = f.mode,
            )
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { transport.asMemberAction { transport.syncWorkspace() } })
            assertEquals(0, presented)
            assertTrue(f.requests.none { "/login" in it })
            assertTrue(f.legacySaved.isEmpty())
            transport.close()
        }
    }

    /** `/refresh` answered `200` with a rotation that cannot be kept: the spent token never goes out again. */
    @Test fun anUnusableRotationIsLoggedOutAndTheSpentRefreshTokenIsNeverResent() {
        // A valid access token with an empty refresh token.
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex")))).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt-new","refresh_token":""}""".toByteArray()) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
            assertEquals("the unusable rotation is logged out", listOf("syt-new"), f.logouts.toList())
            assertTrue(f.accounts.account(tenantServer).isRefused("syt-old"))
            f.requests.clear()
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertEquals(listOf("""{"refresh_token":"syr-old"}"""), f.refreshBodies.toList())
            assertTrue(f.requests.none { "syt-old" in it })
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
        }
        // An access token that is not a token, with a rotated refresh token.
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex")))).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt\nbad","refresh_token":"syr-rot"}""".toByteArray()) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.accounts.account(tenantServer).isRefused("syt-old"))
            f.requests.clear()
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertEquals(1, f.refreshBodies.size)
            assertTrue(f.requests.none { "syt-old" in it || "syr-old" in it })
        }
    }

    /**
     * Two reads share the cached session: the first holds the sync lock with its request in flight, the second
     * waits for it. A sibling records the end meanwhile: the second never sends its request.
     */
    @Test fun aSyncQueuedBehindAnotherNeverSendsOnceTheAccessEnded() {
        Fixture().use { f ->
            f.stored = session("syt-1")
            assertEquals("s-syt-1", f.transport.syncWorkspace())
            f.requests.clear()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.onSync = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val room = "!room:$tenantServer"
            val first = async { f.transport.syncRoom(room, null, null).nextBatch }
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val queued = java.util.concurrent.atomic.AtomicReference<Thread>()
            val second = async { queued.set(Thread.currentThread()); f.transport.syncRoom(room, null, null).nextBatch }
            val deadline = System.nanoTime() + 10_000_000_000L
            while ((queued.get()?.state != Thread.State.BLOCKED) && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals("the second read waits on the sync lock", Thread.State.BLOCKED, queued.get()?.state)
            f.accounts.account(tenantServer).endAccess { f.stored = null; true }
            f.onSync = {}
            release.countDown()
            assertEquals("s-syt-1", outcomeOf(first))
            assertEquals(MatrixClientError.ACCESS_ENDED, outcomeOf(second))
            assertEquals("only the request already in flight went out", 1, f.requests.size)
        }
    }

    /** Attempts spent without four consecutive server answers: a transient failure, and the fallback stays shut. */
    @Test fun spentAttemptsNeverOpenTheFallback() {
        val sent = CopyOnWriteArrayList<String>()
        val store = MatrixSessionExchangeDeadlines.InMemory()
        val outcome = exchangeClient(store, sent, 503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 429, 503)
            .exchange(tenantEndpoint, tenantServer, "@$subject:$tenantServer", "AAAAAAAAAAAAAAAAAAAAAA", { "idt" }, SessionFence(),
                scope = store.beginSession(realmIssuer, subject))
        assertEquals(12, sent.size)
        Fixture(mutableListOf(outcome, outcome), fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            assertEquals(MatrixClientError.TRY_LATER, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.TRY_LATER, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue(f.requests.isEmpty())
        }
    }

    // ---- Round 5 ----

    private val orgServer = "acme-sa.kodera.test"

    /**
     * Core's tenant read failed and the member opened messages on today's homeserver; the organisation last
     * resolved to `atelier`. A sibling ends `atelier`: the warm session sends nothing more, polled or queued.
     */
    @Test fun aFallbackSessionStopsOnceTheRememberedTenantEnds() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.legacyStored = session("syt-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.requests.clear()
            f.accounts.account(tenantServer).endAccess { true }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncRoom("!room:$orgServer", "s1", null) })
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue("the organisation server's bearer is never sent again", f.requests.isEmpty())
            assertTrue(f.ssoRequests.isEmpty())
        }
        // A read queued on the sync lock behind one in flight: it never goes out once the remembered tenant ended.
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.legacyStored = session("syt-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.requests.clear()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.onSync = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val room = "!room:$orgServer"
            val first = async { f.transport.syncRoom(room, null, null).nextBatch }
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val queued = java.util.concurrent.atomic.AtomicReference<Thread>()
            val second = async { queued.set(Thread.currentThread()); f.transport.syncRoom(room, null, null).nextBatch }
            val deadline = System.nanoTime() + 10_000_000_000L
            while ((queued.get()?.state != Thread.State.BLOCKED) && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals("the second read waits on the sync lock", Thread.State.BLOCKED, queued.get()?.state)
            f.accounts.account(tenantServer).endAccess { true }
            f.onSync = {}
            release.countDown()
            assertEquals("s-syt-acme", outcomeOf(first))
            assertEquals(MatrixClientError.ACCESS_ENDED, outcomeOf(second))
            assertEquals("only the request already in flight went out", 1, f.requests.size)
        }
    }

    /** The remembered tenant ends while the browser is open: its login token is never redeemed, so nothing needs a logout. */
    @Test fun anEndRecordedWhileTheBrowserIsOpenRedeemsNoLoginToken() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.ssoGrant = "login-1"
            f.onAuthorize = { f.accounts.account(tenantServer).endAccess { true } }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals("the browser did open", 1, f.ssoRequests.size)
            assertTrue("no login", f.requests.none { "/_matrix/client/v3/login" in it })
            assertTrue("no logout", f.requests.none { "/logout" in it })
            assertTrue(f.logouts.isEmpty())
            assertTrue(f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
    }

    private fun digestOf(token: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * `/refresh` answered `200` with a rotation that cannot be kept; then the process restarts over the surviving
     * vault row. The spent session is refused from disk: a fresh exchange runs, and `syr-old` never goes out again.
     */
    @Test fun aSpentRefreshTokenStaysRefusedAcrossARestart() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-refused").toFile()
        Fixture(store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            assertEquals("s-syt-old", f.transport.syncWorkspace())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt-new","refresh_token":""}""".toByteArray()) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
            assertEquals("the unusable rotation is logged out", listOf("syt-new"), f.logouts.toList())
            assertEquals(1, f.refreshBodies.size)
        }
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(listOf(digestOf("syt-old")), reopened.readRefused(reopened.beginSession(realmIssuer, subject), tenantServer))
        // A new process: new store, new accounts, new transport; the vault row survived.
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex"))), store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.refusedTokens = setOf("syt-old")
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
            assertTrue("syr-old is never resubmitted", f.refreshBodies.isEmpty())
            assertTrue(f.requests.none { "syt-old" in it })
        }
    }

    /** `/refresh` answered `200` with a body that is not a rotation: the token is spent all the same. */
    @Test fun aRefreshAnswerThatCannotBeReadStillSpendsTheRefreshToken() {
        val bodies = listOf("""{"access_token":"","refresh_token":"syr-new"}""", "not json")
        for (body in bodies) {
            val directory = java.nio.file.Files.createTempDirectory("exchange-refused-decode").toFile()
            Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex"))), store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
                f.stored = session("syt-old", refresh = "syr-old")
                assertEquals("s-syt-old", f.transport.syncWorkspace())
                f.refusedTokens = setOf("syt-old")
                f.refreshReply = { MatrixHttpReply(200, body.toByteArray()) }
                assertEquals(body, MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
                assertTrue(body, f.accounts.account(tenantServer).isRefused("syt-old"))
                val reopened = FileMatrixSessionExchangeDeadlines(directory)
                assertEquals(body, listOf(digestOf("syt-old")), reopened.readRefused(reopened.beginSession(realmIssuer, subject), tenantServer))
                f.requests.clear()
                assertEquals(body, "s-syt-ex", f.transport.syncWorkspace())
                assertEquals("syr-old went out once: $body", listOf("""{"refresh_token":"syr-old"}"""), f.refreshBodies.toList())
                assertTrue(body, f.requests.none { "syt-old" in it })
                assertEquals(body, listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
            }
        }
    }

    /** A first `409` that spends the last attempt keeps its `Retry-After` and never opens the fallback. */
    @Test fun aFirstConflictOnTheLastAttemptIsTransientAndKeepsItsWait() {
        val sent = CopyOnWriteArrayList<String>()
        val store = MatrixSessionExchangeDeadlines.InMemory()
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val client = exchangeClient(store, sent, 503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 429, 409, 200,
            clock = clock, retryAfter = { n -> if (n == 12) "600" else "1" })
        val scope = store.beginSession(realmIssuer, subject)
        fun exchange() = client.exchange(tenantEndpoint, tenantServer, "@$subject:$tenantServer", "AAAAAAAAAAAAAAAAAAAAAA",
            { "idt" }, SessionFence(), scope = scope)
        val outcome = exchange()
        assertEquals(MatrixExchangeOutcome.RateLimited, outcome)
        assertEquals(12, sent.size)
        val at = clock.get()
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), exchange())
        assertEquals("nothing is sent before the wait is due", 12, sent.size)
        Fixture(mutableListOf(outcome, outcome), fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            assertEquals(MatrixClientError.TRY_LATER, f.failure { f.transport.syncWorkspace() })
            assertEquals(MatrixClientError.TRY_LATER, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.ssoRequests.isEmpty())
            assertTrue(f.requests.isEmpty())
        }
    }

    /**
     * Core's tenant read fails and today's homeserver session restores and syncs. The remembered tenant ends while
     * a `/sync` is in flight, which then answers `401`: the recovery spends no refresh token and keeps nothing.
     */
    @Test fun aFallbackRecoveryNeverRefreshesOnceTheRememberedTenantEnded() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.onSync = { bearer ->
                if (bearer == "syt-acme") {
                    f.refusedTokens = setOf("syt-acme")
                    f.accounts.account(tenantServer).endAccess { true }
                }
            }
            f.refreshReply = rotated
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertTrue("no refresh token is spent", f.refreshBodies.isEmpty())
            assertTrue(f.requests.none { "/_matrix/client/v3/refresh" in it })
            assertTrue("nothing is kept", f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
        // The tenant ends while `/refresh` is in flight: the rotation is logged out, never sealed.
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            f.onRefresh = { f.accounts.account(tenantServer).markEndedNow() }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals(1, f.refreshBodies.size)
            assertEquals("the rotation is logged out", listOf("syt-rot"), f.logouts.toList())
            assertTrue("nothing is kept", f.legacySaved.isEmpty() && f.saved.isEmpty())
            assertTrue(f.requests.none { "syt-rot" in it && "/sync" in it })
        }
    }

    /** A tenant remembered (and ended) while the browser is open stops the fallback before `/login` or its seal. */
    @Test fun aTenantRememberedWhileTheBrowserIsOpenStillStopsTheFallback() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.onAuthorize = {
                f.accounts.rememberTenant(orgId, "atelier")
                f.accounts.account(tenantServer).endAccess { true }
            }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals("the browser did open", 1, f.ssoRequests.size)
            assertTrue("no login", f.requests.none { "/_matrix/client/v3/login" in it })
            assertTrue(f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
        // Remembered and ended while the login token is redeemed: the new session is logged out, never sealed.
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            f.onLogin = {
                f.accounts.rememberTenant(orgId, "atelier")
                f.accounts.account(tenantServer).endAccess { true }
            }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertTrue(f.requests.any { "/_matrix/client/v3/login" in it })
            assertEquals(listOf("syt-sso"), f.logouts.toList())
            assertTrue(f.legacySaved.isEmpty() && f.saved.isEmpty())
        }
    }

    /** An end already published while an exchange holds the account's lock is reported at once, never behind the lock. */
    @Test fun anEndPublishedWhileAWriterHoldsTheLockIsReportedWithoutWaiting() {
        val accounts = listOf(MatrixExchangeAccount(), MatrixExchangeAccount(MatrixExchangeAccountRecord(
            read = { MatrixExchangeAccountState() }, write = { true }, remove = { true })))
        for (account in accounts) {
            val held = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val writer = async {
                account.lock.lock()
                try {
                    account.markEndedNow()
                    held.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                } finally { account.lock.unlock() }
                "released"
            }
            try {
                assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS))
                val check = async { try { account.checkNotEnded(); "open" } catch (error: MatrixClientException) { error.reason.name } }
                assertEquals(MatrixClientError.ACCESS_ENDED.name, check.get(2, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(account.lock.isLocked)
            } finally {
                release.countDown()
            }
            assertEquals("released", writer.get(10, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    private fun mode(path: java.nio.file.Path, mode: String) =
        java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(mode))

    /** The refusal is written before `/refresh` goes out: where it cannot be written, nothing is sent at all. */
    @Test fun aRefusalThatCannotBeWrittenSendsNoRefresh() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-refusal-ahead").toFile()
        val path = directory.toPath()
        try {
            Fixture(store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
                f.stored = session("syt-old", refresh = "syr-old")
                assertEquals("s-syt-old", f.transport.syncWorkspace())
                f.refusedTokens = setOf("syt-old")
                f.refreshReply = rotated
                mode(path, "r-x------")
                assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
                assertTrue("no POST /refresh", f.refreshBodies.isEmpty())
                assertTrue(f.requests.none { "/refresh" in it })
                assertTrue(f.saved.isEmpty())
                assertEquals("the unspent refresh token stays", "syr-old", f.stored?.refreshToken)
            }
        } finally { mode(path, "rwx------") }
    }

    /** Matrix hands the refused access token back as its own rotation: a violation, never used or kept. */
    @Test fun aRotationThatRepeatsTheRefusedTokenIsAViolation() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex")))).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            assertEquals("s-syt-old", f.transport.syncWorkspace())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt-old","refresh_token":"syr-rot"}""".toByteArray()) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.saved.isEmpty())
            f.requests.clear()
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertEquals(1, f.refreshBodies.size)
            assertTrue(f.requests.none { "syt-old" in it })
        }
    }

    /**
     * `/refresh` answers `200` (a body that is not JSON) while the exchange directory becomes unwritable, the fence
     * closes and the vault refuses every write. The refusal was written before the request left, so a new process
     * over the surviving vault row (directory writable again) never sends `syr-old` and re-exchanges cleanly.
     */
    @Test fun aRefusalWrittenAheadOutlivesEveryLaterFailure() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-refused-unwritable").toFile()
        val path = directory.toPath()
        var surviving: PersistedMatrixSession? = null
        try {
            Fixture(store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
                f.stored = session("syt-old", refresh = "syr-old")
                assertEquals("s-syt-old", f.transport.syncWorkspace())
                f.refusedTokens = setOf("syt-old")
                f.onRefresh = {
                    mode(path, "r-x------")
                    f.fence.invalidate()
                    f.save = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
                }
                f.refreshReply = { MatrixHttpReply(200, "not json".toByteArray()) }
                val failure = f.failure { f.transport.syncWorkspace() }
                assertTrue("$failure", failure == MatrixClientError.PROTOCOL_VIOLATION || failure == MatrixClientError.SIGNED_OUT)
                assertEquals(1, f.refreshBodies.size)
                assertTrue(f.saved.isEmpty())
                surviving = f.stored
                assertEquals("syr-old", surviving?.refreshToken)
            }
        } finally { mode(path, "rwx------") }
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals("the refusal reached the disk first", listOf(digestOf("syt-old")),
            reopened.readRefused(reopened.beginSession(realmIssuer, subject), tenantServer))
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex"))), store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = surviving
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertTrue("syr-old is never resubmitted", f.refreshBodies.isEmpty())
            assertTrue(f.requests.none { "syt-old" in it })
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION), f.reasons.toList())
        }
    }

    /**
     * The member leaves as Matrix's `200` to `/refresh` arrives: the call fails closed, the old access token is
     * already refused (in memory and on disk), and no rotation is kept. Nothing sends `syr-old` again.
     */
    @Test fun aFenceThatClosesAsTheRefreshIsAnsweredStillLeavesTheOldTokenRefused() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-refused-fence").toFile()
        Fixture(store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            assertEquals("s-syt-old", f.transport.syncWorkspace())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            // The fence closes while Matrix answers, after the refusal was written ahead of the request.
            f.onRefresh = { f.fence.invalidate() }
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.accounts.account(tenantServer).isRefused("syt-old"))
            assertTrue("no rotation is kept after the member left", f.saved.isEmpty())
            assertEquals("syr-old", f.stored?.refreshToken)
            assertEquals(1, f.refreshBodies.size)
        }
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(listOf(digestOf("syt-old")), reopened.readRefused(reopened.beginSession(realmIssuer, subject), tenantServer))
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex"))), store = FileMatrixSessionExchangeDeadlines(directory)).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.refusedTokens = setOf("syt-old")
            assertEquals("s-syt-ex", f.transport.syncWorkspace())
            assertTrue("syr-old is never resubmitted", f.refreshBodies.isEmpty())
            assertTrue(f.requests.none { "syt-old" in it })
        }
    }

    /** A `refresh_token` that is present but not a token is a violation: never a reason to keep the spent one. */
    @Test fun aRefreshTokenThatIsNotATokenIsAViolationAndNeverKeepsTheSpentOne() {
        for (value in listOf("123", "true", "{}", "[]", "\"\"", "\"syr\\u0000bad\"")) {
            Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex")))).use { f ->
                f.stored = session("syt-old", refresh = "syr-old")
                assertEquals("s-syt-old", f.transport.syncWorkspace())
                f.refusedTokens = setOf("syt-old")
                f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt-new","refresh_token":$value}""".toByteArray()) }
                assertEquals(value, MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
                assertEquals(value, listOf("syt-new"), f.logouts.toList())
                assertTrue(value, f.accounts.account(tenantServer).isRefused("syt-old"))
                assertTrue("the vault is not updated: $value", f.saved.isEmpty())
                assertEquals(value, "syr-old", f.stored?.refreshToken)
            }
        }
        // Omitted, or `null`: Matrix keeps the refresh token, and so does the rotation.
        for (body in listOf("""{"access_token":"syt-new"}""", """{"access_token":"syt-new","refresh_token":null}""")) {
            Fixture().use { f ->
                f.stored = session("syt-old", refresh = "syr-old")
                assertEquals("s-syt-old", f.transport.syncWorkspace())
                f.refusedTokens = setOf("syt-old")
                f.refreshReply = { MatrixHttpReply(200, body.toByteArray()) }
                assertEquals(body, "s-syt-new", f.transport.syncWorkspace())
                assertEquals(body, "syr-old", f.saved.single().refreshToken)
                assertTrue(body, f.logouts.isEmpty())
            }
        }
    }

    // ---- Round 7 ----

    /**
     * A sibling holds the tenant's lock while it records that tenant's end. Here [arm] remembers that tenant once
     * the sibling holds the lock; the sibling ends it [delayMillis] later and lets go. Returns the sibling.
     */
    private fun siblingEndingTenant(f: Fixture, delayMillis: Long = 300): Pair<() -> Unit, java.util.concurrent.Future<String>> {
        val tenant = f.accounts.account(tenantServer)
        val go = java.util.concurrent.CountDownLatch(1)
        val held = java.util.concurrent.CountDownLatch(1)
        val sibling = async {
            go.await(10, java.util.concurrent.TimeUnit.SECONDS)
            tenant.lock.lock()
            try {
                f.accounts.rememberTenant(orgId, "atelier")
                held.countDown()
                Thread.sleep(delayMillis)
                tenant.markEndedNow()
                tenant.endAccess { true }
            } finally { tenant.lock.unlock() }
            "ended"
        }
        val arm = { go.countDown(); check(held.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
        return arm to sibling
    }

    /**
     * The fallback's sign-in is about to be sealed while no tenant is remembered. A sibling remembers `atelier`
     * (holding its lock while it records the end) right after the locks were chosen: the seal waits for that lock,
     * sees the end, keeps nothing and logs the new session out.
     */
    @Test fun aTenantRememberedAsTheFallbackSealsIsCheckedUnderItsLock() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            val (arm, sibling) = siblingEndingTenant(f)
            var armed = false
            f.onLogin = { armed = true }
            // The read that chooses the locks finds nothing; the sibling remembers `atelier` right after it.
            f.rememberedHook = { if (armed) { armed = false; arm(); true } else false }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.asMemberAction { f.transport.syncWorkspace() } })
            assertEquals("ended", sibling.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("nothing is sealed", f.legacySaved.isEmpty() && f.saved.isEmpty())
            assertEquals(listOf("syt-sso"), f.logouts.toList())
        }
    }

    /**
     * A fallback session's `/refresh` is in flight when a sibling remembers `atelier` (holding its lock while it
     * records the end): the seal re-takes every live lock, sees the end, keeps nothing and logs the rotation out.
     */
    @Test fun aTenantRememberedWhileTheRefreshIsInFlightIsCheckedUnderItsLock() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            val (arm, sibling) = siblingEndingTenant(f)
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            f.onRefresh = { arm() }
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertEquals("ended", sibling.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, f.refreshBodies.size)
            assertTrue("nothing is sealed", f.legacySaved.isEmpty() && f.saved.isEmpty())
            assertEquals("the rotation is logged out", listOf("syt-rot"), f.logouts.toList())
            assertTrue(f.requests.none { "syt-rot" in it && "/sync" in it })
        }
    }

    /**
     * The fallback queues the browser while no tenant is remembered; before the main thread shows it, a sibling
     * remembers `atelier` and ends it. The last, non-blocking check finds it: nothing is shown.
     */
    @Test fun aTenantRememberedAndEndedWhileTheBrowserIsQueuedStopsItsPresentation() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            var presented = 0
            val transport = MatrixChannelConversationTransport(
                roomClient = MatrixRoomClient(CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()),
                    LoopbackPolicy.REFUSE, SessionFence(), MatrixHttpStub { request -> f.requests += request.url; MatrixHttpReply(404) }),
                organisationId = orgId, organisationSlug = "acme-sa", matrixDomain = "kodera.test", vaultDeviceId = "device-1",
                initialExpectedSubject = subject, expectedSubjectProvider = { subject },
                ssoAuthorizer = object : MatrixSsoAuthorizer {
                    override fun authorize(request: MatrixSsoRedirectRequest) = authorize(request) {}
                    override fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
                        // Queued for the main thread; a sibling remembers the tenant and records its end meanwhile.
                        f.accounts.rememberTenant(orgId, "atelier")
                        f.accounts.account(tenantServer).endAccess { true }
                        beforePresent()
                        presented++
                        return MatrixSsoTokenGrant("login-1", "kodera://matrix")
                    }
                },
                loadVault = { _, _ -> null }, saveVault = { _, _, bytes -> f.legacySaved += bytes; true },
                exchange = f.mode,
            )
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { transport.asMemberAction { transport.syncWorkspace() } })
            assertEquals("no browser is shown", 0, presented)
            assertTrue(f.requests.none { "/login" in it })
            assertTrue(f.legacySaved.isEmpty())
            transport.close()
        }
    }

    /**
     * Without the exchange, `/refresh` answers `200` with a refresh token that is not a token: the rotation is
     * logged out, the held session and the stored row lose the spent refresh token, and the next `401` signs in
     * again instead of sending it a second time.
     */
    @Test fun withoutTheExchangeAnUnusableRotationNeverLeavesTheSpentRefreshTokenBehind() {
        Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val transport = f.newTransport(exchanged = false)
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = { MatrixHttpReply(200, """{"access_token":"syt-new","refresh_token":123}""".toByteArray()) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { transport.syncWorkspaceLegacy() })
            assertEquals(listOf("syt-new"), f.logouts.toList())
            assertNull("the stored row lost the spent refresh token", f.legacyStored?.refreshToken)
            assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { transport.syncWorkspaceLegacy() })
            assertEquals("no second /refresh", 1, f.refreshBodies.size)
            assertTrue(f.reasons.isEmpty())
        }
    }

    private fun MatrixChannelConversationTransport.syncWorkspaceLegacy(): String =
        syncRoom("!room:$orgServer", null, null).nextBatch

    // ---- Round 8 ----

    private val unusableRotation = { MatrixHttpReply(200, """{"access_token":"syt-new","refresh_token":123}""".toByteArray()) }

    /** The app's strip: under the vault's lock, only while the realm session holds, only from the spent session's row. */
    private fun realmStrip(f: Fixture, before: () -> Unit = {}): (String, String, String) -> Boolean = { _, _, spent ->
        before()
        synchronized(f) {
            f.legacyStored?.takeIf { it.accessToken == spent && it.refreshToken != null }
                ?.let { f.legacyStored = it.copy(refreshToken = null) }
        }
        true
    }

    /**
     * Without the exchange, `/refresh` answers an unusable `200`, and the channel closes while its rotation is being
     * logged out: the channel's own seal is refused, but the spent refresh token is still dropped from the row, so
     * the reopened channel signs in again instead of sending it a second time.
     */
    @Test fun aChannelClosedWhileTheUnusableRotationIsLoggedOutStillDropsTheSpentRefreshToken() {
        Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val channel = SessionFence()
            // Bound to the channel, as the app's seal is.
            f.legacySave = { bytes ->
                if (channel.isInvalidated) false
                else { f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            }
            val transport = f.newTransport(channel, exchanged = false, strip = realmStrip(f))
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = unusableRotation
            f.onLogout = { channel.invalidate() }
            val failure = f.failure { transport.syncWorkspaceLegacy() }
            assertTrue("$failure", failure == MatrixClientError.PROTOCOL_VIOLATION || failure == MatrixClientError.SIGNED_OUT)
            assertEquals(listOf("syt-new"), f.logouts.toList())
            assertNull("the stored row lost the spent refresh token", f.legacyStored?.refreshToken)
            f.onLogout = {}
            val reopened = f.newTransport(SessionFence(), exchanged = false, strip = realmStrip(f))
            assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { reopened.syncWorkspaceLegacy() })
            assertEquals("no second /refresh", 1, f.refreshBodies.size)
        }
    }

    /**
     * The spent token's clean-up is still in flight when a concurrent sync reads the old row back (its refresh token
     * still in it): that sync never sends it again. A sign-in stores a replacement before the clean-up lands: the
     * replacement keeps its own refresh token.
     */
    @Test fun aRowReadBackWhileTheSpentTokenIsBeingDroppedNeverSendsItAgain() {
        Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val transport = f.newTransport(exchanged = false, strip = realmStrip(f) {
                entered.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            })
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = unusableRotation
            val first = async { transport.syncWorkspaceLegacy() }
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("syr-old", f.legacyStored?.refreshToken)
                assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { transport.syncWorkspaceLegacy() })
                assertEquals("no second /refresh", 1, f.refreshBodies.size)
                f.legacyStored = session("syt-newer", refresh = "syr-newer", server = orgServer)
            } finally {
                release.countDown()
            }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, outcomeOf(first))
            assertEquals("syt-newer", f.legacyStored?.accessToken)
            assertEquals("the replacement keeps its refresh token", "syr-newer", f.legacyStored?.refreshToken)
            assertTrue(f.legacySaved.isEmpty())
        }
        // Without the app's strip, the stand-in compares before it saves: a replacement is never overwritten either.
        Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val transport = f.newTransport(exchanged = false)
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = unusableRotation
            // The strip runs on the answer itself, before the unusable rotation is logged out; a replacement stored
            // during that logout is never touched.
            f.onLogout = { f.legacyStored = session("syt-newer", refresh = "syr-newer", server = orgServer) }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { transport.syncWorkspaceLegacy() })
            assertEquals("syr-newer", f.legacyStored?.refreshToken)
            assertEquals("only the spent row was stripped", listOf(null),
                f.legacySaved.map { PersistedMatrixSession.decodeVaultBytes(it) }.filter { it.accessToken == "syt-old" }.map { it.refreshToken })
        }
    }

    /**
     * A sibling that publishes `atelier` and records its end in one step, under the write side of the tenant
     * lock. [arm] starts it and gives it [waitMillis] to land; the second value tells whether it has.
     */
    private fun siblingPublishingEndedTenant(f: Fixture, waitMillis: Long = 300):
        Triple<() -> Unit, java.util.concurrent.atomic.AtomicBoolean, java.util.concurrent.Future<String>> {
        val go = java.util.concurrent.CountDownLatch(1)
        val landed = java.util.concurrent.CountDownLatch(1)
        val published = java.util.concurrent.atomic.AtomicBoolean(false)
        val sibling = async {
            go.await(10, java.util.concurrent.TimeUnit.SECONDS)
            val tenant = f.accounts.account(tenantServer)
            f.accounts.tenantPublishLock.writeLock().lock()
            try {
                f.accounts.rememberTenant(orgId, "atelier")
                tenant.markEndedNow()
                published.set(true)
            } finally { f.accounts.tenantPublishLock.writeLock().unlock() }
            landed.countDown()
            tenant.endAccess { true }
            "ended"
        }
        val arm = { go.countDown(); landed.await(waitMillis, java.util.concurrent.TimeUnit.MILLISECONDS); Unit }
        return Triple(arm, published, sibling)
    }

    /**
     * The fallback's sign-in compares its locked accounts with the remembered tenants (none) and a sibling then tries
     * to publish `atelier` and record its end: it waits until the seal is committed, so no tenant appears between
     * the comparison and the seal. Once it lands, the session is ended with nothing more sent.
     */
    @Test fun noTenantIsPublishedBetweenTheFallbacksComparisonAndItsSeal() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            val (arm, published, sibling) = siblingPublishingEndedTenant(f)
            val seenAtSeal = CopyOnWriteArrayList<Boolean>()
            f.legacySave = { bytes -> seenAtSeal += published.get(); f.legacySaved += bytes; true }
            var reads = -1
            f.onLogin = { reads = 0 }
            // The second read after the login is the comparison under the locks; the sibling starts right after it.
            f.rememberedHook = { if (reads >= 0 && ++reads == 2) { arm(); true } else false }
            runCatching { f.transport.asMemberAction { f.transport.syncWorkspace() } }
            assertEquals("ended", sibling.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the seal committed before any tenant was published", listOf(false), seenAtSeal.toList())
            f.rememberedHook = { false }
            f.requests.clear()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.requests.isEmpty())
        }
    }

    /** As above, for the seal of a fallback session's rotation after `/refresh`. */
    @Test fun noTenantIsPublishedBetweenTheRotationsComparisonAndItsSeal() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            val (arm, published, sibling) = siblingPublishingEndedTenant(f)
            val seenAtSeal = CopyOnWriteArrayList<Boolean>()
            f.legacySave = { bytes -> seenAtSeal += published.get(); f.legacySaved += bytes; true }
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            var armed = false
            f.onRefresh = { armed = true }
            f.rememberedHook = { if (armed) { armed = false; arm(); true } else false }
            runCatching { f.transport.syncWorkspace() }
            assertEquals("ended", sibling.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, f.refreshBodies.size)
            assertEquals("the seal committed before any tenant was published", listOf(false), seenAtSeal.toList())
            f.rememberedHook = { false }
            f.requests.clear()
            assertEquals(MatrixClientError.ACCESS_ENDED, f.failure { f.transport.syncWorkspace() })
            assertTrue(f.requests.isEmpty())
        }
    }

    /**
     * A fallback session's `/refresh` answers a valid rotation, but the remembered tenant can no longer be read before
     * the seal (at the comparison, or as the locks are taken again): nothing is kept and the rotation is logged out.
     */
    @Test fun aRotationWhoseGuardsCannotBeReadBeforeTheSealIsLoggedOut() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            var unreadable = false
            f.onRefresh = { unreadable = true }
            f.rememberedHook = { if (unreadable) throw MatrixExchangeStorageException("unreadable") else false }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertEquals(1, f.refreshBodies.size)
            assertTrue("nothing is sealed", f.legacySaved.isEmpty() && f.saved.isEmpty())
            assertEquals("the rotation is logged out once", listOf("syt-rot"), f.logouts.toList())
        }
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            var reads = -1
            // A tenant remembered while `/refresh` is in flight: the locks are taken again, and that read fails.
            f.onRefresh = { f.accounts.rememberTenant(orgId, "atelier"); reads = 0 }
            f.rememberedHook = { if (reads >= 0 && ++reads >= 2) throw MatrixExchangeStorageException("unreadable") else false }
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { f.transport.syncWorkspace() })
            assertTrue("nothing is sealed", f.legacySaved.isEmpty() && f.saved.isEmpty())
            assertEquals("the rotation is logged out once", listOf("syt-rot"), f.logouts.toList())
        }
    }

    // ---- Round 9 ----

    /**
     * Without the exchange, `/refresh` answers an unusable `200` and the logout of that rotation stays blocked. The
     * channel closes and reopens meanwhile: the reopened transport never sends the spent refresh token again, whether
     * the stored row already lost it (the strip runs on the answer, before the logout) or the strip was refused (the
     * realm session's shared record of spent tokens stands in).
     */
    @Test fun aChannelReopenedWhileTheUnusableRotationsLogoutIsBlockedNeverResendsTheSpentToken() {
        for (stripLands in listOf(true, false)) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val spent = MatrixSpentRefreshTokens()
            val strip: (String, String, String) -> Boolean = if (stripLands) realmStrip(f) else { _, _, _ -> false }
            val channel = SessionFence()
            val first = f.newTransport(channel, exchanged = false, strip = strip, spent = spent)
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = unusableRotation
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.onLogout = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val pending = async { first.syncWorkspaceLegacy() }
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("stripLands=$stripLands", if (stripLands) null else "syr-old", f.legacyStored?.refreshToken)
                channel.invalidate()
                val reopened = f.newTransport(SessionFence(), exchanged = false, strip = strip, spent = spent)
                assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { reopened.syncWorkspaceLegacy() })
                assertEquals("stripLands=$stripLands: no second /refresh", 1, f.refreshBodies.size)
                assertTrue(f.refreshBodies.none { it != """{"refresh_token":"syr-old"}""" })
            } finally {
                release.countDown()
            }
            outcomeOf(pending)
            assertEquals(1, f.refreshBodies.size)
        }
    }

    /**
     * Without the exchange, `/refresh` rotates validly but the rotation cannot be kept: the channel's seal is refused,
     * or it throws. Either way the rotation is logged out, the stored row loses the spent refresh token, and a
     * reopened transport never sends that token again.
     */
    @Test fun aValidRotationThatCannotBeKeptIsLoggedOutAndLeavesNoSpentTokenBehind() {
        for (failure in listOf("refused", "throws")) for (hooked in listOf(true, false)) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes ->
                val row = PersistedMatrixSession.decodeVaultBytes(bytes)
                when {
                    row.accessToken != "syt-rot" -> { f.legacySaved += bytes; f.legacyStored = row; true }
                    failure == "refused" -> false
                    else -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                }
            }
            val strip = if (hooked) realmStrip(f) else null
            val transport = f.newTransport(exchanged = false, strip = strip)
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val error = f.failure { transport.syncWorkspaceLegacy() }
            assertEquals("$failure/$hooked", if (failure == "refused") MatrixClientError.SIGNED_OUT else MatrixClientError.SERVICE_UNAVAILABLE, error)
            assertEquals("$failure/$hooked: the rotation is logged out", listOf("syt-rot"), f.logouts.toList())
            assertEquals("syt-old", f.legacyStored?.accessToken)
            assertNull("$failure/$hooked: the spent refresh token is stripped", f.legacyStored?.refreshToken)
            val reopened = f.newTransport(exchanged = false, strip = strip)
            assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { reopened.syncWorkspaceLegacy() })
            assertEquals("$failure/$hooked: no second /refresh", 1, f.refreshBodies.size)
        }
    }

    /**
     * Two transports share one vault row with no app strip hook. One spends the row's refresh token on an unusable
     * answer, and its stand-in strip has loaded the old row when the other stores a new sign-in: that save waits for
     * the strip, so the newer session is never overwritten with the old one.
     */
    @Test fun theStandInStripNeverOverwritesASiblingsNewerSignIn() {
        Fixture().use { f ->
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            f.legacyStored = session("syt-b", refresh = null, server = orgServer)
            val sibling = f.newTransport(exchanged = false)
            assertEquals("s-syt-b", sibling.syncWorkspaceLegacy())
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val spender = f.newTransport(exchanged = false)
            assertEquals("s-syt-old", spender.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old", "syt-b")
            f.refreshReply = unusableRotation
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            val armed = java.util.concurrent.atomic.AtomicBoolean(false)
            val signIn = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<String>>()
            val siblingAtSave = java.util.concurrent.CountDownLatch(1)
            val loadOk = f.legacyLoad
            f.onRefresh = { armed.set(true) }
            f.onLogin = { siblingAtSave.countDown() }
            f.legacyLoad = {
                val snapshot = loadOk()
                if (armed.compareAndSet(true, false)) {
                    // The strip holds the old row; the sibling signs in and reaches its save meanwhile.
                    signIn.set(async { sibling.syncWorkspaceLegacy() })
                    assertTrue(siblingAtSave.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    Thread.sleep(300)
                }
                snapshot
            }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { spender.syncWorkspaceLegacy() })
            assertEquals("s-syt-sso", signIn.get().get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the newer sign-in is the row", "syt-sso", f.legacyStored?.accessToken)
            assertEquals("syr-sso", f.legacyStored?.refreshToken)
            assertEquals("the strip landed before the sign-in's save",
                listOf("syt-old", "syt-sso"), f.legacySaved.map { PersistedMatrixSession.decodeVaultBytes(it).accessToken })
        }
    }

    /**
     * The tenant read under the account locks flips (remembered, then not, then remembered again): the comparison
     * fails once and the locks are re-taken; the seal is never committed outside the publication read lock.
     */
    @Test fun aFlappingRememberedTenantNeverLetsTheSealRunUnlocked() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.accounts.rememberTenant(orgId, "atelier")
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            val holdsAtSeal = CopyOnWriteArrayList<Int>()
            f.legacySave = { bytes -> holdsAtSeal += f.accounts.tenantPublishLock.readHoldCount; f.legacySaved += bytes; true }
            var reads = -1
            f.onLogin = { reads = 0 }
            // After the login: the read that chooses the locks finds `atelier`, the comparison finds none, the next finds it.
            f.rememberedHook = { reads >= 0 && ++reads == 2 }
            assertEquals("s-syt-sso", f.transport.asMemberAction { f.transport.syncWorkspace() })
            assertEquals("committed under the publication read lock", listOf(1), holdsAtSeal.toList())
            assertTrue("the locks were taken again", reads >= 4)
        }
    }

    /**
     * A rotation sealed after its guards changed finds the slot replaced by a sibling: it is logged out, with every
     * account lock and the publication read lock released, so a sign-out's write lock is never held behind it.
     */
    @Test fun aReplacedRotationIsLoggedOutWithNoLockHeld() {
        Fixture(tenantReadable = false, fallbackAvailable = true).use { f ->
            f.legacyStored = session("syt-acme", refresh = "syr-acme", server = orgServer)
            assertEquals("s-syt-acme", f.transport.asMemberAction { f.transport.syncWorkspace() })
            f.refusedTokens = setOf("syt-acme")
            f.refreshReply = rotated
            // While `/refresh` is in flight a tenant is remembered (the guards change) and a sibling replaces the slot.
            f.onRefresh = {
                f.accounts.rememberTenant(orgId, "atelier")
                f.legacyStored = session("syt-other", refresh = "syr-other", server = orgServer)
            }
            val readHolds = CopyOnWriteArrayList<Int>()
            val accountLocksHeld = CopyOnWriteArrayList<Boolean>()
            val writerGotIn = CopyOnWriteArrayList<Boolean>()
            f.onLogout = { token ->
                if (token == "syt-rot") {
                    readHolds += f.accounts.tenantPublishLock.readHoldCount
                    accountLocksHeld += listOf(orgServer, tenantServer).any { f.accounts.account(it).lock.isHeldByCurrentThread }
                    // A sign-out takes the write lock while this logout is still open.
                    writerGotIn += async {
                        val lock = f.accounts.tenantPublishLock.writeLock()
                        lock.tryLock(2, java.util.concurrent.TimeUnit.SECONDS).also { if (it) lock.unlock() }
                    }.get(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            assertEquals("s-syt-other", f.transport.syncWorkspace())
            assertEquals(listOf("syt-rot"), f.logouts.toList())
            assertEquals(listOf(0), readHolds.toList())
            assertEquals(listOf(false), accountLocksHeld.toList())
            assertEquals(listOf(true), writerGotIn.toList())
            assertTrue("nothing overwrote the sibling's row", f.legacySaved.isEmpty())
        }
    }

    /** Exchange mode: an issued session that cannot be sealed, and an unusable rotation, are logged out with no lock held. */
    @Test fun exchangeLogoutsNeverRunUnderTheAccountLock() {
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-refused")))).use { f ->
            f.save = { false }
            val held = CopyOnWriteArrayList<Boolean>()
            f.onBindingLogout = { held += f.accounts.account(tenantServer).lock.isHeldByCurrentThread }
            assertEquals(MatrixClientError.SIGNED_OUT, f.failure { f.transport.syncWorkspace() })
            assertEquals(listOf("syt-refused"), f.logouts.toList())
            assertEquals(listOf(false), held.toList())
        }
        Fixture(mutableListOf(MatrixExchangeOutcome.Issued(session("syt-ex")))).use { f ->
            f.stored = session("syt-old", refresh = "syr-old")
            f.transport.syncWorkspace()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = unusableRotation
            val held = CopyOnWriteArrayList<Boolean>()
            f.onLogout = { held += f.accounts.account(tenantServer).lock.isHeldByCurrentThread || f.accounts.tenantPublishLock.readHoldCount > 0 }
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { f.transport.syncWorkspace() })
            assertEquals(listOf("syt-new"), f.logouts.toList())
            assertEquals(listOf(false), held.toList())
        }
    }

    /** What a process holds for a tenant: unread, read as absent, or a slug; a slug published meanwhile wins over a read. */
    @Test fun theTenantCacheTellsUnreadFromAbsentAndNeverOverridesAPublication() {
        val accounts = MatrixExchangeAccounts()
        assertEquals(MatrixTenantLookup.Unloaded, accounts.tenantLookup("k"))
        assertNull(accounts.cacheTenantIfUnloaded("k", null))
        assertEquals(MatrixTenantLookup.KnownAbsent, accounts.tenantLookup("k"))
        assertNull(accounts.tenant("k"))
        assertNull("a later read never replaces what is held", accounts.cacheTenantIfUnloaded("k", "atelier"))
        assertEquals("still known absent", MatrixTenantLookup.KnownAbsent, accounts.tenantLookup("k"))
        assertNull(accounts.tenant("k"))
        accounts.rememberTenant("k", "atelier")
        assertEquals(MatrixTenantLookup.Found("atelier"), accounts.tenantLookup("k"))
        assertEquals("atelier", accounts.cacheTenantIfUnloaded("k", "studio"))
        assertEquals("the publication stands", MatrixTenantLookup.Found("atelier"), accounts.tenantLookup("k"))
        assertEquals("atelier", accounts.tenant("k"))
        assertEquals("studio", accounts.cacheTenantIfUnloaded("j", "studio"))
        accounts.clear()
        assertEquals(MatrixTenantLookup.Unloaded, accounts.tenantLookup("k"))
    }
    // ---- Round 10 ----

    /**
     * Switched off, Matrix answers `/refresh` with a valid rotation and the fence closes in the strip that runs on that
     * answer (before the body is read). The call fails closed, nothing is stored, and the rotation Matrix just issued
     * is logged out rather than left live. The same holds for a fence that closes while the rotation is saved.
     */
    @Test fun aRotationAnsweredAsTheFenceClosesIsLoggedOutAndNeverKept() {
        for (closes in listOf("strip", "save")) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val channel = SessionFence()
            f.legacySave = { bytes ->
                val row = PersistedMatrixSession.decodeVaultBytes(bytes)
                if (closes == "save" && row.accessToken == "syt-rot") channel.invalidate()
                f.legacySaved += bytes; f.legacyStored = row; true
            }
            val transport = f.newTransport(channel, exchanged = false, strip = realmStrip(f) { if (closes == "strip") channel.invalidate() })
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            assertEquals(closes, MatrixClientError.SIGNED_OUT, f.failure { transport.syncWorkspaceLegacy() })
            assertTrue("$closes: the rotation is logged out", "syt-rot" in f.logouts)
            if (closes == "strip") {
                assertTrue("no rotation is saved", f.legacySaved.none { PersistedMatrixSession.decodeVaultBytes(it).accessToken == "syt-rot" })
                assertEquals("syt-old", f.legacyStored?.accessToken)
            }
            assertNull("$closes: no refresh token of a spent or logged-out session is left", f.legacyStored?.refreshToken)
            assertEquals(1, f.refreshBodies.size)
        }
    }

    /**
     * Two switch-off transports share one vault row and both get `401` for it while the first one's `/refresh` is
     * still in flight: the second waits for that outcome and never sends the same refresh token. A valid rotation
     * is adopted by both; a spent answer makes both refuse it (the second signs in again instead).
     */
    @Test fun concurrentSwitchOffRecoveriesOfOneRowSendASingleRefresh() {
        for (answer in listOf("rotated", "spent")) for (shared in listOf(true, false)) Fixture().use { f ->
            val label = "$answer/shared=$shared"
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val spent = if (shared) MatrixSpentRefreshTokens() else null
            val first = f.newTransport(exchanged = false, strip = realmStrip(f), spent = spent)
            val second = f.newTransport(exchanged = false, strip = realmStrip(f), spent = spent)
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = if (answer == "rotated") rotated else unusableRotation
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.onRefresh = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val one = async { first.syncWorkspaceLegacy() }
            val waiterThread = java.util.concurrent.atomic.AtomicReference<Thread>()
            val two: java.util.concurrent.Future<String>
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                two = async { waiterThread.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
                // The second transport got its `401` and is parked on the first one's `/refresh`.
                val deadline = System.nanoTime() + 10_000_000_000L
                while (System.nanoTime() < deadline && f.requests.count { it.endsWith("/sync Bearer syt-old") } < 4) Thread.sleep(5)
                while (System.nanoTime() < deadline && waiterThread.get()?.state.let {
                        it != Thread.State.TIMED_WAITING && it != Thread.State.WAITING }) Thread.sleep(5)
                Thread.sleep(100)
                assertEquals("$label: only one /refresh in flight", 1, f.refreshBodies.size)
            } finally {
                release.countDown()
            }
            if (answer == "rotated") {
                assertEquals(label, "s-syt-rot", outcomeOf(one))
                assertEquals(label, "s-syt-rot", outcomeOf(two))
                assertEquals("syt-rot", f.legacyStored?.accessToken)
            } else {
                assertEquals(label, MatrixClientError.PROTOCOL_VIOLATION, outcomeOf(one))
                assertEquals("$label: the spent token is refused, the waiter signs in again",
                    MatrixClientError.SSO_CALLBACK_UNAVAILABLE, outcomeOf(two))
            }
            assertEquals("$label: one /refresh in all", 1, f.refreshBodies.size)
        }
    }

    /**
     * Switched off, a sibling stores a fresh sign-in while this transport's `/refresh` is in flight. The rotation that
     * then arrives never overwrites it (with the app's strip and with the stand-in): the row keeps the sign-in, the
     * rotation is logged out, and this transport goes on with the sibling's session.
     */
    @Test fun aDelayedRotationNeverOverwritesASiblingsNewerSignIn() {
        for (hooked in listOf(true, false)) Fixture().use { f ->
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val strip = if (hooked) realmStrip(f) else null
            f.legacyStored = session("syt-b", refresh = null, server = orgServer)
            val sibling = f.newTransport(exchanged = false, strip = strip)
            assertEquals("s-syt-b", sibling.syncWorkspaceLegacy())
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val transport = f.newTransport(exchanged = false, strip = strip)
            assertEquals("s-syt-old", transport.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old", "syt-b")
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            f.refreshReply = rotated
            // While `/refresh` is in flight, the sibling's `401` leads to a sign-in that stores `syt-sso`.
            f.onRefresh = { f.onRefresh = {}; assertEquals("s-syt-sso", sibling.syncWorkspaceLegacy()) }
            assertEquals("hooked=$hooked", "s-syt-sso", transport.syncWorkspaceLegacy())
            assertEquals("hooked=$hooked: the sign-in is the row", "syt-sso", f.legacyStored?.accessToken)
            assertEquals("syr-sso", f.legacyStored?.refreshToken)
            assertTrue("hooked=$hooked: the rotation was never stored",
                f.legacySaved.none { PersistedMatrixSession.decodeVaultBytes(it).accessToken == "syt-rot" })
            assertEquals("hooked=$hooked: the rotation is logged out", listOf("syt-rot"), f.logouts.toList())
            assertEquals(1, f.refreshBodies.size)
        }
    }

    /** Switched off, a first sign-in whose save throws is logged out before the storage failure surfaces. */
    @Test fun aFirstSignInWhoseSaveThrowsIsLoggedOut() {
        Fixture().use { f ->
            f.ssoGrant = "login-1"
            f.ssoSession = session("syt-sso", server = orgServer)
            f.legacySave = { throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE) }
            val transport = f.newTransport(exchanged = false)
            assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, f.failure { transport.syncWorkspaceLegacy() })
            assertEquals(listOf("syt-sso"), f.logouts.toList())
            assertTrue(f.requests.none { "/sync" in it })
        }
    }

    /**
     * With the real exchange client, each issued session the exchange cannot hand over (the realm session ended in
     * flight, a `200` outside the contract, the fence closed as it arrived) is logged out only once the account's
     * lock is released: while that `/logout` is held, a sibling transport of the account takes the lock at once.
     */
    @Test fun theExchangeClientsLogoutsRunWithTheAccountLockReleased() {
        val endpoint = checkNotNull(MatrixSessionExchangeEndpoint.validate("https://$tenantServer/_kodera/matrix/session", tenantServer))
        val valid = """{"user_id":"@$subject:$tenantServer","device_id":"$device","access_token":"syt-issued","refresh_token":"syr-issued","expires_in_ms":300000}"""
        for (path in listOf("ended", "invalid", "fenced")) Fixture().use { f ->
            val exchangeFence = SessionFence()
            val issuedLogouts = CopyOnWriteArrayList<String>()
            val siblingAcquired = CopyOnWriteArrayList<Boolean>()
            val lock = f.accounts.account(tenantServer).lock
            val client = MatrixSessionExchangeClient(MatrixHttpStub { request ->
                if (request.url.endsWith("/_matrix/client/v3/logout")) {
                    issuedLogouts += request.authorizationHeader.orEmpty()
                    // `/logout` is held until a sibling transport has tried the account's lock.
                    val held = java.util.concurrent.CountDownLatch(1)
                    siblingAcquired += async {
                        try { lock.tryLock(2, java.util.concurrent.TimeUnit.SECONDS).also { if (it) lock.unlock() } }
                        finally { held.countDown() }
                    }.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    held.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    MatrixHttpReply(200, "{}".toByteArray())
                } else {
                    if (path == "fenced") exchangeFence.invalidate()
                    MatrixHttpReply(200, (if (path == "invalid") valid.replace(device, "not-a-device") else valid).toByteArray())
                }
            }, { 1_000_000L }, { _, _ -> }, { 0.0 })
            f.realExchange = { onAccessEnded, owed ->
                client.exchange(endpoint, tenantServer, "@$subject:$tenantServer", "AAAAAAAAAAAAAAAAAAAAAA", { "idt" },
                    exchangeFence, waitOutside = true, sessionActive = { path != "ended" }, onAccessEnded = onAccessEnded,
                    owedLogouts = owed)
            }
            runCatching { f.transport.syncWorkspace() }
            assertEquals(path, listOf("Bearer syt-issued"), issuedLogouts.toList())
            assertEquals("$path: the sibling took the account's lock while /logout was held", listOf(true), siblingAcquired.toList())
            assertFalse(lock.isLocked)
        }
    }

    // ---- Round 11 ----

    /** Waits until [thread] is parked (on a latch or a timed wait), stays there [settle] ms, and is parked again. */
    private fun awaitParked(thread: java.util.concurrent.atomic.AtomicReference<Thread>, settle: Long = 100) {
        val deadline = System.nanoTime() + 10_000_000_000L
        fun parked() = thread.get()?.state.let { it == Thread.State.TIMED_WAITING || it == Thread.State.WAITING }
        while (System.nanoTime() < deadline && !parked()) Thread.sleep(5)
        Thread.sleep(settle)
        // A timed wait wakes briefly every few milliseconds: it is parked again right after. One sample decides.
        var observed = false
        while (System.nanoTime() < deadline) {
            if (parked()) { observed = true; break }
            Thread.sleep(1)
        }
        assertTrue("the waiter parked", observed)
    }

    /**
     * `/refresh` answers a rotation and the fence closes once that answer was taken in, before its body is read
     * (where the second fence check used to run): the body is still read once, the call is
     * [MatrixClientError.SIGNED_OUT], and the issued access token is handed over to be logged out. A body that
     * cannot be read on a closed fence is [MatrixClientError.SIGNED_OUT] as well, never a protocol violation.
     */
    @Test fun aRotationWhoseFenceClosesAfterItsAnswerIsStillReadAndLoggedOut() {
        for (body in listOf("""{"access_token":"syt-rot","refresh_token":"syr-rot"}""", "not json")) {
            val requester = CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens())
            val fence = SessionFence()
            val logouts = CopyOnWriteArrayList<String>()
            val client = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, fence, MatrixHttpStub { request ->
                if (request.url.endsWith("/logout")) { logouts += request.authorizationHeader.orEmpty(); MatrixHttpReply(200) }
                else MatrixHttpReply(200, body.toByteArray())
            })
            try {
                // Closed by a racing thread once the answer has been taken in, so no check runs before the read.
                val discarded = CopyOnWriteArrayList<String>()
                val error = assertThrows(MatrixClientException::class.java) {
                    client.refreshSession("https://$orgServer", "syr-old", discardRotation = { discarded += it }) {
                        Thread { fence.invalidate() }.also { it.start(); it.join() }
                    }
                }.reason
                assertEquals(body, MatrixClientError.SIGNED_OUT, error)
                assertEquals(body, if (body.startsWith("{")) listOf("syt-rot") else emptyList<String>(), discarded.toList())
                // Without a caller holding locks, the refresh logs the rotation out itself.
                val unlocked = SessionFence()
                val direct = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, unlocked, MatrixHttpStub { request ->
                    if (request.url.endsWith("/logout")) { logouts += request.authorizationHeader.orEmpty(); MatrixHttpReply(200) }
                    else MatrixHttpReply(200, body.toByteArray())
                })
                assertEquals(body, MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) {
                    direct.refreshSession("https://$orgServer", "syr-old") { unlocked.invalidate() }
                }.reason)
                assertEquals(body, if (body.startsWith("{")) listOf("Bearer syt-rot") else emptyList<String>(), logouts.toList())
                direct.close()
            } finally { client.close(); requester.close() }
        }
        // Many closes racing the read: whatever the timing, a rotation is either returned or handed over, never lost.
        repeat(200) { round ->
            val requester = CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens())
            val fence = SessionFence()
            val client = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, fence, MatrixHttpStub {
                MatrixHttpReply(200, """{"access_token":"syt-rot","refresh_token":"syr-rot"}""".toByteArray())
            })
            try {
                val discarded = CopyOnWriteArrayList<String>()
                val started = java.util.concurrent.CountDownLatch(1)
                val outcome = runCatching {
                    client.refreshSession("https://$orgServer", "syr-old", discardRotation = { discarded += it }) {
                        Thread { started.countDown(); fence.invalidate() }.start()
                        started.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                outcome.fold(
                    { assertEquals("round $round", "syt-rot", it.first); assertTrue(discarded.isEmpty()) },
                    { failure ->
                        assertEquals("round $round", MatrixClientError.SIGNED_OUT, (failure as MatrixClientException).reason)
                        assertEquals("round $round: the rotation is handed over", listOf("syt-rot"), discarded.toList())
                    },
                )
            } finally { client.close(); requester.close() }
        }
    }

    /**
     * Switched off, the owner of a row's `/refresh` has been answered (its refresh token is spent, here and for
     * every sibling sharing the record) and is paused in the strip or the save of its rotation when a sibling gets
     * `401` for the same session: the sibling joins that flight, never signs in again, and adopts the rotation.
     */
    @Test fun aSiblingArrivingAfterTheSpendJoinsTheFlightAndAdoptsItsRotation() {
        for (pauseIn in listOf("strip", "save")) for (shared in listOf(true, false)) Fixture().use { f ->
            val label = "$pauseIn/shared=$shared"
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val pause = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS); Unit }
            f.legacySave = { bytes ->
                val row = PersistedMatrixSession.decodeVaultBytes(bytes)
                if (pauseIn == "save" && row.accessToken == "syt-rot") pause()
                f.legacySaved += bytes; f.legacyStored = row; true
            }
            val spent = if (shared) MatrixSpentRefreshTokens() else null
            val strip = realmStrip(f) { if (pauseIn == "strip") pause() }
            val first = f.newTransport(exchanged = false, strip = strip, spent = spent)
            val second = f.newTransport(exchanged = false, strip = strip, spent = spent)
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val one = async { first.syncWorkspaceLegacy() }
            val waiter = java.util.concurrent.atomic.AtomicReference<Thread>()
            val two: java.util.concurrent.Future<String>
            try {
                assertTrue(label, entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                if (shared) assertTrue("$label: already spent", spent!!.isSpent("syt-old"))
                two = async { waiter.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
                awaitParked(waiter)
            } finally {
                release.countDown()
            }
            assertEquals(label, "s-syt-rot", outcomeOf(one))
            assertEquals(label, "s-syt-rot", outcomeOf(two))
            assertEquals("$label: one /refresh", 1, f.refreshBodies.size)
            assertTrue("$label: no sign-in", f.ssoRequests.isEmpty())
            assertEquals("syt-rot", f.legacyStored?.accessToken)
        }
    }

    /**
     * Switched off, a sibling holds the old session (and its refresh token) when the owner's `/refresh` completes:
     * the rotation is saved and the flight is gone before the sibling's `401` is handled. The sibling adopts the
     * saved rotation from the row; it never opens a second flight, sends the spent token again, or signs in.
     */
    @Test fun aSiblingLateForAnEndedFlightAdoptsTheSavedRotation() {
        for (shared in listOf(true, false)) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val spent = if (shared) MatrixSpentRefreshTokens() else null
            val first = f.newTransport(exchanged = false, strip = realmStrip(f), spent = spent)
            val second = f.newTransport(exchanged = false, strip = realmStrip(f), spent = spent)
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val late = java.util.concurrent.atomic.AtomicReference<Thread>()
            val held = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            f.onSync = { bearer ->
                if (Thread.currentThread() === late.get() && bearer == "syt-old") {
                    held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            val two = async { late.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
            try {
                assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("s-syt-rot", first.syncWorkspaceLegacy())
                assertEquals("syt-rot", f.legacyStored?.accessToken)
            } finally {
                release.countDown()
            }
            assertEquals("shared=$shared", "s-syt-rot", outcomeOf(two))
            assertEquals("shared=$shared: one /refresh", 1, f.refreshBodies.size)
            assertTrue("shared=$shared: no sign-in", f.ssoRequests.isEmpty())
        }
    }

    /**
     * Switched off, a sibling parked on the owner's `/refresh` has its own fence closed (the channel's or the sync
     * cycle's); the owner then saves its rotation and ends the flight before the waiter's next timed check. The
     * waiter reports [MatrixClientError.SIGNED_OUT]: it adopts nothing, announces no session and sends no `/sync`.
     */
    @Test fun aWaiterWhoseFenceClosedAdoptsNothingWhenTheFlightEnds() {
        for (closes in listOf("channel", "sync")) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val established = CopyOnWriteArrayList<String>()
            val channel = SessionFence()
            val syncFence = SessionFence()
            val first = f.newTransport(exchanged = false, strip = realmStrip(f))
            val second = f.newTransport(channel, exchanged = false, strip = realmStrip(f), established = { established += it.accessToken })
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            established.clear()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            f.onRefresh = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val one = async { first.syncWorkspaceLegacy() }
            val waiter = java.util.concurrent.atomic.AtomicReference<Thread>()
            val two: java.util.concurrent.Future<String>
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                two = async { waiter.set(Thread.currentThread()); second.syncRoom("!room:$orgServer", null, syncFence).nextBatch }
                awaitParked(waiter)
                if (closes == "channel") channel.invalidate() else syncFence.invalidate()
            } finally {
                release.countDown()
            }
            assertEquals(closes, "s-syt-rot", outcomeOf(one))
            assertEquals(closes, MatrixClientError.SIGNED_OUT, outcomeOf(two))
            assertTrue("$closes: no session announced", established.isEmpty())
            assertEquals("$closes: only the owner synced with the rotation", 1,
                f.requests.count { it.endsWith("/sync Bearer syt-rot") })
            assertEquals(1, f.refreshBodies.size)
        }
    }

    // ---- Round 12 ----

    /**
     * Switched off, with no shared spend record: a sibling rotated the row from `syt-old/syr-old` to `syt-rot/syr-rot`
     * and its flight ended, while this transport (which still holds `syt-old`) had already refused `syt-rot`. The row
     * no longer holds the held session, so `syr-old` is never sent again; with no usable replacement, it signs in.
     */
    @Test fun aLateTransportNeverResendsARotatedTokenWhenItRefusedTheRowsReplacement() {
        Fixture().use { f ->
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val late = f.newTransport(exchanged = false, strip = realmStrip(f))
            // The late transport once held `syt-rot` and refused it: its `/refresh` answer was unusable.
            f.legacyStored = session("syt-rot", refresh = "syr-b", server = orgServer)
            assertEquals("s-syt-rot", late.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-rot")
            f.refreshReply = unusableRotation
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, f.failure { late.syncWorkspaceLegacy() })
            // It then holds `syt-old/syr-old` from the row.
            f.refusedTokens = emptySet()
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            assertEquals("s-syt-old", late.syncWorkspaceLegacy())
            // A sibling rotates `syt-old/syr-old` to `syt-rot/syr-rot`; its flight is over before the late `401`.
            val sibling = f.newTransport(exchanged = false, strip = realmStrip(f))
            assertEquals("s-syt-old", sibling.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            assertEquals("s-syt-rot", sibling.syncWorkspaceLegacy())
            assertEquals("syt-rot", f.legacyStored?.accessToken)
            val refreshesBefore = f.refreshBodies.toList()
            assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, f.failure { late.syncWorkspaceLegacy() })
            assertEquals("no /refresh is sent for syr-old again", refreshesBefore, f.refreshBodies.toList())
            assertEquals(1, f.refreshBodies.count { "syr-old" in it })
            assertEquals("the late transport signs in again", 1, f.ssoRequests.size)
        }
    }

    /**
     * Switched off, the member leaves (the channel's fence closes) while a sibling's rotation is being adopted, on the
     * waiter path and on the saved-row path. The adoption is atomic with the fence: the close waits until the session
     * announcement completed, so whatever was announced is in place before the sign-out ends; nothing is sent after.
     */
    @Test fun aFenceClosedDuringAnAdoptionWaitsForItsAnnouncement() {
        for (path in listOf("waiter", "row")) Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val channel = SessionFence()
            val announced = java.util.concurrent.atomic.AtomicBoolean(false)
            val announcedBeforeCloseReturned = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val closer = java.util.concurrent.atomic.AtomicReference<Thread>()
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val first = f.newTransport(exchanged = false, strip = realmStrip(f))
            val second = f.newTransport(channel, exchanged = false, strip = realmStrip(f), established = { established ->
                if (established.accessToken == "syt-rot") {
                    calls.incrementAndGet()
                    // The member leaves while the session is being announced.
                    closer.set(Thread { channel.invalidate(); announcedBeforeCloseReturned.set(announced.get()) }.also { it.start() })
                    Thread.sleep(150)
                    announced.set(true)
                }
            })
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            val two: java.util.concurrent.Future<String>
            if (path == "waiter") {
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                f.onRefresh = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                val one = async { first.syncWorkspaceLegacy() }
                val waiter = java.util.concurrent.atomic.AtomicReference<Thread>()
                try {
                    assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    two = async { waiter.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
                    awaitParked(waiter)
                } finally {
                    release.countDown()
                }
                assertEquals(path, "s-syt-rot", outcomeOf(one))
            } else {
                val late = java.util.concurrent.atomic.AtomicReference<Thread>()
                val held = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                f.onSync = { bearer ->
                    if (Thread.currentThread() === late.get() && bearer == "syt-old") {
                        held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                two = async { late.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
                try {
                    assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(path, "s-syt-rot", first.syncWorkspaceLegacy())
                } finally {
                    release.countDown()
                }
            }
            assertEquals(path, MatrixClientError.SIGNED_OUT, outcomeOf(two))
            closer.get()!!.join(10_000)
            assertEquals("$path: announced once", 1, calls.get())
            assertEquals("$path: the close returned only once the announcement completed", true, announcedBeforeCloseReturned.get())
            assertEquals("$path: only the owner synced with the rotation", 1, f.requests.count { it.endsWith("/sync Bearer syt-rot") })
            assertEquals(1, f.refreshBodies.size)
        }
    }

    /**
     * Switched off, the channel's fence closes before the late transport adopts the saved rotation (as it reads the
     * row): the adoption refuses with [MatrixClientError.SIGNED_OUT], announces nothing, and sends nothing more.
     */
    @Test fun aFenceClosedBeforeTheAdoptionAnnouncesNothing() {
        Fixture().use { f ->
            f.legacyStored = session("syt-old", refresh = "syr-old", server = orgServer)
            f.legacySave = { bytes -> f.legacySaved += bytes; f.legacyStored = PersistedMatrixSession.decodeVaultBytes(bytes); true }
            val channel = SessionFence()
            val established = CopyOnWriteArrayList<String>()
            val first = f.newTransport(exchanged = false, strip = realmStrip(f))
            val second = f.newTransport(channel, exchanged = false, strip = realmStrip(f), established = { established += it.accessToken })
            assertEquals("s-syt-old", first.syncWorkspaceLegacy())
            assertEquals("s-syt-old", second.syncWorkspaceLegacy())
            established.clear()
            f.refusedTokens = setOf("syt-old")
            f.refreshReply = rotated
            assertEquals("s-syt-rot", first.syncWorkspaceLegacy())
            val late = java.util.concurrent.atomic.AtomicReference<Thread>()
            val load = f.legacyLoad
            f.legacyLoad = { if (Thread.currentThread() === late.get()) channel.invalidate(); load() }
            val two = async { late.set(Thread.currentThread()); second.syncWorkspaceLegacy() }
            assertEquals(MatrixClientError.SIGNED_OUT, outcomeOf(two))
            assertTrue("nothing announced", established.isEmpty())
            assertEquals(1, f.requests.count { it.endsWith("/sync Bearer syt-rot") })
            assertEquals(1, f.refreshBodies.size)
        }
    }

    /**
     * `/refresh` answers `200` and the fence closes while its body is still being read (the read is paused mid-body
     * until the close returned, then the rest arrives): the call is [MatrixClientError.SIGNED_OUT] and the issued
     * access token is handed over to be logged out, never returned as a usable rotation.
     */
    @Test fun aFenceClosedMidBodyHandsTheRotationOverDeterministically() {
        val requester = CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens())
        val fence = SessionFence()
        val midBody = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val chunks = listOf("""{"access_token":"syt-rot",""", """"refresh_token":"syr-rot"}""").map { it.toByteArray() }
        val body = object : java.io.InputStream() {
            private var next = 0
            private var current = java.io.ByteArrayInputStream(ByteArray(0))
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (current.available() == 0) {
                    if (next == chunks.size) return -1
                    if (next == 1) { midBody.countDown(); check(resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
                    current = java.io.ByteArrayInputStream(chunks[next++])
                }
                return current.read(b, off, len)
            }
        }
        val interceptor = okhttp3.Interceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(object : okhttp3.ResponseBody() {
                    private val source = body.source().buffer()
                    override fun contentType(): okhttp3.MediaType? = null
                    override fun contentLength(): Long = -1L
                    override fun source(): okio.BufferedSource = source
                }).build()
        }
        val client = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor, fence)
        try {
            val discarded = CopyOnWriteArrayList<String>()
            val closer = Thread {
                check(midBody.await(10, java.util.concurrent.TimeUnit.SECONDS))
                fence.invalidate()
                resume.countDown()
            }.also { it.start() }
            val error = assertThrows(MatrixClientException::class.java) {
                client.refreshSession("https://$orgServer", "syr-old", discardRotation = { discarded += it })
            }.reason
            closer.join(10_000)
            assertEquals(MatrixClientError.SIGNED_OUT, error)
            assertEquals(listOf("syt-rot"), discarded.toList())
        } finally { client.close(); requester.close() }
    }
}
