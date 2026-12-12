package io.kodera.android.client

import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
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
        val mode get() = MatrixExchangeMode(resolve = { if (tenantReadable) binding else null },
            fallbackAvailable = { fallbackAvailable },
            accountFor = { server -> accounts.account(server) {
                if (store == null || scope == null) MatrixExchangeAccount()
                else MatrixExchangeAccount(MatrixExchangeAccountRecord(
                    read = { store.readAccount(scope, server) },
                    write = { state -> store.writeAccount(scope, server, state) },
                    remove = { recordRemovals++; remove() },
                ))
            } },
            rememberTenant = { slug -> accounts.rememberTenant(orgId, slug); if (store != null && scope != null) store.writeTenant(scope, orgId, slug) },
            rememberedTenant = { accounts.tenant(orgId) ?: scope?.let { store?.readTenant(it, orgId) } })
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
                "/_matrix/client/v3/login" -> MatrixHttpReply(200, ("""{"user_id":"${ssoSession.userId}","device_id":"$device",""" +
                    """"access_token":"${ssoSession.accessToken}","refresh_token":"syr-sso"}""").toByteArray())
                "/_matrix/client/v3/logout" -> { logouts += bearer.orEmpty(); MatrixHttpReply(200) }
                "/.well-known/matrix/client" -> { onDiscover(); MatrixHttpReply(404) }
                else -> MatrixHttpReply(404)
            }
        }
        val binding get() = MatrixExchangeBinding(
            serverSlug = "atelier",
            exchange = if (!advertised) null else { reason ->
                reasons += reason
                onExchange()
                synchronized(outcomes) { outcomes.removeAt(0) }
            },
            loadVault = { load() },
            saveVault = { save(it) },
            endAccess = { ended++; remove() },
            logout = { logouts += it.accessToken },
            pause = { pause(it) },
        )
        private val built = CopyOnWriteArrayList<AutoCloseable>()

        /** Another transport of the same member in the same process: its own Matrix client, the shared state. */
        fun newTransport(fence: SessionFence = SessionFence()): MatrixChannelConversationTransport {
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
                    MatrixSsoTokenGrant(grant, "kodera://matrix")
                },
                loadVault = { _, _ -> legacyStored?.encodeVaultBytes() },
                saveVault = { _, _, bytes -> legacySaved += bytes; true },
                exchange = mode,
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
}
