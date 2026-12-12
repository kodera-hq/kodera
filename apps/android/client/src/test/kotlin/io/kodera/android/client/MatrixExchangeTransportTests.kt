package io.kodera.android.client

import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val reasons = CopyOnWriteArrayList<MatrixExchangeReason>()
        val ssoRequests = CopyOnWriteArrayList<MatrixSsoRedirectRequest>()
        val saved = CopyOnWriteArrayList<PersistedMatrixSession>()
        val legacySaved = CopyOnWriteArrayList<ByteArray>()
        val logouts = CopyOnWriteArrayList<String>()
        var ended = 0
        var stored: PersistedMatrixSession? = null
        var save: (ByteArray) -> Boolean = { bytes -> saved += PersistedMatrixSession.decodeVaultBytes(bytes); stored = saved.last(); true }
        var refusedTokens = setOf<String>()
        var onExchange: () -> Unit = {}
        val fence = SessionFence()
        private val requester = CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens())
        private val room = MatrixRoomClient(requester, LoopbackPolicy.REFUSE, fence, MatrixHttpStub { request ->
            val uri = java.net.URI(request.url)
            requests += "${uri.host}${uri.path} ${request.authorizationHeader.orEmpty()}"
            val bearer = request.authorizationHeader?.removePrefix("Bearer ")
            when (uri.path) {
                "/_matrix/client/v3/sync" ->
                    if (bearer in refusedTokens) MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                    else MatrixHttpReply(200, """{"next_batch":"s-$bearer"}""".toByteArray())
                "/_matrix/client/v3/refresh" -> MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                "/.well-known/matrix/client" -> MatrixHttpReply(404)
                else -> MatrixHttpReply(404)
            }
        })
        private val binding get() = MatrixExchangeBinding(
            serverSlug = "atelier",
            exchange = if (!advertised) null else { reason ->
                reasons += reason
                onExchange()
                outcomes.removeAt(0)
            },
            loadVault = { stored?.encodeVaultBytes() },
            saveVault = { save(it) },
            endAccess = { ended++; stored = null },
            logout = { logouts += it.accessToken },
            lock = Any(),
        )
        val transport = MatrixChannelConversationTransport(
            roomClient = room,
            organisationId = orgId,
            organisationSlug = "acme-sa",
            matrixDomain = "kodera.test",
            vaultDeviceId = "device-1",
            initialExpectedSubject = subject,
            expectedSubjectProvider = { subject },
            ssoAuthorizer = { request ->
                ssoRequests += request
                throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE)
            },
            loadVault = { _, _ -> null },
            saveVault = { _, _, bytes -> legacySaved += bytes; true },
            exchange = MatrixExchangeMode(resolve = { if (tenantReadable) binding else null }, fallbackAvailable = { fallbackAvailable }),
        )

        fun failure(block: () -> Unit): MatrixClientError = assertThrows(MatrixClientException::class.java) { block() }.reason

        override fun close() { transport.close(); requester.close() }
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
            assertTrue("the refused session is never sent again", f.requests.none { "syt-1" in it })
            assertEquals(listOf(MatrixExchangeReason.NO_SESSION, MatrixExchangeReason.REFRESH_REFUSED, MatrixExchangeReason.NO_SESSION), f.reasons.toList())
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
}
