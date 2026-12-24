package io.kodera.android.client

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.*
import org.junit.Test

class CoreSafetyClientTests {
    private val organisation = "11111111-2222-4333-8444-555555555555"
    private val membership = "22222222-2222-4333-8444-555555555555"
    private val channel = "33333333-2222-4333-8444-555555555555"
    private val requestId = "44444444-2222-4333-8444-555555555555"
    private val key = "55555555-2222-4333-8444-555555555555"
    private val nil = "00000000-0000-0000-0000-000000000000"
    private fun deletion(status: String = "queued") =
        """{"id":"$requestId","scope":"account","kind":"deletion","status":"$status"}"""
    private fun report(reason: String = "spam", status: String = "open") = JsonObject().apply {
        addProperty("id", requestId); addProperty("membershipId", membership)
        addProperty("reason", reason); addProperty("status", status)
    }.toString()
    private fun reply(code: Int, body: String = if (code == 204) "" else "{}") = WireReply(code, body.toByteArray(), Fixtures.headers())
    private fun <T> withClient(tokens: FakeTokens = FakeTokens(), answer: (RecordedRequest) -> WireReply,
        test: (CoreSafetyClient, WireFixture, FakeTokens) -> T): T = WireFixture(reply = answer).use { wire ->
        CoreRequester("https://core.test", tokens, wire.route(), 2000).use { requester ->
            test(CoreSafetyClient(requester), wire, tokens)
        }
    }
    private fun CoreSafetyClient.sendReport(reason: String = "spam", eventId: String? = null) =
        reportAbuse(organisation, membership, reason, key, channel, eventId)

    @Test fun deletionUsesExactBodyHeaderAndPathForAcceptedAndReplay() {
        var code = 202
        withClient(answer = { reply(code, deletion()) }) { client, wire, _ ->
            assertEquals(SafetyOutcome.Accepted(AccountDeletionReceipt(requestId, AccountDeletionStatus.Queued)),
                client.requestAccountDeletion(idempotencyKey = key))
            code = 200
            assertTrue(client.requestAccountDeletion(idempotencyKey = key) is SafetyOutcome.Accepted)
            assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
            wire.requests.forEach {
                assertEquals("POST", it.method)
                assertEquals("/api/v1/me/privacy/deletions", it.target)
                assertEquals(key, it.headers["idempotency-key"])
                assertEquals("application/json", it.headers["content-type"])
            }
            assertEquals(JsonParser.parseString("""{"confirmation":"delete"}"""),
                JsonParser.parseString(wire.requests[0].body.toString(Charsets.UTF_8)))
            assertTrue(client.requestAccountDeletion("  Personal choice  ", channel) is SafetyOutcome.Accepted)
            assertEquals(channel, wire.requests.last().headers["idempotency-key"])
            assertEquals(JsonParser.parseString("""{"confirmation":"delete","reason":"Personal choice"}"""),
                JsonParser.parseString(wire.requests.last().body.toString(Charsets.UTF_8)))
        }
    }

    @Test fun reportsUseExactOptionalFieldsTrimmedValuesAndReceipt() {
        var code = 201
        val reason = "harassment: Details with a quote \" and newline\nMore"
        withClient(answer = { reply(code, report(reason)) }) { client, wire, _ ->
            val result = client.sendReport("  $reason  ", "  \$message:example.test  ") as SafetyOutcome.Accepted
            assertEquals(AbuseReportReceipt(requestId, membership, reason, AbuseReportStatus.Open), result.receipt)
            val request = wire.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/organisations/$organisation/workspace/reports", request.target)
            assertEquals(key, request.headers["idempotency-key"])
            val body = JsonParser.parseString(request.body.toString(Charsets.UTF_8)).asJsonObject
            assertEquals(setOf("membershipId", "channelId", "eventId", "reason"), body.keySet())
            assertEquals(membership, body["membershipId"].asString)
            assertEquals(channel, body["channelId"].asString)
            assertEquals("\$message:example.test", body["eventId"].asString)
            assertEquals(reason, body["reason"].asString)
            code = 200
            assertTrue(client.sendReport("  $reason  ", "  \$message:example.test  ") is SafetyOutcome.Accepted)
            assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
            assertEquals(key, wire.requests[1].headers["idempotency-key"])
            assertTrue(client.reportAbuse(organisation, membership, reason, channel) is SafetyOutcome.Accepted)
            assertEquals(setOf("membershipId", "reason"),
                JsonParser.parseString(wire.requests.last().body.toString(Charsets.UTF_8)).asJsonObject.keySet())
        }
    }

    @Test fun tokenRefreshAndAmbiguousRetryKeepBothBodyAndKey() {
        var count = 0
        withClient(answer = { when (++count) {
            1 -> reply(401)
            2 -> reply(503)
            else -> reply(200, deletion())
        } }) { client, wire, tokens ->
            assertEquals(SafetyOutcome.Refused(SafetyFailure.Unavailable), client.requestAccountDeletion("reason", key))
            assertTrue(client.requestAccountDeletion("reason", key) is SafetyOutcome.Accepted)
            assertEquals(1, tokens.forcedRefreshes.get())
            assertEquals(3, wire.requests.size)
            assertEquals(1, wire.requests.map { it.headers["idempotency-key"] }.distinct().size)
            assertEquals(key, wire.requests.first().headers["idempotency-key"])
            assertEquals(1, wire.requests.map { it.body.toList() }.distinct().size)
        }
    }

    @Test fun reportsKeepBodyAndKeyAcrossTokenRefreshAndReplay() {
        var count = 0
        withClient(answer = { if (++count == 1) reply(401) else reply(200, report()) }) { client, wire, tokens ->
            assertTrue(client.sendReport() is SafetyOutcome.Accepted)
            assertEquals(1, tokens.forcedRefreshes.get())
            assertEquals(2, wire.requests.size)
            assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
            wire.requests.forEach { assertEquals(key, it.headers["idempotency-key"]) }
        }
    }

    @Test fun httpRefusalsAreMappedForBothMutationsAndStatusRead() {
        var code = 400
        withClient(answer = { reply(code) }) { client, wire, tokens ->
            for ((status, failure) in listOf(400 to SafetyFailure.Rejected, 422 to SafetyFailure.Rejected,
                403 to SafetyFailure.Forbidden, 404 to SafetyFailure.NotFound, 409 to SafetyFailure.Conflict,
                429 to SafetyFailure.Unavailable, 500 to SafetyFailure.Unavailable, 503 to SafetyFailure.Unavailable,
                302 to SafetyFailure.ProtocolViolation, 204 to SafetyFailure.ProtocolViolation)) {
                code = status
                val expected = SafetyOutcome.Refused(failure)
                val before = wire.requests.size
                assertEquals("deletion $status", expected, client.requestAccountDeletion(idempotencyKey = key))
                assertEquals("report $status", expected, client.sendReport())
                assertEquals("status $status", expected, client.accountDeletionStatus(requestId))
                assertEquals(before + 3, wire.requests.size)
            }
            assertEquals(0, tokens.forcedRefreshes.get())
            assertEquals(0, tokens.signOuts.get())
        }
    }

    @Test fun unauthorizedRefreshesOnceThenEndsSessionForBothMutationsAndStatusRead() {
        withClient(answer = { reply(401) }) { client, wire, tokens ->
            assertEquals(SafetyOutcome.SignedOut, client.requestAccountDeletion(idempotencyKey = key))
            assertEquals(SafetyOutcome.SignedOut, client.sendReport())
            assertEquals(SafetyOutcome.SignedOut, client.accountDeletionStatus(requestId))
            assertEquals(6, wire.requests.size)
            assertEquals(3, tokens.forcedRefreshes.get())
            assertEquals(3, tokens.signOuts.get())
        }
        withClient(FakeTokens(refusesRefresh = true), { reply(401) }) { client, wire, _ ->
            assertEquals(SafetyOutcome.SignedOut, client.requestAccountDeletion(idempotencyKey = key))
            assertEquals(1, wire.requests.size)
        }
    }

    @Test fun identityOutageSendsNothingAndIsRetryable() {
        withClient(FakeTokens(unavailable = true), { error("No request expected") }) { client, wire, _ ->
            assertEquals(SafetyOutcome.Refused(SafetyFailure.IdentityUnavailable), client.sendReport())
            assertEquals(SafetyOutcome.Refused(SafetyFailure.IdentityUnavailable), client.requestAccountDeletion(idempotencyKey = key))
            assertTrue(wire.requests.isEmpty())
        }
    }

    @Test fun onlyTransientOrAmbiguousFailuresAreRetryable() {
        listOf(SafetyFailure.Unavailable, SafetyFailure.IdentityUnavailable, SafetyFailure.ProtocolViolation,
            SafetyFailure.Transport(TransportFailure.OTHER)).forEach { assertTrue(it.toString(), it.isRetryable) }
        listOf(SafetyFailure.Rejected, SafetyFailure.Forbidden, SafetyFailure.NotFound,
            SafetyFailure.Conflict).forEach { assertFalse(it.toString(), it.isRetryable) }
    }

    @Test fun invalidInputIsRejectedBeforeAskingForATokenOrOpeningASocket() {
        val tokens = FakeTokens()
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, tokens).use { requester ->
            val client = CoreSafetyClient(requester)
            val expected = SafetyOutcome.Refused(SafetyFailure.Rejected)
            for (id in listOf(nil, "bad", "$organisation/elsewhere", organisation.uppercase().replace("11111111", "AAAAAAAA"))) {
                assertEquals(expected, client.accountDeletionStatus(id))
                assertEquals(expected, client.requestAccountDeletion(idempotencyKey = id))
                assertEquals(expected, client.reportAbuse(id, membership, "reason", key))
                assertEquals(expected, client.reportAbuse(organisation, id, "reason", key))
                assertEquals(expected, client.reportAbuse(organisation, membership, "reason", key, id))
                assertEquals(expected, client.reportAbuse(organisation, membership, "reason", id))
            }
            for (reason in listOf("", "   ", "x".repeat(501), "\uD800")) {
                assertEquals(expected, client.requestAccountDeletion(reason, key))
                assertEquals(expected, client.sendReport(reason))
            }
            for (event in listOf("", "   ", "x".repeat(513), " " + "x".repeat(512), "a\nb", "a\tb", "a\u0000b", "a\u007fb", "a\u200bb", "a\u202eb", "a\uDB40\uDC01b", "\tmessage", "\uD800")) {
                assertEquals(expected, client.sendReport(eventId = event))
            }
            assertEquals(0, tokens.requested.get())
        }
    }

    @Test fun deletionStatusVerifiesRequestedIdAndEveryAdmittedLifecycle() {
        var body = deletion()
        withClient(answer = { reply(200, body) }) { client, wire, _ ->
            for ((raw, status) in listOf("queued" to AccountDeletionStatus.Queued, "running" to AccountDeletionStatus.Running,
                "retention_pending" to AccountDeletionStatus.RetentionPending, "completed" to AccountDeletionStatus.Completed,
                "failed" to AccountDeletionStatus.Failed)) {
                body = deletion(raw)
                assertEquals(SafetyOutcome.Accepted(AccountDeletionReceipt(requestId, status)), client.accountDeletionStatus(requestId))
            }
            wire.requests.forEach {
                assertEquals("GET", it.method)
                assertEquals("/api/v1/me/privacy/deletions/$requestId", it.target)
                assertTrue(it.body.isEmpty())
                assertNull(it.headers["idempotency-key"])
            }
            body = deletion().replace(requestId, channel)
            assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.accountDeletionStatus(requestId))
        }
    }

    @Test fun reasonsAllowLineBreaksAndTabsButRejectControlsAndDirectionalOverrides() {
        val reason = "First line\nSecond line\r\n\tDetails"
        withClient(answer = { request ->
            if (request.target.endsWith("/reports")) reply(201, report(reason)) else reply(202, deletion())
        }) { client, wire, _ ->
            assertTrue(client.requestAccountDeletion(reason, key) is SafetyOutcome.Accepted)
            assertTrue(client.sendReport(reason) is SafetyOutcome.Accepted)
            assertEquals(2, wire.requests.size)
        }
        val tokens = FakeTokens()
        withClient(tokens, { error("No request expected") }) { client, wire, _ ->
            for (control in listOf('\u0000', '\u0001', '\u001f', '\u007f', '\u0085', '\u009f',
                '\u202e', '\u2066', '\u2067', '\u2068', '\u2069')) {
                for (invalid in listOf("before${control}after", "${control}after", "before${control}")) {
                    assertEquals(SafetyOutcome.Refused(SafetyFailure.Rejected), client.requestAccountDeletion(invalid, key))
                    assertEquals(SafetyOutcome.Refused(SafetyFailure.Rejected), client.sendReport(invalid))
                }
            }
            assertTrue(wire.requests.isEmpty())
            assertEquals(0, tokens.requested.get())
        }
    }

    @Test fun strictDeletionDecoderRejectsWrongScopeKindStatusTypesAndDuplicateKeys() {
        var body = deletion()
        withClient(answer = { reply(202, body) }) { client, _, _ ->
            val invalid = listOf("{}", "[]", "not JSON", deletion("cancelled"), deletion("ready"),
                deletion().replace("account", "workspace"), deletion().replace("deletion", "export"),
                deletion().replace(requestId, nil), deletion().replace("\"$requestId\"", "1"),
                deletion().replace("\"queued\"", "null"), deletion().replaceFirst("{", "{\"status\":\"failed\","),
                deletion() + "{}", "{\"ignored\":\"" + "x".repeat(CoreRequester.BODY_LIMIT) + "\"}")
            for (invalidBody in invalid) {
                body = invalidBody
                assertEquals(invalidBody.take(80), SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.requestAccountDeletion(idempotencyKey = key))
            }
            for (field in listOf("id", "scope", "kind", "status")) {
                body = JsonParser.parseString(deletion()).asJsonObject.apply { remove(field) }.toString()
                assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.requestAccountDeletion(idempotencyKey = key))
            }
        }
    }

    @Test fun reportDecoderRejectsUnboundReceiptAndMalformedResponses() {
        var body = report()
        withClient(answer = { reply(201, body) }) { client, _, _ ->
            for (invalidBody in listOf("{}", "[]", report(status = "unknown"), report(reason = "other"),
                report().replace(membership, channel), report().replace(requestId, nil), report().replace(membership, nil),
                report().replaceFirst("{", "{\"status\":\"dismissed\","), report() + "{}")) {
                body = invalidBody
                assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.sendReport())
            }
            for (field in listOf("id", "membershipId", "reason", "status")) {
                body = JsonParser.parseString(report()).asJsonObject.apply { remove(field) }.toString()
                assertEquals(SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.sendReport())
            }
            for ((raw, expected) in listOf("open" to AbuseReportStatus.Open, "resolved" to AbuseReportStatus.Resolved,
                "dismissed" to AbuseReportStatus.Dismissed)) {
                body = report(status = raw)
                assertEquals(expected, (client.sendReport() as SafetyOutcome.Accepted).receipt.status)
            }
        }
    }

    @Test fun ambiguousTransportFailureKeepsTheAttemptRetryable() {
        var count = 0
        withClient(answer = { if (++count == 1) WireReply(drop = true) else reply(200, deletion()) }) { client, wire, tokens ->
            val failed = client.requestAccountDeletion("reason", key) as SafetyOutcome.Refused
            assertTrue(failed.error is SafetyFailure.Transport)
            assertTrue(failed.error.isRetryable)
            assertTrue(client.requestAccountDeletion("reason", key) is SafetyOutcome.Accepted)
            assertEquals(2, wire.requests.size)
            assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
            wire.requests.forEach { assertEquals(key, it.headers["idempotency-key"]) }
            assertEquals(0, tokens.signOuts.get())
        }
    }

    @Test fun unicodeLimitsCountCharactersRatherThanUtf16Units() {
        val reason = "\uD83C\uDF31".repeat(500)
        withClient(answer = { reply(201, report(reason)) }) { client, _, _ ->
            assertTrue(client.sendReport(reason, "e".repeat(512)) is SafetyOutcome.Accepted)
        }
    }

    private fun resolveResponse(channelId: String = channel, members: Map<String, String>): String = JsonObject().apply {
        addProperty("channelId", channelId)
        add("members", JsonObject().apply { members.forEach { (sender, id) -> addProperty(sender, id) } })
    }.toString()

    @Test fun resolveReportSendersSendsExactBodyWithoutIdempotencyKeyAndDeduplicatesInOrder() {
        val alice = "@alice:tenant.kodera.io"
        val bob = "@bob:tenant.kodera.io"
        val carol = "@carol:tenant.kodera.io:8448"
        val bobMembership = "66666666-2222-4333-8444-555555555555"
        withClient(answer = {
            reply(200, resolveResponse(members = mapOf(alice to membership, bob to bobMembership)))
        }) { client, wire, _ ->
            val outcome = client.resolveReportSenders(organisation, channel, listOf(alice, bob, alice, carol, bob))
            assertEquals(SafetyOutcome.Accepted(mapOf(alice to membership, bob to bobMembership)), outcome)
            val request = wire.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/organisations/$organisation/workspace/reports/resolve-senders", request.target)
            assertNull(request.headers["idempotency-key"])
            assertEquals("application/json", request.headers["content-type"])
            val body = JsonParser.parseString(request.body.toString(Charsets.UTF_8)).asJsonObject
            assertEquals(setOf("channelId", "matrixUserIds"), body.keySet())
            assertEquals(channel, body["channelId"].asString)
            assertEquals(listOf(alice, bob, carol), body["matrixUserIds"].asJsonArray.map { it.asString })
        }
    }

    @Test fun resolveReportSendersAcceptsEmptyMembersAndExactBatchLimit() {
        val fifty = (1..CoreSafetyClient.MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE).map { "@u$it:tenant.kodera.io" }
        var members = emptyMap<String, String>()
        withClient(answer = { reply(200, resolveResponse(members = members)) }) { client, wire, _ ->
            assertEquals(
                SafetyOutcome.Accepted(emptyMap<String, String>()),
                client.resolveReportSenders(organisation, channel, listOf("@ghost:tenant.kodera.io")),
            )
            members = mapOf(fifty.first() to membership, fifty.last() to requestId)
            val outcome = client.resolveReportSenders(organisation, channel, fifty + fifty.take(5))
            assertEquals(SafetyOutcome.Accepted(members), outcome)
            val sentIds = JsonParser.parseString(wire.requests.last().body.toString(Charsets.UTF_8))
                .asJsonObject["matrixUserIds"].asJsonArray.map { it.asString }
            assertEquals(fifty, sentIds)
            assertNull(wire.requests.last().headers["idempotency-key"])
        }
    }

    @Test fun isValidMatrixUserIdEnforcesLengthStructureAndPrintableAscii() {
        assertTrue(CoreSafetyClient.isValidMatrixUserId("@a:b"))
        assertTrue(CoreSafetyClient.isValidMatrixUserId("@alice:tenant.kodera.io:8448"))
        assertTrue(CoreSafetyClient.isValidMatrixUserId("@a:" + "b".repeat(252)))
        assertFalse(CoreSafetyClient.isValidMatrixUserId("@a:" + "b".repeat(253)))
        for (invalid in listOf(
            "", "@", "@a", "@a:", "@:b", "a:b", "a@b:c", "@a b:c", "@a\tb:c", "@a\nb:c",
            "@a\u0000:b", "@a\u001f:b", "@a\u007f:b", "@a\u0080:b", "@\u00e9:b", "@a:\uD83C\uDF31", "@a:\uD800",
        )) {
            assertFalse(invalid, CoreSafetyClient.isValidMatrixUserId(invalid))
        }
    }

    @Test fun resolveReportSendersRejectsInvalidInputsBeforeTokensOrNetwork() {
        val tokens = FakeTokens()
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, tokens).use { requester ->
            val client = CoreSafetyClient(requester)
            val expected = SafetyOutcome.Refused(SafetyFailure.Rejected)
            val valid = listOf("@alice:tenant.kodera.io")
            for (badId in listOf(nil, "bad", "$organisation/extra", organisation.uppercase().replace("11111111", "AAAAAAAA"))) {
                assertEquals(expected, client.resolveReportSenders(badId, channel, valid))
                assertEquals(expected, client.resolveReportSenders(organisation, badId, valid))
            }
            assertEquals(expected, client.resolveReportSenders(organisation, channel, emptyList()))
            val fiftyOne = (1..51).map { "@u$it:tenant.kodera.io" }
            assertEquals(expected, client.resolveReportSenders(organisation, channel, fiftyOne))
            for (badSender in listOf("", "@a:", "@:b", "@alice:tenant.kodera.io ", "@al\u0000ice:b", "@al\u00e9:b")) {
                assertEquals(expected, client.resolveReportSenders(organisation, channel, listOf("@alice:tenant.kodera.io", badSender)))
            }
            assertEquals(0, tokens.requested.get())
        }
    }

    @Test fun resolveReportSendersRejectsProtocolViolationsFailClosed() {
        val alice = "@alice:tenant.kodera.io"
        val unsolicited = "@bob:tenant.kodera.io"
        var body = "{}"
        var status = 200
        withClient(answer = { reply(status, body) }) { client, _, _ ->
            val invalidBodies = listOf(
                "{}",
                "[]",
                "not json",
                """{"channelId":"$channel"}""",
                """{"members":{}}""",
                """{"channelId":"$channel","members":{},"extra":1}""",
                """{"channelId":"$organisation","members":{}}""",
                """{"channelId":"$nil","members":{}}""",
                """{"channelId":"${channel.uppercase().replace("33333333", "AAAAAAAA")}","members":{}}""",
                """{"channelId":"$channel","members":[]}""",
                """{"channelId":"$channel","members":null}""",
                """{"channelId":"$channel","members":{"$unsolicited":"$membership"}}""",
                """{"channelId":"$channel","members":{"@al\u00e9:tenant.kodera.io":"$membership"}}""",
                """{"channelId":"$channel","members":{"$alice":"$nil"}}""",
                """{"channelId":"$channel","members":{"$alice":"not-a-uuid"}}""",
                """{"channelId":"$channel","members":{"$alice":"${membership.uppercase().replace("22222222", "AAAAAAAA")}"}}""",
                """{"channelId":"$channel","members":{"$alice":123}}""",
                """{"channelId":"$channel","members":{"$alice":null}}""",
                """{"channelId":"$channel","channelId":"$channel","members":{}}""",
                """{"channelId":"$channel","members":{"$alice":"$membership","$alice":"$requestId"}}""",
                resolveResponse(members = mapOf(alice to membership)) + "{}",
            )
            for (invalid in invalidBodies) {
                body = invalid
                assertEquals(
                    invalid.take(80),
                    SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.resolveReportSenders(organisation, channel, listOf(alice)),
                )
            }
            for (unexpectedStatus in listOf(201, 202, 204, 302)) {
                status = unexpectedStatus
                body = if (unexpectedStatus == 204) "" else resolveResponse(members = mapOf(alice to membership))
                assertEquals(
                    "status $unexpectedStatus",
                    SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.resolveReportSenders(organisation, channel, listOf(alice)),
                )
            }
        }
    }

    @Test fun resolveReportSendersMapsHttpErrorsAndUnauthorizedRefreshWithoutIdempotencyKey() {
        val alice = "@alice:tenant.kodera.io"
        var code = 400
        withClient(answer = { reply(code) }) { client, wire, tokens ->
            for ((status, failure) in listOf(
                400 to SafetyFailure.Rejected,
                422 to SafetyFailure.Rejected,
                403 to SafetyFailure.Forbidden,
                404 to SafetyFailure.NotFound,
                409 to SafetyFailure.Conflict,
                429 to SafetyFailure.Unavailable,
                500 to SafetyFailure.Unavailable,
                503 to SafetyFailure.Unavailable,
            )) {
                code = status
                assertEquals(
                    "resolve $status",
                    SafetyOutcome.Refused(failure),
                    client.resolveReportSenders(organisation, channel, listOf(alice)),
                )
            }
            assertEquals(0, tokens.forcedRefreshes.get())
            assertEquals(0, tokens.signOuts.get())
            wire.requests.forEach { assertNull(it.headers["idempotency-key"]) }
        }

        var count = 0
        withClient(answer = {
            if (++count == 1) reply(401) else reply(200, resolveResponse(members = mapOf(alice to membership)))
        }) { client, wire, tokens ->
            assertEquals(
                SafetyOutcome.Accepted(mapOf(alice to membership)),
                client.resolveReportSenders(organisation, channel, listOf(alice)),
            )
            assertEquals(1, tokens.forcedRefreshes.get())
            assertEquals(0, tokens.signOuts.get())
            assertEquals(2, wire.requests.size)
            assertArrayEquals(wire.requests[0].body, wire.requests[1].body)
            wire.requests.forEach { assertNull(it.headers["idempotency-key"]) }
        }

        withClient(answer = { reply(401) }) { client, wire, tokens ->
            assertEquals(SafetyOutcome.SignedOut, client.resolveReportSenders(organisation, channel, listOf(alice)))
            assertEquals(2, wire.requests.size)
            assertEquals(1, tokens.forcedRefreshes.get())
            assertEquals(1, tokens.signOuts.get())
        }

        withClient(FakeTokens(unavailable = true), { error("No request expected") }) { client, wire, _ ->
            assertEquals(
                SafetyOutcome.Refused(SafetyFailure.IdentityUnavailable),
                client.resolveReportSenders(organisation, channel, listOf(alice)),
            )
            assertTrue(wire.requests.isEmpty())
        }

        withClient(answer = { WireReply(drop = true) }) { client, _, _ ->
            val outcome = client.resolveReportSenders(organisation, channel, listOf(alice)) as SafetyOutcome.Refused
            assertTrue(outcome.error is SafetyFailure.Transport)
            assertTrue(outcome.error.isRetryable)
        }
    }

    private val blocksPath = "/api/v1/organisations/$organisation/workspace/blocks"
    private val blockedAt = "2026-01-05T10:00:00Z"
    private fun block(membershipId: String = membership, sender: String? = "@alice:tenant.kodera.io", id: String = requestId) =
        """{"id":"$id","membershipId":"$membershipId","matrixUserId":${sender?.let { "\"$it\"" } ?: "null"},"createdAt":"$blockedAt"}"""
    private fun blocks(vararg records: String, more: Boolean = false, cursor: String? = null) =
        """{"data":[${records.joinToString(",")}],"has_more":$more,"next_cursor":${cursor?.let { "\"$it\"" } ?: "null"}}"""

    @Test fun listBlockedMembersReadsPagesAndForwardsTheServerCursor() {
        var body = blocks(block(), block(channel, null, key), more = true, cursor = "eyJhIjoxfQ.b_c-d")
        withClient(answer = { reply(200, body) }) { client, wire, _ ->
            assertEquals(
                SafetyOutcome.Accepted(BlockedMembersPage(
                    listOf(
                        BlockedMemberRecord(requestId, membership, "@alice:tenant.kodera.io", blockedAt),
                        BlockedMemberRecord(key, channel, null, blockedAt),
                    ),
                    hasMore = true,
                    nextCursor = "eyJhIjoxfQ.b_c-d",
                )),
                client.listBlockedMembers(organisation),
            )
            body = blocks()
            assertEquals(
                SafetyOutcome.Accepted(BlockedMembersPage(emptyList(), hasMore = false, nextCursor = null)),
                client.listBlockedMembers(organisation, "eyJhIjoxfQ.b_c-d", 200),
            )
            assertEquals("$blocksPath?limit=50", wire.requests[0].target)
            assertEquals("$blocksPath?limit=200&cursor=eyJhIjoxfQ.b_c-d", wire.requests[1].target)
            wire.requests.forEach {
                assertEquals("GET", it.method)
                assertTrue(it.body.isEmpty())
                assertNull(it.headers["idempotency-key"])
            }
        }
    }

    /** Otherwise valid records that do not hold exactly the four fields of the contract. */
    private fun recordsWithOtherFields(): Map<String, String> {
        fun changed(change: JsonObject.() -> Unit) = JsonParser.parseString(block()).asJsonObject.apply(change).toString()
        return mapOf(
            "an extra field" to changed { addProperty("reason", "spam") },
            "an extra null field" to changed { add("displayName", JsonNull.INSTANCE) },
            "no matrixUserId" to changed { remove("matrixUserId") },
            "another field in place of matrixUserId" to changed {
                remove("matrixUserId")
                addProperty("matrix_user_id", "@alice:tenant.kodera.io")
            },
        )
    }

    @Test fun listBlockedMembersRefusesAnyMalformedPageAsAWhole() {
        var body = blocks()
        withClient(answer = { reply(200, body) }) { client, _, _ ->
            val valid = block()
            val invalid = listOf(
                "{}", "[]", "not json", blocks(valid) + "{}",
                """{"has_more":false,"next_cursor":null}""",
                """{"data":[],"next_cursor":null}""",
                """{"data":[],"has_more":false}""",
                """{"data":{},"has_more":false,"next_cursor":null}""",
                """{"data":[],"has_more":"false","next_cursor":null}""",
                """{"data":[],"has_more":false,"next_cursor":7}""",
                """{"data":[],"data":[],"has_more":false,"next_cursor":null}""",
                blocks(valid, more = true),
                blocks(valid, more = false, cursor = "next"),
                blocks(valid, more = true, cursor = ""),
                blocks(valid, more = true, cursor = "not a cursor"),
                blocks(valid, more = true, cursor = "x".repeat(513)),
                blocks(valid, block(id = key)),
                blocks(valid, "null"),
                blocks(valid, block(nil)),
                blocks(block(id = nil)),
                blocks(block("not-a-uuid")),
                blocks(block(sender = "alice")),
                blocks(block(sender = "")),
                blocks(valid.replace("\"@alice:tenant.kodera.io\"", "12")),
                blocks(valid.replace(blockedAt, "2026-13-05T10:00:00Z")),
                blocks(valid.replace(blockedAt, "yesterday")),
            )
            for (page in invalid) {
                body = page
                assertEquals(page.take(120), SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.listBlockedMembers(organisation))
            }
            for (field in listOf("id", "membershipId", "matrixUserId", "createdAt")) {
                body = blocks(JsonParser.parseString(valid).asJsonObject.apply { remove(field) }.toString())
                assertEquals(field, SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.listBlockedMembers(organisation))
            }
            for ((case, record) in recordsWithOtherFields()) {
                body = blocks(record)
                assertEquals(case, SafetyOutcome.Refused(SafetyFailure.ProtocolViolation), client.listBlockedMembers(organisation))
            }
            body = blocks(valid, block(channel, null, key))
            assertEquals("more than asked for", SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                client.listBlockedMembers(organisation, limit = 1))
        }
    }

    @Test fun blockMemberSendsOnlyTheMembershipAndKeepsItsKeyForNewAndExistingBlocks() {
        var code = 201
        withClient(answer = { reply(code, block()) }) { client, wire, _ ->
            val expected = SafetyOutcome.Accepted(BlockedMemberRecord(requestId, membership, "@alice:tenant.kodera.io", blockedAt))
            assertEquals(expected, client.blockMember(organisation, membership, key))
            code = 200
            assertEquals(expected, client.blockMember(organisation, membership, key))
            wire.requests.forEach {
                assertEquals("POST", it.method)
                assertEquals(blocksPath, it.target)
                assertEquals(key, it.headers["idempotency-key"])
                assertEquals("application/json", it.headers["content-type"])
                assertEquals(JsonParser.parseString("""{"membershipId":"$membership"}"""),
                    JsonParser.parseString(it.body.toString(Charsets.UTF_8)))
            }
        }
    }

    @Test fun blockMemberRefusesAReceiptForSomeoneElseOrAMalformedOne() {
        var body = block()
        withClient(answer = { reply(201, body) }) { client, _, _ ->
            for (invalid in listOf("{}", "[]", block(channel), block(id = nil), block() + "{}",
                block().replaceFirst("{", "{\"id\":\"$key\","), block().replace(blockedAt, ""))) {
                body = invalid
                assertEquals(invalid, SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.blockMember(organisation, membership, key))
            }
            for ((case, record) in recordsWithOtherFields()) {
                body = record
                assertEquals(case, SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.blockMember(organisation, membership, key))
            }
            body = block(sender = null)
            assertNull((client.blockMember(organisation, membership, key) as SafetyOutcome.Accepted).receipt.matrixUserId)
        }
    }

    @Test fun unblockMemberAcceptsOnlyAnEmptyNoContentAnswer() {
        var code = 204
        withClient(answer = { reply(code) }) { client, wire, _ ->
            assertEquals(SafetyOutcome.Accepted(Unit), client.unblockMember(organisation, membership))
            val request = wire.requests.single()
            assertEquals("DELETE", request.method)
            assertEquals("$blocksPath/$membership", request.target)
            assertNull(request.headers["idempotency-key"])
            for (status in listOf(200, 201, 202)) {
                code = status
                assertEquals("status $status", SafetyOutcome.Refused(SafetyFailure.ProtocolViolation),
                    client.unblockMember(organisation, membership))
            }
        }
    }

    @Test fun blockCallsMapHttpRefusalsAndEndTheSessionOnRepeatedUnauthorized() {
        var code = 400
        withClient(answer = { reply(code) }) { client, wire, tokens ->
            for ((status, failure) in listOf(400 to SafetyFailure.Rejected, 422 to SafetyFailure.Rejected,
                403 to SafetyFailure.Forbidden, 404 to SafetyFailure.NotFound, 409 to SafetyFailure.Conflict,
                429 to SafetyFailure.Unavailable, 500 to SafetyFailure.Unavailable, 503 to SafetyFailure.Unavailable,
                302 to SafetyFailure.ProtocolViolation)) {
                code = status
                val expected = SafetyOutcome.Refused(failure)
                assertEquals("list $status", expected, client.listBlockedMembers(organisation))
                assertEquals("block $status", expected, client.blockMember(organisation, membership, key))
                assertEquals("unblock $status", expected, client.unblockMember(organisation, membership))
            }
            assertEquals(0, tokens.forcedRefreshes.get())
            code = 401
            val before = wire.requests.size
            assertEquals(SafetyOutcome.SignedOut, client.listBlockedMembers(organisation))
            assertEquals(SafetyOutcome.SignedOut, client.blockMember(organisation, membership, key))
            assertEquals(SafetyOutcome.SignedOut, client.unblockMember(organisation, membership))
            assertEquals(before + 6, wire.requests.size)
            assertEquals(3, tokens.signOuts.get())
        }
    }

    @Test fun blockCallsRejectInvalidInputBeforeTokensOrNetwork() {
        val tokens = FakeTokens()
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, tokens).use { requester ->
            val client = CoreSafetyClient(requester)
            val expected = SafetyOutcome.Refused(SafetyFailure.Rejected)
            for (id in listOf(nil, "bad", "$organisation/elsewhere", organisation.replace("11111111", "AAAAAAAA"))) {
                assertEquals(expected, client.listBlockedMembers(id))
                assertEquals(expected, client.blockMember(id, membership, key))
                assertEquals(expected, client.blockMember(organisation, id, key))
                assertEquals(expected, client.blockMember(organisation, membership, id))
                assertEquals(expected, client.unblockMember(id, membership))
                assertEquals(expected, client.unblockMember(organisation, id))
            }
            for (limit in listOf(-1, 0, 201)) assertEquals(expected, client.listBlockedMembers(organisation, limit = limit))
            for (cursor in listOf("", "a b", "a&limit=1", "x".repeat(513))) {
                assertEquals(expected, client.listBlockedMembers(organisation, cursor))
            }
            assertEquals(0, tokens.requested.get())
        }
    }
}
