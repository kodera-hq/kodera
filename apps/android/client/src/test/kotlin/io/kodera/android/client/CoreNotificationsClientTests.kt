package io.kodera.android.client

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreNotificationsClientTests {
    private val origin = "https" + "://" + "core.test"
    private val id = "11111111-2222-4333-8444-555555555555"
    private val other = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val key = "12345678-1234-4234-8234-123456789abc"
    private val nil = "00000000-0000-0000-0000-000000000000"
    private val cursor = "IjExMTExMTExLTIyMjItNDMzMy04NDQ0LTU1NTU1NTU1NTU1NSI:1vAbCd:signed_-~.value"
    private val item = """{"id":"$id","kind":"mention","resourceId":"$other","createdAt":"2026-12-16T12:34:56.123456+00:00","readAt":null}"""
    private fun page(entries: String = item, next: String = "null", more: Boolean = false) =
        """{"data":[$entries],"next_cursor":$next,"has_more":$more}"""
    // OkHttp rejects a nonempty 204 at the transport layer: successful wire fixtures must be empty.
    private fun reply(code: Int = 200, body: String = "") = WireReply(code, body.toByteArray(Charsets.UTF_8),
        listOf("Content-Type" to "application/json"))

    private fun <T> exchange(tokens: FakeTokens = FakeTokens(), wireReply: (RecordedRequest) -> WireReply,
        operation: (CoreNotificationsClient) -> NotificationsOutcome<T>): Pair<NotificationsOutcome<T>, List<RecordedRequest>> =
        WireFixture(reply = wireReply).use { wire ->
            CoreRequester(origin, tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                operation(CoreNotificationsClient(requester)) to wire.requests.toList()
            }
        }

    @Test fun listSendsDefaultLimitAndDecodesEveryKnownKind() {
        val entries = listOf("mention", "invitation", "moderation", "document", "reminder").joinToString(",") {
            item.replace("\"mention\"", "\"$it\"")
        }
        val (outcome, requests) = exchange(wireReply = { reply(body = page(entries)) }) { it.listNotifications() }
        val result = (outcome as NotificationsOutcome.Accepted<CoreNotificationPage>).value
        assertEquals(CoreNotificationKind.entries.toList(), result.items.map { it.kind })
        assertEquals(id, result.items.first().id)
        assertEquals(other, result.items.first().resourceId)
        assertEquals("2026-12-16T12:34:56.123456+00:00", result.items.first().createdAt)
        assertTrue(result.items.all { it.isUnread })
        assertFalse(result.hasMore)
        assertEquals(null, result.nextCursor)
        assertEquals("GET", requests.single().method)
        assertEquals("/api/v1/notifications?limit=50", requests.single().target)
        assertEquals("Bearer synthetic-access-1", requests.single().headers["authorization"])
    }

    @Test fun djangoCursorIsOpaqueAndColonsAreEncodedAcrossPages() {
        WireFixture(reply = { request ->
            if (request.target.endsWith("limit=1")) reply(body = page(next = "\"$cursor\"", more = true))
            else reply(body = page(item.replace("\"readAt\":null", "\"readAt\":\"2026-12-16T12:35:00Z\"")))
        }).use { wire ->
            CoreRequester(origin, FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreNotificationsClient(requester)
                val first = (client.listNotifications(limit = 1) as NotificationsOutcome.Accepted<CoreNotificationPage>).value
                assertTrue(first.hasMore)
                assertEquals(cursor, first.nextCursor)
                val second = (client.listNotifications(limit = 200, cursor = first.nextCursor) as NotificationsOutcome.Accepted<CoreNotificationPage>).value
                assertFalse(second.hasMore)
                assertFalse(second.items.single().isUnread)
                assertEquals("/api/v1/notifications?limit=200&cursor=${cursor.replace(":", "%3A")}", wire.requests.last().target)
            }
        }
    }

    @Test fun listRefreshKeepsTheQueryAndEmptySuccessPagesRemainValid() {
        val tokens = FakeTokens()
        val (outcome, requests) = exchange(tokens, { request ->
            if (request.headers["authorization"] == "Bearer synthetic-access-1") reply(401)
            else reply(body = page(entries = "", next = "\"$cursor\"", more = true))
        }) { it.listNotifications(limit = 50, cursor = cursor) }
        val result = (outcome as NotificationsOutcome.Accepted<CoreNotificationPage>).value
        assertTrue(result.items.isEmpty())
        assertTrue(result.hasMore)
        assertEquals(cursor, result.nextCursor)
        assertEquals(2, requests.size)
        assertEquals(requests.first().target, requests.last().target)
        assertEquals(1, tokens.forcedRefreshes.get())
        assertEquals(0, tokens.signOuts.get())
        assertEquals(NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation),
            exchange(wireReply = { reply(204) }) { it.listNotifications() }.first)
    }

    @Test fun unknownKindsAreDroppedOnlyAfterEveryFieldIsValidated() {
        val future = item.replace("\"mention\"", "\"future-kind\"")
        val result = CoreNotificationsClient.decode(page("$future,$item").toByteArray())
        assertEquals(1, result.items.size)
        val filteredPage = CoreNotificationsClient.decode(page(future, "\"$cursor\"", true).toByteArray())
        assertTrue(filteredPage.items.isEmpty())
        assertTrue(filteredPage.hasMore)
        assertEquals(cursor, filteredPage.nextCursor)
        for (invalid in listOf(
            future.replace(id, nil), future.replace(other, "bad"), future.replace("12:34:56", "24:34:56"),
            future.replace("\"readAt\":null", "\"readAt\":true"),
            future.replace("\"readAt\":null", "\"readAt\":\"2026-02-30T00:00:00Z\""), future.replace("\"future-kind\"", "\"\""),
        )) assertThrows(DiscoveryDecodingException::class.java) { CoreNotificationsClient.decode(page(invalid).toByteArray()) }
    }

    @Test fun malformedEnvelopesItemsAndJsonAreRefused() {
        fun changeItem(edit: JsonObject.() -> Unit): String = page(JsonParser.parseString(item).asJsonObject.apply(edit).toString())
        val bodies = listOf(
            "", "[]", "{}", "null", "not json", page() + "{}",
            page().replace("\"has_more\":false", "\"has_more\":0"),
            page().replace("\"has_more\":false", "\"has_more\":false,\"has_more\":true"),
            page().replace("\"next_cursor\":null,", ""),
            page().replace("\"has_more\":false", "\"extra\":true"),
            """{"data":{},"next_cursor":null,"has_more":false}""",
            """{"data":[null],"next_cursor":null,"has_more":false}""",
            """{"data":[42],"next_cursor":null,"has_more":false}""",
            page(next = "false"), page(next = "\"\""), page(next = "\"bad%3Acursor\""), page(next = "\"${"a".repeat(513)}\""),
            page(item.replaceFirst("{", "{\"id\":\"$id\",")),
            changeItem { remove("id") }, changeItem { addProperty("id", nil) }, changeItem { addProperty("id", other.uppercase()) },
            changeItem { addProperty("resourceId", nil) }, changeItem { addProperty("resourceId", 1) },
            changeItem { remove("resourceId") }, changeItem { remove("kind") }, changeItem { addProperty("kind", "") },
            changeItem { addProperty("kind", false) }, changeItem { remove("createdAt") },
            changeItem { add("createdAt", JsonNull.INSTANCE) }, changeItem { addProperty("readAt", false) },
            changeItem { addProperty("readAt", "yesterday") },
            page().replace("\"mention\"", "\"\\uD800\""),
        )
        bodies.forEach { body ->
            assertThrows(body.take(100), DiscoveryDecodingException::class.java) { CoreNotificationsClient.decode(body.toByteArray()) }
        }
        assertThrows(DiscoveryDecodingException::class.java) {
            CoreNotificationsClient.decode(byteArrayOf(0xc3.toByte(), 0x28))
        }
        val (outcome, _) = exchange(wireReply = { reply(body = page(next = "42")) }) { it.listNotifications() }
        assertEquals(NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation), outcome)
    }

    @Test fun timestampsRequireRealCalendarDaysClocksAndOffsets() {
        val original = "2026-12-16T12:34:56.123456+00:00"
        val invalid = listOf(
            "2026-02-29T12:00:00Z", "2024-02-30T12:00:00Z", "2026-04-31T12:00:00Z",
            "0000-01-01T00:00:00Z", "2026-00-16T12:00:00Z", "2026-13-16T12:00:00Z",
            "2026-12-00T12:00:00Z", "2026-12-32T12:00:00Z", "2026-12-16T24:00:00Z",
            "2026-12-16T23:60:00Z", "2026-12-16T23:59:60Z", "2026-12-16T12:00:00+24:00",
            "2026-12-16T12:00:00-24:00", "2026-12-16T12:00:00+01:60", "2026-12-16T12:00:00-23:60",
            "2026-12-16T12:00:00", "2026-12-16", "2026-12-16T12:00:00+0000", "2026-12-16T12:00:00.Z",
        )
        for (date in invalid) {
            assertThrows(date, DiscoveryDecodingException::class.java) {
                CoreNotificationsClient.decode(page(item.replace(original, date)).toByteArray())
            }
            assertThrows(date, DiscoveryDecodingException::class.java) {
                CoreNotificationsClient.decode(page(item.replace("\"readAt\":null", "\"readAt\":\"$date\"")).toByteArray())
            }
        }
        for (date in listOf("2024-02-29T23:59:59Z", "2026-12-16T00:00:00+23:59", "2026-12-16T00:00:00-23:59",
            "2026-12-16T12:00:00-00:00", "2026-12-16T12:00:00.123456789012Z")) {
            assertEquals(date, CoreNotificationsClient.decode(page(item.replace(original, date)).toByteArray()).items.single().createdAt)
        }
        assertTrue(CoreNotificationsClient.decode(page(item.replace(",\"readAt\":null", "")).toByteArray()).items.single().isUnread)
    }

    @Test fun invalidInputsAcquireNoTokensAndSendNothing() {
        val tokens = FakeTokens()
        WireFixture(reply = { reply(204) }).use { wire ->
            CoreRequester(origin, tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreNotificationsClient(requester)
                val rejected = NotificationsOutcome.Refused(NotificationsFailure.Rejected)
                listOf(Int.MIN_VALUE, -1, 0, 201, Int.MAX_VALUE).forEach { assertEquals(rejected, client.listNotifications(limit = it)) }
                listOf("", "a".repeat(513), "é", "a b", "a\nb", "a/b", "a?b", "a#b", "a%b", "a+b", "a=b", "a\\b", "a@b").forEach {
                    assertEquals(it.take(20), rejected, client.listNotifications(cursor = it))
                }
                listOf(emptyList(), List(201) { id }, listOf(id, id), listOf(nil), listOf(other.uppercase()),
                    listOf("bad"), listOf(" $id"), listOf(id.replace("-", ""))).forEach {
                    assertEquals(rejected, client.markNotificationsRead(it, key))
                }
                listOf("", nil, key.uppercase(), "$key\n", "bad").forEach {
                    assertEquals(rejected, client.markNotificationsRead(listOf(id), it))
                }
                assertEquals(0, tokens.requested.get())
                assertTrue(wire.requests.isEmpty())
            }
        }
    }

    @Test fun cursorBoundariesUseTheExactRequesterAllowlist() {
        for (value in listOf("a", "a".repeat(512), "AZaz09-._~:")) {
            assertTrue(CoreNotificationsClient.validCursor(value))
            assertTrue(CoreRequester.encodeAdmittedQuery(listOf("cursor" to value), "/api/v1/notifications") != null)
        }
        for (value in listOf("", "a".repeat(513), "é", "/", "%", " ", "\u0000")) {
            assertFalse(CoreNotificationsClient.validCursor(value))
            assertEquals(null, CoreRequester.encodeAdmittedQuery(listOf("cursor" to value), "/api/v1/notifications"))
        }
    }

    @Test fun markSendsExactBodyAndIdempotencyKeyAndAcceptsEmpty204() {
        val (outcome, requests) = exchange(wireReply = { reply(204) }) { it.markNotificationsRead(listOf(id, other), key) }
        assertEquals(NotificationsOutcome.Accepted(Unit), outcome)
        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/notifications/read", request.target)
        assertEquals(key, request.headers["idempotency-key"])
        assertEquals("application/json", request.headers["content-type"])
        assertEquals("""{"ids":["$id","$other"]}""", request.body.toString(Charsets.UTF_8))
    }

    @Test fun aFullUniqueBatchOfTwoHundredIsAccepted() {
        val ids = (1..200).map { "11111111-2222-4333-8444-${it.toString().padStart(12, '0')}" }
        val (outcome, requests) = exchange(wireReply = { reply(204) }) { it.markNotificationsRead(ids, key) }
        assertEquals(NotificationsOutcome.Accepted(Unit), outcome)
        val sent = StrictJson.parse(requests.single().body).objectValue()["ids"]!!.arrayValue().map { it.stringValue() }
        assertEquals(ids, sent)
    }

    @Test fun refreshAndManualRetryKeepIdenticalBodyAndKey() {
        val tokens = FakeTokens()
        WireFixture(reply = { request -> when (request.headers["authorization"]) {
            "Bearer synthetic-access-1" -> reply(401)
            "Bearer synthetic-access-2" -> reply(503)
            else -> reply(200, "{}")
        } }).use { wire ->
            CoreRequester(origin, tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreNotificationsClient(requester)
                assertEquals(NotificationsOutcome.Refused(NotificationsFailure.Unavailable), client.markNotificationsRead(listOf(id), key))
                assertEquals(NotificationsOutcome.Accepted(Unit), client.markNotificationsRead(listOf(id), key))
                assertEquals(3, wire.requests.size)
                wire.requests.forEach {
                    assertArrayEquals(wire.requests.first().body, it.body)
                    assertEquals(key, it.headers["idempotency-key"])
                }
                assertEquals(1, tokens.forcedRefreshes.get())
                assertEquals(0, tokens.signOuts.get())
            }
        }
    }

    @Test fun replay200AcceptsOnlyEmptyOrStrictJsonAnd204RequiresEmptyBytes() {
        for (body in listOf("", "{}", "null", "[]", "{\"read\":true}")) {
            assertEquals(NotificationsOutcome.Accepted(Unit), exchange(wireReply = { reply(200, body) }) {
                it.markNotificationsRead(listOf(id), key)
            }.first)
        }
        for (body in listOf(" ", "{", "{}{}", "{\"a\":1,\"a\":2}", "{\"a\":NaN}")) {
            assertEquals(NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation), exchange(wireReply = { reply(200, body) }) {
                it.markNotificationsRead(listOf(id), key)
            }.first)
        }
        CoreNotificationsClient.decodeReadBody(204, ByteArray(0))
        for (body in listOf(" ", "{}", "null")) assertThrows(DiscoveryDecodingException::class.java) {
            CoreNotificationsClient.decodeReadBody(204, body.toByteArray())
        }
        assertThrows(DiscoveryDecodingException::class.java) {
            CoreNotificationsClient.decodeReadBody(200, byteArrayOf(0xc3.toByte(), 0x28))
        }
    }

    @Test fun bodiesUseTheRequestersFullLimitAndRefuseOversizedInput() {
        val padded = page().dropLast(1) + ",\"future\":\"${"a".repeat(70000)}\"}"
        assertEquals(1, CoreNotificationsClient.decode(padded.toByteArray()).items.size)
        CoreNotificationsClient.decodeReadBody(200, padded.toByteArray())
        val oversized = ByteArray(CoreRequester.BODY_LIMIT + 1) { ' '.code.toByte() }
        assertThrows(DiscoveryDecodingException::class.java) { CoreNotificationsClient.decode(oversized) }
        assertThrows(DiscoveryDecodingException::class.java) { CoreNotificationsClient.decodeReadBody(200, oversized) }
    }

    @Test fun statusesMapEquallyForListAndMarkWithoutEndingTheSession() {
        for ((code, failure) in listOf(
            400 to NotificationsFailure.Rejected, 422 to NotificationsFailure.Rejected,
            403 to NotificationsFailure.Forbidden, 404 to NotificationsFailure.NotFound, 409 to NotificationsFailure.Conflict,
            429 to NotificationsFailure.Unavailable, 500 to NotificationsFailure.Unavailable, 503 to NotificationsFailure.Unavailable,
            599 to NotificationsFailure.Unavailable, 302 to NotificationsFailure.ProtocolViolation,
            201 to NotificationsFailure.ProtocolViolation, 304 to NotificationsFailure.ProtocolViolation,
        )) {
            val tokens = FakeTokens()
            val expected = NotificationsOutcome.Refused(failure)
            assertEquals("GET $code", expected, exchange(tokens, { reply(code) }) { it.listNotifications() }.first)
            assertEquals("POST $code", expected, exchange(tokens, { reply(code) }) { it.markNotificationsRead(listOf(id), key) }.first)
            assertEquals(0, tokens.forcedRefreshes.get())
            assertEquals(0, tokens.signOuts.get())
        }
    }

    @Test fun sessionAndTransportOutcomesPassThrough() {
        for (post in listOf(false, true)) {
            fun call(tokens: FakeTokens, status: Int = 401) = exchange(tokens, { reply(status) }) {
                if (post) it.markNotificationsRead(listOf(id), key) else it.listNotifications()
            }
            val tokens = FakeTokens()
            val (outcome, requests) = call(tokens)
            assertEquals(NotificationsOutcome.SignedOut, outcome)
            assertEquals(2, requests.size)
            assertEquals(1, tokens.forcedRefreshes.get())
            assertEquals(1, tokens.signOuts.get())
            assertEquals(NotificationsOutcome.SignedOut, call(FakeTokens(refusesRefresh = true)).first)
            val unavailable = FakeTokens(unavailable = true)
            val noSend = call(unavailable)
            assertEquals(NotificationsOutcome.Refused(NotificationsFailure.IdentityUnavailable), noSend.first)
            assertTrue(noSend.second.isEmpty())
        }
        val route = WireFixture().use { it.route() }
        CoreRequester(origin, FakeTokens(), route, 1000).use { requester ->
            val outcome = CoreNotificationsClient(requester).listNotifications()
            assertTrue(outcome is NotificationsOutcome.Refused && outcome.failure is NotificationsFailure.Transport)
        }
    }

    @Test fun onlyTransientFailuresAreRetryable() {
        listOf(NotificationsFailure.Unavailable, NotificationsFailure.IdentityUnavailable,
            NotificationsFailure.Transport(TransportFailure.OFFLINE)).forEach { assertTrue(it.isRetryable) }
        listOf(NotificationsFailure.Rejected, NotificationsFailure.Forbidden, NotificationsFailure.NotFound,
            NotificationsFailure.Conflict, NotificationsFailure.ProtocolViolation).forEach { assertFalse(it.isRetryable) }
    }
}
