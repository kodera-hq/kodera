package io.kodera.android.client

import org.junit.Assert.*
import org.junit.Test

class CoreProximityClientTests {
    private val workspace = "11111111-1111-4111-8111-111111111111"
    private val valid = """{"workspace_id":"$workspace","event_scope":"default","epoch_mac_key":"${"ab".repeat(32)}","epoch":2000,"epoch_expires_at":1800900,"epoch_rotation_seconds":900}"""

    @Test fun bootstrapUsesBoundedPostAndOneRefreshWithSameBody() {
        val tokens = FakeTokens()
        WireFixture(reply = { request ->
            WireReply(if (request.headers["authorization"] == "Bearer synthetic-access-1") 401 else 200,
                valid.toByteArray(), listOf("Content-Type" to "application/json"))
        }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val material = CoreProximityClient(requester) { 1_800_000L }.bootstrap(workspace)
                assertNotNull(material)
                assertEquals(workspace, material!!.workspaceId)
                assertArrayEquals(ByteArray(32) { 0xab.toByte() }, material.epochMacKey)
                assertEquals(1_800_900L, material.epochExpiresAtUnixSeconds)
                assertEquals(listOf("POST", "POST"), wire.requests.map { it.method })
                assertEquals(listOf("/api/v1/proximity/bootstrap", "/api/v1/proximity/bootstrap"), wire.requests.map { it.target })
                assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
                assertEquals(1, tokens.forcedRefreshes.get())
                assertEquals("ProximityBootstrap(<redacted>)", material.toString())
            }
        }
    }

    @Test fun bootstrapRefusesCrossWorkspaceWeakKeysUnknownFieldsAndWrongEpochTypes() {
        val changes = listOf(
            valid.replace(workspace, "22222222-2222-4222-8222-222222222222"),
            valid.replace("default", "other"), valid.replace("ab".repeat(32), "00".repeat(32)),
            valid.replace("ab".repeat(32), "AB".repeat(32)), valid.replace("ab".repeat(32), "ab"),
            valid.replace(":900", ":901"), valid.replace(":2000", ":true"), valid.replace(":2000", ":-1"),
            valid.replace(":2000", ":1.5"), valid.replace("}", ",\"extra\":true}"),
            valid.replace("}", ",\"epoch\":2001}"),
            valid.replace(":2000", ":2001"), valid.replace(":2000", ":1999"),
            valid.replace(":1800900", ":1800901"), valid.replace(":1800900", ":1800000"),
            valid.replace("epoch_mac_key", "workspace_beacon_key"),
        )
        changes.forEach { changed ->
            assertThrows(DiscoveryDecodingException::class.java) { CoreProximityClient.decode(changed.toByteArray(), workspace, 1_800_000L) }
        }
    }

    @Test fun oversizePostIsRefusedBeforeAnyTokenOrNetworkCall() {
        val tokens = FakeTokens()
        WireFixture(reply = { WireReply(200) }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                assertEquals(CoreReply.Unsendable, requester.post("/api/v1/proximity/bootstrap", ByteArray(65_537)) { it.code })
                assertEquals(0, tokens.requested.get())
                assertTrue(wire.requests.isEmpty())
            }
        }
    }
    private val receipt = """{"workspace_id":"$workspace","event_scope":"default","handle":"prox-anonymous","status_note":"Ready","rolling_pseudonym":"0123456789abcdef","epoch":2000,"ttl_seconds":1800,"expires_at":1801800,"gps_persisted":false}"""
    private val peer = """{"handle":"prox-peer","status_note":"Hello","rolling_pseudonym":"abcdef0123456789","transport":"ble","distance_band":"near","expires_in_seconds":300,"expires_at":1800300}"""
    private val resolved = """{"workspace_id":"$workspace","event_scope":"default","peers":[$peer]}"""
    private val nearby = resolved.dropLast(1) + ""","self":{"handle":"prox-self","status_note":"","expires_in_seconds":1800,"expires_at":1801800}}"""

    @Test fun brokerEndpointsUseExactScopeAndOmitAbsentHandle() {
        WireFixture(reply = { request ->
            when {
                request.target.endsWith("checkin") -> WireReply(201, receipt.toByteArray())
                request.target.endsWith("resolve") -> WireReply(200, resolved.toByteArray())
                request.target.contains("nearby?") -> WireReply(200, nearby.toByteArray())
                else -> WireReply(200)
            }
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreProximityClient(requester)
                assertEquals("prox-anonymous", client.checkIn(workspace, "ab".repeat(32), 1800, "Ready").handle)
                val body = StrictJson.parse(wire.requests.first().body).objectValue()
                assertFalse(body.containsKey("handle"))
                assertEquals("default", body.getValue("event_scope").stringValue())
                assertEquals("prox-peer", client.resolve(workspace, listOf(ObservedProximityToken("cd".repeat(32), "near", "ble"))).single().handle)
                assertEquals("near", client.nearby(workspace).single().distanceBand)
                assertEquals("/api/v1/proximity/nearby?workspace_id=$workspace&event_scope=default", wire.requests.last().target)
                client.departPresence(workspace)
                assertEquals("POST", wire.requests.last().method)
                assertEquals(4, wire.requests.size)
            }
        }
    }

    @Test fun invalidInputIsRejectedBeforeTokensAndNetwork() {
        val tokens = FakeTokens()
        WireFixture(reply = { WireReply(201, receipt.toByteArray()) }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreProximityClient(requester)
                for (note in listOf("a".repeat(81), "a\u0000", "a\u200d", "a\ud800", "a\ue000", "a\u0378")) {
                    assertThrows(ProximityInvalidException::class.java) { client.checkIn(workspace, "ab".repeat(32), 1800, note) }
                }
                assertThrows(ProximityInvalidException::class.java) { client.checkIn(workspace, "ab".repeat(32), -1, "") }
                assertThrows(ProximityInvalidException::class.java) { client.resolve(workspace, List(33) { ObservedProximityToken("ab".repeat(32), "near", "ble") }) }
                assertEquals(0, tokens.requested.get())
                assertTrue(wire.requests.isEmpty())
            }
        }
    }

    @Test fun malformedBrokerReceiptsCannotAuthorizeDeparture() {
        val changes = listOf(receipt.replace("1800,", "1799,"), receipt.replace("1801800", "-1"),
            receipt.replace("false", "true"), receipt.replace("Ready", "bad\\u200d"),
            receipt.replace("2000", "2.5"), receipt.replace("default", "other"),
            receipt.replace("false}", "false,\"extra\":0}"))
        changes.forEach { value -> assertThrows(ProximityReceiptMalformedException::class.java) {
            CoreProximityClient.decodeReceipt(value.toByteArray(), workspace, 1800)
        } }
        for (value in listOf(resolved.replace("300,", "-1,"), resolved.replace("near", "unknown"),
            resolved.replace("Hello", "bad\\ue000"), resolved.replace("1800300", "1.5"))) {
            assertThrows(ProximityInvalidException::class.java) { CoreProximityClient.decodePeers(value.toByteArray(), workspace, false) }
        }
        WireFixture(reply = { WireReply(201, receipt.toByteArray()) }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val preSendError = assertThrows(ProximityInvalidException::class.java) {
                    CoreProximityClient(requester).checkIn(workspace, "ab".repeat(32), -1, "")
                }
                assertFalse(preSendError is ProximityReceiptMalformedException)
                assertTrue(wire.requests.isEmpty())
            }
        }
        WireFixture(reply = { WireReply(201, receipt.replace("false", "true").toByteArray()) }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                assertThrows(ProximityReceiptMalformedException::class.java) {
                    CoreProximityClient(requester).checkIn(workspace, "ab".repeat(32), 1800, "Ready")
                }
            }
        }
    }

    @Test fun deniedBrokerAccessIsTypedAndDoesNotForceRefresh() {
        for (status in listOf(403, 503)) {
            val tokens = FakeTokens()
            WireFixture(reply = { WireReply(status) }).use { wire ->
                CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                    val client = CoreProximityClient(requester)
                    val expected = if (status == 403) ProximityRefusedException::class.java else ProximityUnavailableException::class.java
                    assertThrows(expected) { client.nearby(workspace) }
                    assertEquals(0, tokens.forcedRefreshes.get())
                }
            }
        }
    }

    @Test fun presenceDepartureReturnsWithinItsDeadlineWhenReplyIsWithheld() {
        val release = java.util.concurrent.CountDownLatch(1)
        WireFixture(reply = { WireReply(200, hold = release) }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                try {
                    val start = System.nanoTime()
                    CoreProximityClient(requester).departPresence(workspace)
                    val elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    assertTrue("departure exceeded its bounded wait: $elapsed", elapsed < 4000)
                    wire.awaitRequests()
                    assertEquals(1L, release.count)
                } finally { release.countDown() }
            }
        }
    }

}
