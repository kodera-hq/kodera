package io.kodera.android.client

import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.LoopbackPolicy
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MatrixRoomAndWakeupTests {
    private val orgId = "00000000-0000-4000-8000-000000000001"
    private val channelId = "00000000-0000-4000-8000-000000000010"
    private val deviceId = "01935800-0000-7000-8000-000000000042"
    private val attachmentId = "01935800-0000-7000-8000-000000000077"
    private val txn1 = "01935651-787b-7102-8304-05060708090a"
    private val txn2 = "01935651-787b-7102-8304-05060708090b"
    private val roomId = "!roomAlpha:atelier.matrix.kodera.io"

    private fun roomIdFixtures(): List<Pair<Boolean, String>> {
        val root = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
            .first { java.io.File(it, "apps/ios/fixtures/matrix-room-ids.tsv").isFile }
        return java.io.File(root, "apps/ios/fixtures/matrix-room-ids.tsv").readLines()
            .filter { !it.startsWith("# ") }.map {
                val parts = it.split('\t', limit = 2)
                (parts[1] == "valid") to parts[0].replace("\\u202E", "\u202E")
            }
    }

    @Test
    fun sharedRoomIdsResolveJoinAndSyncWithoutChangingWireValues() {
        val origin = "https://atelier.matrix.kodera.io"
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
            for ((valid, raw) in roomIdFixtures()) {
                val requests = mutableListOf<MatrixHttpInspection>()
                val response = com.google.gson.JsonObject().apply { addProperty("room_id", raw) }.toString()
                val stub = MatrixHttpStub { request ->
                    requests += request
                    if (java.net.URI(request.url).path == "/_matrix/client/v3/sync") {
                        val room = com.google.gson.JsonObject().apply {
                            add("state", com.google.gson.JsonObject().apply { add("events", com.google.gson.JsonArray()) })
                            add("timeline", com.google.gson.JsonObject().apply { add("events", com.google.gson.JsonArray()) })
                        }
                        val body = com.google.gson.JsonObject().apply {
                            addProperty("next_batch", "next")
                            add("rooms", com.google.gson.JsonObject().apply {
                                add("join", com.google.gson.JsonObject().apply { add(raw, room) })
                            })
                        }
                        MatrixHttpReply(200, body.toString().toByteArray())
                    } else MatrixHttpReply(200, response.toByteArray())
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    if (!valid) {
                        assertEquals(MatrixClientError.INVALID_INPUT, assertThrows(MatrixClientException::class.java) {
                            client.joinRoom(origin, "token", raw)
                        }.reason)
                        assertEquals(MatrixClientError.INVALID_INPUT, assertThrows(MatrixClientException::class.java) {
                            client.sync(origin, "token", roomId = raw)
                        }.reason)
                        assertTrue(requests.isEmpty())
                        assertEquals(MatrixClientError.PROTOCOL_VIOLATION, assertThrows(MatrixClientException::class.java) {
                            client.resolveChannelRoomId(origin, "token", channelId, "atelier.matrix.kodera.io")
                        }.reason)
                        assertEquals(1, requests.size)
                    } else {
                        val resolved = client.resolveChannelRoomId(origin, "token", channelId, "atelier.matrix.kodera.io")
                        assertEquals(raw, resolved.rawValue)
                        client.joinRoom(origin, "token", resolved.rawValue)
                        assertEquals("/_matrix/client/v3/rooms/$raw/join", java.net.URI(requests[1].url).path)
                        val batch = client.sync(origin, "token", roomId = raw)
                        assertNotNull(batch.roomDeltas[raw])
                        val filter = requests.last().url.toHttpUrl().queryParameter("filter")
                        val json = com.google.gson.JsonParser.parseString(filter).asJsonObject
                        assertEquals(raw, json.getAsJsonObject("room").getAsJsonArray("rooms").single().asString)
                    }
                }
            }
        }
    }

    @Test
    fun timelineAttachmentSizesAreBoundedBeforeIntegerConversion() {
        val max = AttachmentMetadataRef.MAX_SIZE_BYTES.toLong()
        for (size in listOf(1L, max, 0L, -1L, max + 1, 4_294_967_297L, Long.MAX_VALUE, Long.MIN_VALUE)) {
            val json = """{
                "type": "m.room.message", "event_id": "${'$'}attachment-event",
                "sender": "@member:atelier.matrix.kodera.io", "origin_server_ts": 1,
                "content": {"msgtype": "m.text", "body": "Message retained",
                    "${AttachmentMetadataRef.MATRIX_FIELD_NAME}": [{"id": "$attachmentId", "filename": "note.txt",
                        "contentType": "text/plain", "sizeBytes": $size}]}
            }""".trimIndent()
            val event = MatrixRoomClient.decodeTimelineEvent(StrictJson.parse(json.toByteArray(), 16_384))
            assertNotNull("Message must survive attachment refusal for size $size", event)
            assertEquals("Message retained", event!!.body)
            if (size in 1L..max) {
                assertEquals(size.toInt(), event.attachments.single().sizeBytes)
            } else {
                assertTrue("Invalid attachment must be dropped for size $size", event.attachments.isEmpty())
            }
        }
    }

    @Test
    fun transportBootstrapUsesInjectedWorkspaceAndPreservesConfidentiality() {
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
            val cases = listOf(roomId, "!31hneApxJ_1o-63DmFrpeqnkFfWppnzWso1JvH3ogLM").flatMap { room ->
                listOf(false, true, null).map { room to it }
            }
            for ((roomId, confidentiality) in cases) {
                val channel = WorkspaceChannel(
                    channelId, io.kodera.android.domain.ChannelKind.TEXT, "general", null, "",
                    WorkspaceChannelLifecycle.ACTIVE, io.kodera.android.domain.ChannelRoomState.READY,
                    confidentiality,
                )
                val snapshot = WorkspaceSnapshot(
                    orgId, WorkspaceState.INITIALISED, WorkspaceSetup(WorkspaceSetupState.READY, null),
                    false, "00000000-0000-4000-8000-000000000020", emptyList(), listOf(channel),
                )
                val requests = mutableListOf<String>()
                val stub = MatrixHttpStub { request ->
                    val path = java.net.URI(request.url).path
                    requests += path
                    when {
                        path == "/.well-known/matrix/client" -> MatrixHttpReply(404)
                        path.startsWith("/_matrix/client/v3/directory/room/") ->
                            MatrixHttpReply(200, """{"room_id":"$roomId"}""".toByteArray())
                        path.endsWith("/join") -> MatrixHttpReply(200, """{"room_id":"$roomId"}""".toByteArray())
                        path == "/_matrix/client/v3/sync" -> MatrixHttpReply(200,
                            """{"next_batch":"s1","rooms":{"join":{"$roomId":{"state":{"events":[]},"timeline":{"events":[]}}}}}""".toByteArray())
                        else -> error("Unexpected Matrix request: $path")
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    MatrixChannelConversationTransport(
                        ownUserId = "@member:atelier.matrix.kodera.io", roomClient = client,
                        organisationSlug = "atelier", matrixDomain = "matrix.kodera.io",
                        matrixServerName = "atelier.matrix.kodera.io", matrixAccessToken = "token",
                        fetchWorkspace = { requestedOrg ->
                            assertEquals(orgId, requestedOrg)
                            WorkspaceOutcome.Loaded(snapshot)
                        },
                    ).use { transport ->
                        val boot = transport.bootstrapRoom(orgId, channelId)
                        assertEquals(roomId, boot.roomId)
                        assertEquals(confidentiality == false, roomId in boot.initialBatch.plaintextAllowedRooms)
                        assertEquals(4, requests.size)
                    }
                }
            }
        }
    }

    @Test
    fun injectedWorkspaceAuthorityFailuresStopBootstrapBeforeHTTP() {
        val archived = WorkspaceChannel(
            channelId, io.kodera.android.domain.ChannelKind.TEXT, "general", null, "",
            WorkspaceChannelLifecycle.ARCHIVED, io.kodera.android.domain.ChannelRoomState.READY, false,
        )
        val snapshot = WorkspaceSnapshot(
            orgId, WorkspaceState.INITIALISED, WorkspaceSetup(WorkspaceSetupState.READY, null),
            false, "00000000-0000-4000-8000-000000000020", emptyList(), listOf(archived),
        )
        val cases = listOf(
            WorkspaceOutcome.SignedOut to MatrixClientError.SIGNED_OUT,
            WorkspaceOutcome.Unavailable(WorkspaceFailure.Forbidden) to MatrixClientError.FORBIDDEN,
            WorkspaceOutcome.Unavailable(WorkspaceFailure.NotFound) to MatrixClientError.NOT_FOUND,
            WorkspaceOutcome.Unavailable(WorkspaceFailure.ServiceUnavailable) to MatrixClientError.SERVICE_UNAVAILABLE,
            WorkspaceOutcome.Unavailable(WorkspaceFailure.IdentityUnavailable) to MatrixClientError.IDENTITY_UNAVAILABLE,
            WorkspaceOutcome.Unavailable(WorkspaceFailure.ProtocolViolation) to MatrixClientError.PROTOCOL_VIOLATION,
            WorkspaceOutcome.Loaded(snapshot) to MatrixClientError.FORBIDDEN,
        )
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
            MatrixRoomClient(requester, LoopbackPolicy.REFUSE,
                httpStub = MatrixHttpStub { error("Authority failure must stop before HTTP") },
            ).use { client ->
                for ((outcome, expected) in cases) {
                    MatrixChannelConversationTransport(
                        ownUserId = "@member:atelier.matrix.kodera.io", roomClient = client,
                        organisationSlug = "atelier", matrixDomain = "matrix.kodera.io",
                        matrixServerName = "atelier.matrix.kodera.io", matrixAccessToken = "token",
                        fetchWorkspace = { outcome },
                    ).let { transport ->
                        val failure = assertThrows(MatrixClientException::class.java) {
                            transport.bootstrapRoom(orgId, channelId)
                        }
                        assertEquals(expected, failure.reason)
                    }
                }
            }
        }
    }

    @Test
    fun plaintextMutationsRefuseUnknownConfidentialAndEncryptedRoomsWithoutHTTP() {
        val origin = "https://atelier.matrix.kodera.io"
        val tokens = FakeTokens()
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, tokens).use { requester ->
            for (boundary in listOf("unknown", "unknown-core", "missing-state", "malformed-state", "confidential", "m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential")) {
                val requests = CopyOnWriteArrayList<Request>()
                val state = if (boundary in listOf("confidential", "unknown-core", "missing-state")) "[]" else if (boundary == "malformed-state") "[{}]" else """[{"type":"$boundary","state_key":"","content":{"algorithm":"m.megolm.v1.aes-sha2"}}]"""
                val stateField = if (boundary == "missing-state") "" else """"state":{"events":$state},"""
                val interceptor = Interceptor { chain ->
                    val req = chain.request()
                    requests += req
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"next_batch":"s1","rooms":{"join":{"$roomId":{${stateField}"timeline":{"events":[]}}}}}""".toResponseBody("application/json".toMediaType())).build()
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor).use { client ->
                    if (boundary != "unknown") {
                        client.bindChannelSecurity(orgId, channelId, origin, roomId, if (boundary == "unknown-core") null else boundary == "confidential")
                        assertTrue(client.sync(origin, "token", roomId = roomId).plaintextAllowedRooms.isEmpty())
                    }
                    requests.clear()
                    val payload = AttachmentUploadPayload("secret.ogg", AttachmentMimeType.OGG_AUDIO, byteArrayOf(1))
                    for (operation in listOf<() -> Unit>(
                        { client.sendTextMessage(origin, "token", roomId, txn1, "secret") },
                        { client.editMessage(origin, "token", roomId, txn1, "\$event", "secret") },
                        { client.sendReaction(origin, "token", roomId, txn1, "\$event", "👍") },
                        { client.uploadChannelAttachment(orgId, channelId, payload) },
                    )) {
                        val failure = assertThrows(MatrixClientException::class.java) { operation() }
                        assertEquals(MatrixClientError.PLAINTEXT_FORBIDDEN, failure.reason)
                        assertTrue(requests.isEmpty())
                        assertEquals(0, tokens.requested.get())
                    }
                }
            }
        }
    }

    @Test
    fun syncExposesRoomAuthorityLossAndRetainsItAfterLeave() {
        val origin = "https://atelier.matrix.kodera.io"
        var rooms = """{"join":{"$roomId":{"state":{"events":[]},"timeline":{"events":[]}}}}"""
        val interceptor = Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"next_batch":"s1","rooms":$rooms}""".toResponseBody("application/json".toMediaType())).build()
        }
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
            MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor).use { client ->
                client.bindChannelSecurity(orgId, channelId, origin, roomId, false)
                assertTrue(client.sync(origin, "token", roomId = roomId).authorityLostRooms.isEmpty())
                rooms = "{}"
                assertTrue(client.sync(origin, "token", roomId = roomId, since = "one").authorityLostRooms.isEmpty())
                rooms = """{"leave":{"!other:example.org":{}}}"""
                assertTrue(client.sync(origin, "token", roomId = roomId, since = "two").authorityLostRooms.isEmpty())
                rooms = """{"leave":{"$roomId":{}}}"""
                val left = client.sync(origin, "token", roomId = roomId, since = "three")
                assertEquals(setOf(roomId), left.authorityLostRooms); assertTrue(left.plaintextAllowedRooms.isEmpty())
                rooms = "{}"
                assertEquals(setOf(roomId), client.sync(origin, "token", roomId = roomId, since = "four").authorityLostRooms)
                assertEquals(setOf(roomId), client.sync(origin, "token", roomId = roomId).authorityLostRooms)
            }
        }
    }

    @Test
    fun malformedIncrementalStateRevokesPlaintextWithoutSendHTTP() {
        val origin = "https://atelier.matrix.kodera.io"
        for (malformed in listOf("""{"events":null}""", "123", "\"bad\"", "null", """{"events":{}}""")) {
            var state = """{"events":[]}"""
            val requests = CopyOnWriteArrayList<Request>()
            val interceptor = Interceptor { chain ->
                val req = chain.request()
                requests += req
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"next_batch":"s1","rooms":{"join":{"$roomId":{"state":$state,"timeline":{"events":[]}}}}}""".toResponseBody("application/json".toMediaType())).build()
            }
            CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor).use { client ->
                    client.bindChannelSecurity(orgId, channelId, origin, roomId, false)
                    val initial = client.sync(origin, "token", roomId = roomId)
                    assertEquals(setOf(roomId), initial.plaintextAllowedRooms)
                    state = "{}"
                    val empty = client.sync(origin, "token", roomId = roomId, since = initial.nextBatch)
                    assertEquals(setOf(roomId), empty.plaintextAllowedRooms)
                    state = malformed
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, assertThrows(MatrixClientException::class.java) {
                        client.sync(origin, "token", roomId = roomId, since = empty.nextBatch)
                    }.reason)
                    requests.clear()
                    assertEquals(MatrixClientError.PLAINTEXT_FORBIDDEN, assertThrows(MatrixClientException::class.java) {
                        client.sendTextMessage(origin, "token", roomId, txn1, "secret")
                    }.reason)
                    assertTrue(requests.isEmpty())
                }
            }
        }
    }

    @Test
    fun securityTransitionsExposeAuthorityLossWithoutMembershipLoss() {
        val origin = "https://atelier.matrix.kodera.io"
        for (boundary in listOf("m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential", "core-confidential", "core-unknown")) {
            var events = "[]"
            val interceptor = Interceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"next_batch":"s","rooms":{"join":{"$roomId":{"state":{"events":[]},"timeline":{"events":$events}}}}}""".toResponseBody("application/json".toMediaType())).build()
            }
            CoreRequester("https://core.test", LoopbackPolicy.REFUSE, FakeTokens()).use { requester ->
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor).use { client ->
                    client.bindChannelSecurity(orgId, channelId, origin, roomId, false)
                    val initial = client.sync(origin, "token", roomId = roomId)
                    assertEquals(setOf(roomId), initial.plaintextAllowedRooms); assertTrue(initial.authorityLostRooms.isEmpty())
                    if (boundary.startsWith("core-")) client.updateChannelSecurity(orgId, channelId, if (boundary == "core-confidential") true else null)
                    else events = """[{"type":"$boundary","state_key":"","content":{}}]"""
                    val batch = client.sync(origin, "token", roomId = roomId, since = initial.nextBatch)
                    assertTrue(batch.plaintextAllowedRooms.isEmpty()); assertEquals(setOf(roomId), batch.authorityLostRooms)
                    events = "[]"
                    assertEquals(setOf(roomId), client.sync(origin, "token", roomId = roomId, since = batch.nextBatch).authorityLostRooms)
                }
            }
        }
    }

    @Test
    fun joinAndScopedSyncHaveBoundedResponsesAndTypedAdmissionFailure() {
        val origin = "https://atelier.matrix.kodera.io"
        var code = 200
        var body = """{"room_id":"$roomId"}"""
        val requests = CopyOnWriteArrayList<Request>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            requests += req
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
        }
        val tokens = FakeTokens()
        CoreRequester("https://core.test", LoopbackPolicy.REFUSE, tokens).use { requester ->
            MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor).use { client ->
                repeat(2) { client.joinRoom(origin, "token", roomId) }
                assertEquals("POST", requests.last().method)
                assertTrue(requests.last().url.encodedPath.endsWith("/%21roomAlpha%3Aatelier.matrix.kodera.io/join"))
                code = 403
                assertEquals(MatrixClientError.FORBIDDEN, assertThrows(MatrixClientException::class.java) { client.joinRoom(origin, "token", roomId) }.reason)
                code = 200
                body = """{"next_batch":"s1","padding":"${"x".repeat(70_000)}","rooms":{"join":{"$roomId":{"state":{"events":[]},"timeline":{"events":[]}}}}}"""
                client.bindChannelSecurity(orgId, channelId, origin, roomId, false)
                assertEquals(setOf(roomId), client.sync(origin, "token", roomId = roomId).plaintextAllowedRooms)
                val filter = StrictJson.parse(requests.last().url.queryParameter("filter")!!.toByteArray(), 4096).objectValue()
                val room = (filter["room"] as JsonValue.ObjectValue).fields
                assertEquals(listOf(JsonValue.StringValue(roomId)), (room["rooms"] as JsonValue.ArrayValue).values)
                client.updateChannelSecurity(orgId, channelId, true)
                requests.clear()
                assertEquals(MatrixClientError.PLAINTEXT_FORBIDDEN, assertThrows(MatrixClientException::class.java) { client.sendTextMessage(origin, "token", roomId, txn1, "secret") }.reason)
                assertTrue(requests.isEmpty())

                body = " ".repeat(262_145)
                assertEquals(MatrixClientError.PROTOCOL_VIOLATION, assertThrows(MatrixClientException::class.java) { client.sync(origin, "token", roomId = roomId) }.reason)
            }
        }
    }


    @Test
    fun coreRoomClassificationMustBeExplicitAndConsistent() {
        val channel = """{"id":"$channelId","kind":"text","name":"general","template_key":null,"topic":"","lifecycle":"active","room_state":"ready"%s}"""
        for ((field, expected) in listOf(
            ",\"isConfidential\":false" to false,
            ",\"isConfidential\":true" to true,
            "" to null,
        )) {
            val payload = """{"organisation_id":"$orgId","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"00000000-0000-4000-8000-000000000020","categories":[],"uncategorised_channels":[${channel.format(field)}]}"""
            assertEquals(expected, CoreWorkspaceClient.decode(payload.toByteArray(), orgId).uncategorisedChannels.single().isConfidential)
            if (expected == false) {
                val inconsistent = payload.replace("\"isConfidential\":false", "\"isConfidential\":false,\"confidential\":true")
                assertThrows(DiscoveryDecodingException::class.java) { CoreWorkspaceClient.decode(inconsistent.toByteArray(), orgId) }
            }
        }
    }

    @Test
    fun rustSessionVaultSealsKdv2AtomicallyAndWipesCleanly() {
        val tempDir = Files.createTempDirectory("rust-vault-test").toFile()
        try {
            val keys = VaultTestKeys()
            val vault = keys.vault(tempDir)
            val binding = VaultTestKeys.binding(orgId, deviceId)
            val payload = VaultTestKeys.persisted(binding, "syt_atomic")
            val opened = checkNotNull(vault.open(binding))
            assertNull(opened.session)
            assertTrue(vault.sealIfActive(payload, binding) { true })
            assertEquals("syt_atomic", vault.open(binding)?.session?.accessToken)
            assertEquals(opened.installationId, vault.open(binding)?.installationId)
            val entryFile = tempDir.resolve("session/vault-v2/" + RustSessionVault.accountName(binding.issuer) + RustSessionVault.ENTRY_SUFFIX)
            assertTrue(entryFile.isFile)
            assertFalse(java.io.File(entryFile.path + ".pending").exists())

            vault.wipe()
            assertFalse(entryFile.exists())
            assertNull(vault.open(binding)?.session)

            // Key destruction failure during wipe must surface TokenStoreException ("not wiped"), never be swallowed.
            keys.failDestroy = true
            assertThrows(TokenStoreException::class.java) { vault.wipe() }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun coreRequesterAdmitsPaginationQueryPutAndDeleteAndRefusesInjectionBeforeTokenFetch() {
        WireFixture(reply = { req ->
            when (req.method) {
                "PUT", "DELETE" -> WireReply(status = 204, body = ByteArray(0), headers = emptyList())
                else -> WireReply(status = 200, body = """{"data":[],"has_more":false,"next_cursor":null}""".toByteArray())
            }
        }).use { wire ->
            val tokens = FakeTokens()
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val getReply = requester.get(
                    path = "/api/v1/notifications",
                    query = listOf("limit" to "50", "cursor" to "sig_v1:1tGabc:token-01"),
                ) { it.code }
                assertEquals(CoreReply.Answered(200), getReply)
                assertEquals("/api/v1/notifications?limit=50&cursor=sig_v1%3A1tGabc%3Atoken-01", wire.requests.last().target)

                val putReply = requester.put("/api/v1/resource", """{"ok":true}""".toByteArray()) { it.code }
                assertEquals(CoreReply.Answered(204), putReply)
                assertEquals("PUT", wire.requests.last().method)

                val delReply = requester.delete("/api/v1/resource") { it.code }
                assertEquals(CoreReply.Answered(204), delReply)
                assertEquals("DELETE", wire.requests.last().method)
            }

            // Invalid queries must fail closed before requesting any access token.
            val badQueries = listOf(
                listOf("unknown" to "1"),
                listOf("limit" to "0"),
                listOf("limit" to "201"),
                listOf("limit" to "05"),
                listOf("limit" to "10", "limit" to "20"),
                listOf("cursor" to "abc&admin=1"),
                listOf("cursor" to "abc#frag"),
            )
            for (badQuery in badQueries) {
                val guardedTokens = FakeTokens()
                val beforeCount = wire.requests.size
                CoreRequester("https://core.test", guardedTokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                    val reply = requester.get("/api/v1/notifications", badQuery) { it.code }
                    assertEquals(CoreReply.PathRefused, reply)
                }
                assertEquals(0, guardedTokens.requested.get())
                assertEquals(beforeCount, wire.requests.size)
            }
        }
    }

    @Test
    fun timelineReducerPreservesOptimisticUiKeyVerifiesEditSenderAndHandlesReactionsAndRedactions() {
        val reducer = MatrixTimelineReducer("@alice:atelier.matrix.kodera.io")

        val optimistic = reducer.enqueueOptimisticSend(
            transactionId = txn1,
            body = "Bonjour l'équipe",
            nowMs = 1_700_000_000_000L,
        )
        assertEquals("txn:$txn1", optimistic.key)
        assertEquals(MatrixDeliveryStatus.SENDING, reducer.messages().first().deliveryStatus)

        reducer.markOptimisticFailed(txn1)
        assertEquals(MatrixDeliveryStatus.FAILED, reducer.messages().first().deliveryStatus)

        reducer.markOptimisticRetrying(txn1)
        assertEquals(MatrixDeliveryStatus.SENDING, reducer.messages().first().deliveryStatus)

        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$msg1",
                    sender = "@alice:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_100L,
                    msgtype = "m.text",
                    body = "Bonjour l'équipe",
                    transactionId = txn1,
                ),
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$msg2",
                    sender = "@bob:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_200L,
                    msgtype = "m.text",
                    body = "> <@alice:atelier.matrix.kodera.io> Bonjour l'équipe\n\nPrêt pour la revue",
                    replyToEventId = "\$msg1",
                ),
            )
        )
        val afterSync = reducer.messages()
        assertEquals(2, afterSync.size)
        assertEquals("txn:$txn1", afterSync[0].key)
        assertEquals("\$msg1", afterSync[0].eventId)
        assertEquals(MatrixDeliveryStatus.SENT, afterSync[0].deliveryStatus)
        assertEquals("Prêt pour la revue", afterSync[1].body)
        assertEquals("alice", afterSync[1].replyPreview?.sender)

        // Spoofed edit from Mallory is ignored; genuine edit from Alice succeeds.
        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$spoof",
                    sender = "@mallory:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_300L,
                    msgtype = "m.text",
                    body = "* Spoofed",
                    newContentBody = "Spoofed",
                    relationType = "m.replace",
                    relatesToEventId = "\$msg1",
                ),
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$edit1",
                    sender = "@alice:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_400L,
                    msgtype = "m.text",
                    body = "* Bonjour l'équipe (mis à jour)",
                    newContentBody = "Bonjour l'équipe (mis à jour)",
                    relationType = "m.replace",
                    relatesToEventId = "\$msg1",
                ),
            )
        )
        assertEquals("Bonjour l'équipe (mis à jour)", reducer.messages()[0].body)
        assertTrue(reducer.messages()[0].isEdited)

        // Reactions + redactions.
        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.reaction",
                    eventId = "\$react1",
                    sender = "@alice:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_500L,
                    relationType = "m.annotation",
                    relatesToEventId = "\$msg1",
                    reactionKey = "🚀",
                ),
                MatrixRawTimelineEvent(
                    type = "m.reaction",
                    eventId = "\$reactBad",
                    sender = "@bob:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_501L,
                    relationType = "m.annotation",
                    relatesToEventId = "\$msg1",
                    reactionKey = "🚀🔥",
                ),
            )
        )
        assertEquals(1, reducer.messages()[0].reactions.size)
        assertEquals("🚀", reducer.messages()[0].reactions[0].key)
        assertTrue(reducer.messages()[0].reactions[0].isSelectedByMe)

        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.redaction",
                    eventId = "\$redactMsg1",
                    sender = "@alice:atelier.matrix.kodera.io",
                    originServerTs = 1_700_000_000_600L,
                    redactsEventId = "\$msg1",
                )
            )
        )
        assertTrue(reducer.messages()[0].isRedacted)
        assertEquals("", reducer.messages()[0].body)
        assertTrue(reducer.messages()[0].reactions.isEmpty())
    }

    @Test
    fun matrixRoomClientAndPushWakeupCoordinatorEndToEnd() {
        val fileBytes = "rapport-kodera".toByteArray(Charsets.UTF_8)
        val expectedSha = MatrixRoomClient.sha256LowercaseHex(fileBytes)

        val matrixRequests = CopyOnWriteArrayList<Request>()
        var wellKnownStatus = 200

        val matrixInterceptor = Interceptor { chain ->
            val req = chain.request()
            matrixRequests += req
            val path = req.url.encodedPath
            val (code, bodyJson) = when {
                path == "/.well-known/matrix/client" -> {
                    if (wellKnownStatus == 200) {
                        200 to """{"m.homeserver":{"base_url":"https://hs.atelier.matrix.kodera.io/"}}"""
                    } else {
                        404 to "{}"
                    }
                }
                path.startsWith("/_matrix/client/v3/directory/room/") -> {
                    200 to """{"room_id":"$roomId"}"""
                }
                path == "/_matrix/client/v3/sync" -> {
                    200 to """
                        {
                          "next_batch": "s72_99",
                          "rooms": {
                            "join": {
                              "$roomId": {
                                "state": {"events": []},
                                "timeline": {
                                  "events": [
                                    {
                                      "type": "m.room.message",
                                      "event_id": "${'$'}ev1",
                                      "sender": "@alice:atelier.matrix.kodera.io",
                                      "origin_server_ts": 1700000000000,
                                      "content": { "msgtype": "m.text", "body": "Salut" }
                                    }
                                  ]
                                }
                              }
                            }
                          }
                        }
                    """.trimIndent()
                }
                path == "/put-object-01" -> {
                    200 to ""
                }
                path.contains("/send/m.room.message/") -> {
                    200 to """{"event_id":"${'$'}sentWithAttachment"}"""
                }
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        WireFixture(reply = { req ->
            when {
                req.method == "POST" && req.target.endsWith("/workspace/attachments/uploads") -> {
                    WireReply(
                        status = 201,
                        body = """
                            {
                              "attachmentId": "$attachmentId",
                              "uploadUrl": "https://storage.kodera.io/put-object-01",
                              "method": "PUT",
                              "headers": { "Content-Type": "text/plain" },
                              "expiresAt": "2026-12-01T00:00:00Z"
                            }
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                    )
                }
                req.method == "POST" && req.target.endsWith("/workspace/attachments/$attachmentId/complete") -> {
                    WireReply(
                        status = 200,
                        body = """
                            {
                              "id": "$attachmentId",
                              "filename": "notes.txt",
                              "contentType": "text/plain",
                              "sizeBytes": ${fileBytes.size},
                              "sha256": "$expectedSha",
                              "downloadUrl": "https://storage.kodera.io/get-object-01",
                              "expiresAt": "2026-12-01T00:05:00Z",
                              "disposition": "attachment"
                            }
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                    )
                }
                req.method == "PUT" && req.target.startsWith("/api/v1/push/") -> {
                    WireReply(status = 204, body = ByteArray(0), headers = emptyList())
                }
                req.method == "DELETE" && req.target.startsWith("/api/v1/push/") -> {
                    WireReply(status = 204, body = ByteArray(0), headers = emptyList())
                }
                req.method == "GET" && req.target.startsWith("/api/v1/notifications") -> {
                    WireReply(
                        status = 200,
                        body = """
                            {
                              "data": [
                                {
                                  "id": "01935800-0000-7000-8000-000000000401",
                                  "kind": "mention",
                                  "resourceId": "$channelId",
                                  "createdAt": "2026-11-23T00:00:00Z",
                                  "readAt": null
                                }
                              ],
                              "has_more": false,
                              "next_cursor": null
                            }
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                    )
                }
                else -> WireReply(status = 404, body = "{}".toByteArray())
            }
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, matrixInterceptor).use { matrixClient ->
                    // 1. Discovery 200 + 404 fallback.
                    assertEquals(
                        "https://hs.atelier.matrix.kodera.io",
                        matrixClient.discoverHomeserverOrigin("atelier", "matrix.kodera.io"),
                    )
                    wellKnownStatus = 404
                    val fallbackOrigin = matrixClient.discoverHomeserverOrigin("atelier", "matrix.kodera.io")
                    assertEquals("https://atelier.matrix.kodera.io", fallbackOrigin)

                    // 2. Canonical alias resolution + bounded /sync.
                    val resolved = matrixClient.resolveChannelRoomId(
                        homeserverOrigin = fallbackOrigin,
                        matrixAccessToken = "mtx_tok_01",
                        channelId = channelId,
                        serverName = "atelier.matrix.kodera.io",
                    )
                    assertEquals(roomId, resolved.rawValue)

                    matrixClient.bindChannelSecurity(orgId, channelId, fallbackOrigin, roomId, false)
                    val syncBatch = matrixClient.sync(fallbackOrigin, "mtx_tok_01", roomId = roomId)
                    assertEquals("s72_99", syncBatch.nextBatch)
                    assertEquals(1, syncBatch.roomEvents[roomId]?.size)

                    // 3. 3-step attachment upload + message send.
                    val ref = matrixClient.uploadChannelAttachment(
                        organisationId = orgId,
                        channelId = channelId,
                        payload = AttachmentUploadPayload("notes.txt", AttachmentMimeType.PLAIN_TEXT, fileBytes),
                    )
                    assertEquals(attachmentId, ref.id)

                    val putStorageReq = matrixRequests.first { it.url.encodedPath == "/put-object-01" }
                    assertNull("Presigned PUT must never leak Authorization", putStorageReq.header("Authorization"))
                    assertNotNull(wire.requests.first().headers["idempotency-key"])

                    val sentId = matrixClient.sendTextMessage(
                        homeserverOrigin = fallbackOrigin,
                        matrixAccessToken = "mtx_tok_01",
                        roomId = roomId,
                        transactionId = txn2,
                        body = "",
                        attachments = listOf(ref),
                    )
                    assertEquals("\$sentWithAttachment", sentId)
                }

                // 4. PushWakeupCoordinator: register with an explicit Android platform, reject cleartext, catch-up, revoke on signOut.
                val wakeupCoordinator = PushWakeupCoordinator(requester)
                wakeupCoordinator.registerDeviceWakeup(
                    deviceId = deviceId,
                    endpoint = "https://push.kodera.io/w/device-42",
                    p256dh = "A".repeat(87),
                    auth = "B".repeat(22),
                )
                val putPushObj = StrictJson.parse(wire.requests.last().body).objectValue()
                assertEquals(setOf("endpoint", "p256dh", "auth", "platform"), putPushObj.keys)
                assertFalse(putPushObj.containsKey("surface"))
                assertEquals("android", (putPushObj["platform"] as JsonValue.StringValue).value)
                val registrationsBefore = wire.requests.size
                wakeupCoordinator.registerDeviceWakeup(deviceId, "https://push.kodera.io/device-01", "A".repeat(87), "B".repeat(22))
                assertEquals(registrationsBefore + 1, wire.requests.size)


                val beforeRejectCount = wire.requests.size
                val leaky = """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"$orgId","body":"secret"}"""
                    .toByteArray(Charsets.UTF_8)
                val rejected = assertThrows(PushWakeupException::class.java) {
                    wakeupCoordinator.handleIncomingWakeup(leaky, expectedOrganisationId = orgId)
                }
                assertEquals(PushWakeupError.PAYLOAD_REJECTED, rejected.reason)

                val nestedTransportLeaky =
                    """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"$orgId","sync_hint":"sync_v1_42","transport":{"body":"secret"}}"""
                        .toByteArray(Charsets.UTF_8)
                val rejectedNested = assertThrows(PushWakeupException::class.java) {
                    wakeupCoordinator.handleIncomingWakeup(nestedTransportLeaky, expectedOrganisationId = orgId)
                }
                assertEquals(PushWakeupError.PAYLOAD_REJECTED, rejectedNested.reason)
                assertEquals("transport.body", rejectedNested.detail)
                assertEquals(beforeRejectCount, wire.requests.size)

                val catchUpCalls = AtomicInteger()
                val validWakeup =
                    """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"$orgId","sync_hint":"sync_v1_42"}"""
                        .toByteArray(Charsets.UTF_8)
                val page = wakeupCoordinator.handleIncomingWakeup(
                    rawPayload = validWakeup,
                    expectedOrganisationId = orgId,
                    inboxLimit = 25,
                ) {
                    catchUpCalls.incrementAndGet()
                }
                assertEquals(1, page.items.size)
                assertEquals(InboxNotificationKind.MENTION, page.items.first().kind)
                assertEquals(1, catchUpCalls.get())

                wakeupCoordinator.revokeOnSignOut(deviceId)
                assertEquals("DELETE", wire.requests.last().method)
            }
        }
    }

    @Test
    fun matrixSsoUsesVerifiedAppLinkAndRoundTripsSingleUseGrant() {
        val request = MatrixRoomClient.buildSsoRedirectRequest(
            homeserverOrigin = "https://atelier.kodera.io",
            explicitState = "fixed_state_0123456789abcdef",
            loopback = LoopbackPolicy.REFUSE,
        )
        assertEquals("https://app.kodera.io/espace/callback/android", MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI)
        assertEquals("https://app.kodera.io/espace/callback/android?state=${request.state}", request.callbackUri)
        assertEquals(request.callbackUri, java.net.URLDecoder.decode(
            java.net.URI(request.ssoRedirectUrl).rawQuery.removePrefix("redirectUrl="), Charsets.UTF_8,
        ))
        val grant = MatrixRoomClient.consumeSsoCallbackUri("${request.callbackUri}&loginToken=single-use%2Bgrant", request.state)
        assertEquals("single-use+grant", grant.loginToken)
        assertEquals(MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI, grant.redactedCallbackUri)
        assertFalse(grant.redactedCallbackUri.contains("single-use"))
        assertFalse(grant.redactedCallbackUri.contains(request.state))
    }

    @Test
    fun matrixSsoReplacesStaleCredentialsPreservesOtherQueryItemsAndGeneratesState() {
        val base = MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI
        val request = MatrixRoomClient.buildSsoRedirectRequest(
            "https://atelier.kodera.io", "$base?keep=one%20two&state=stale&loginToken=stale",
            loopback = LoopbackPolicy.REFUSE,
        )
        assertTrue(request.state.matches(Regex("[0-9a-f]{64}")))
        assertEquals("$base?keep=one%20two&state=${request.state}", request.callbackUri)
        val grant = MatrixRoomClient.consumeSsoCallbackUri("${request.callbackUri}&loginToken=single-use", request.state)
        assertEquals("$base?keep=one%20two", grant.redactedCallbackUri)
        val another = MatrixRoomClient.buildSsoRedirectRequest("https://atelier.kodera.io", loopback = LoopbackPolicy.REFUSE)
        assertNotEquals(request.state, another.state)
    }

    @Test
    fun matrixSsoRejectsUnregisteredCallbackDestinations() {
        val state = "fixed_state_0123456789abcdef"
        for (base in listOf(
            "https://app.kodera.io/oauth2redirect", "https://app.kodera.io/espace/callback",
            "https://chat.example.org/espace/callback/android",
            "https://app.kodera.io/espace/callback/android#fragment", "https://user@app.kodera.io/espace/callback/android",
            "https://app.kodera.io/espace/callback/android/", "https://app.kodera.io/espace/%63allback/android",
            "https://app.kodera.io:443/espace/callback/android", "https://localhost/espace/callback/android",
            "https://app.kodera.io.evil.test/espace/callback/android", "io.kodera.app:/oauth2redirect",
            "http://app.kodera.io/oauth2redirect", "other.app:/oauth2redirect",
            "io.kodera.app://host/oauth2redirect", "io.kodera.app:///oauth2redirect",
            "io.kodera.app://user@host/oauth2redirect", "io.kodera.app:/oauth2redirect#fragment",
            "io.kodera.app:/other", "io.kodera.app:/%6fauth2redirect",
            "io.kodera.app:/oauth2redirect-extra", "io.kodera.app:oauth2redirect",
        )) {
            assertEquals(base, MatrixClientError.INVALID_INPUT, assertThrows(MatrixClientException::class.java) {
                MatrixRoomClient.buildSsoRedirectRequest("https://atelier.kodera.io", base, state, LoopbackPolicy.REFUSE)
            }.reason)
            assertEquals(base, MatrixClientError.PROTOCOL_VIOLATION, assertThrows(MatrixClientException::class.java) {
                MatrixRoomClient.consumeSsoCallbackUri("$base?state=$state&loginToken=single-use", state)
            }.reason)
        }
    }

    @Test
    fun matrixSsoRejectsFragmentsAfterTheQuery() {
        val state = "fixed_state_0123456789abcdef"
        for (fragment in listOf("#fragment", "#")) {
            val callback = "${MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI}?state=$state&loginToken=single-use$fragment"
            assertEquals(MatrixClientError.PROTOCOL_VIOLATION, assertThrows(MatrixClientException::class.java) {
                MatrixRoomClient.consumeSsoCallbackUri(callback, state)
            }.reason)
        }
    }

    @Test
    fun matrixSsoAllowsTheLocalSchemeOnlyWithDevelopmentPolicy() {
        val request = MatrixRoomClient.buildSsoRedirectRequest(
            "http://localhost:8008", SignInConfiguration.REDIRECT_URI,
            loopback = LoopbackPolicy.ADMIT_FOR_DEVELOPMENT,
        )
        val callback = "${request.callbackUri}&loginToken=single-use"
        val grant = MatrixRoomClient.consumeSsoCallbackUri(callback, request.state, LoopbackPolicy.ADMIT_FOR_DEVELOPMENT)
        assertEquals(SignInConfiguration.REDIRECT_URI, grant.redactedCallbackUri)
        assertThrows(MatrixClientException::class.java) {
            MatrixRoomClient.consumeSsoCallbackUri(callback, request.state, LoopbackPolicy.REFUSE)
        }
        // Debug admission does not widen HTTPS host/path validation.
        assertThrows(MatrixClientException::class.java) {
            MatrixRoomClient.buildSsoRedirectRequest("http://localhost:8008", "https://evil.test/espace/callback/android",
                loopback = LoopbackPolicy.ADMIT_FOR_DEVELOPMENT)
        }
    }

    @Test
    fun matrixSsoRejectsMissingMismatchedStateAndMissingOrInvalidGrant() {
        val state = "fixed_state_0123456789abcdef"
        for (query in listOf(
            "state=wrong_state_0123456789abcdef&loginToken=single-use", "loginToken=single-use",
            "state=$state", "state=$state&loginToken=", "state=$state&loginToken=bad%0Agrant",
            "state=$state&state=$state&loginToken=single-use", "state=$state&loginToken=one&loginToken=two",
        )) {
            assertEquals(MatrixClientError.FORBIDDEN, assertThrows(MatrixClientException::class.java) {
                MatrixRoomClient.consumeSsoCallbackUri("${MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI}?$query", state)
            }.reason)
        }
    }

    @Test
    fun editRedactionRecomputesPriorBodyPrunesReactionsHandlesLimitedGapAndFencesOidcLogin() {
        val reducer = MatrixTimelineReducer("@alice:atelier.kodera.io")

        // 1. Edit chain: orig -> edit1 -> edit2; redacting edit2 restores edit1; redacting edit1 restores orig.
        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$orig",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 1_000L,
                    msgtype = "m.text",
                    body = "Version originale",
                ),
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$edit1",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 1_100L,
                    msgtype = "m.text",
                    body = "* Version 1",
                    newContentBody = "Version 1",
                    relationType = "m.replace",
                    relatesToEventId = "\$orig",
                ),
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$edit2",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 1_200L,
                    msgtype = "m.text",
                    body = "* Version 2",
                    newContentBody = "Version 2",
                    relationType = "m.replace",
                    relatesToEventId = "\$orig",
                ),
            )
        )
        assertEquals("Version 2", reducer.messages().first().body)
        assertTrue(reducer.messages().first().isEdited)

        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.redaction",
                    eventId = "\$redEdit2",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 1_300L,
                    redactsEventId = "\$edit2",
                )
            )
        )
        assertEquals("Version 1", reducer.messages().first().body)
        assertTrue(reducer.messages().first().isEdited)

        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.redaction",
                    eventId = "\$redEdit1",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 1_400L,
                    redactsEventId = "\$edit1",
                )
            )
        )
        assertEquals("Version originale", reducer.messages().first().body)
        assertFalse(reducer.messages().first().isEdited)

        // 2. Reaction eviction pruning + 512 orphan cap.
        reducer.applyEvents(
            listOf(
                MatrixRawTimelineEvent(
                    type = "m.reaction",
                    eventId = "\$reactOrig",
                    sender = "@bob:atelier.kodera.io",
                    originServerTs = 1_500L,
                    relationType = "m.annotation",
                    relatesToEventId = "\$orig",
                    reactionKey = "👍",
                )
            )
        )
        assertEquals(1, reducer.trackedReactionCount)
        reducer.applyEvents(
            (1..255).map { idx ->
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$m$idx",
                    sender = "@bob:atelier.kodera.io",
                    originServerTs = 2_000L + idx,
                    msgtype = "m.text",
                    body = "Msg $idx",
                )
            }
        )
        assertEquals(MatrixTimelineReducer.MAX_TIMELINE_MESSAGES, reducer.messages().size)
        assertEquals(0, reducer.trackedReactionCount)

        reducer.applyEvents(
            (1..600).map { idx ->
                MatrixRawTimelineEvent(
                    type = "m.reaction",
                    eventId = "\$orphan$idx",
                    sender = "@bob:atelier.kodera.io",
                    originServerTs = 5_000L + idx,
                    relationType = "m.annotation",
                    relatesToEventId = "\$futureEvent",
                    reactionKey = "🎉",
                )
            }
        )
        assertEquals(MatrixTimelineReducer.MAX_TRACKED_REACTIONS, reducer.trackedReactionCount)

        // 3. Limited == true gap reset keeps failed optimistic message while replacing stale pre-gap synced messages.
        reducer.enqueueOptimisticSend(transactionId = txn1, body = "Brouillon local", nowMs = 9_000L)
        reducer.markOptimisticFailed(txn1)
        reducer.applySyncDelta(
            MatrixRoomSyncDelta(
                events = listOf(
                    MatrixRawTimelineEvent(
                        type = "m.room.message",
                        eventId = "\$postGap",
                        sender = "@bob:atelier.kodera.io",
                        originServerTs = 9_500L,
                        msgtype = "m.text",
                        body = "Après coupure",
                    )
                ),
                limited = true,
                prevBatch = "p_gap_1",
            ),
            backfilledEvents = listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$backfill1",
                    sender = "@alice:atelier.kodera.io",
                    originServerTs = 9_400L,
                    msgtype = "m.text",
                    body = "Historique récupéré",
                )
            ),
        )
        assertEquals(listOf("Historique récupéré", "Après coupure", "Brouillon local"), reducer.messages().map { it.body })
        assertEquals(MatrixDeliveryStatus.FAILED, reducer.messages().last().deliveryStatus)

        // 4. SessionFence + Synapse OIDC SSO (`m.login.token`) + OIDC `sub` != MemberProfile.id + vault lock + logout.
        val fence = SessionFence()
        val memberProfilePersonId = "11111111-2222-4333-8444-555555555555"
        val oidcSub = "oidc-sub-77777777-8888-4999-8000-aaaaaaaaaaaa"
        var returnMismatchedPersonIdNextLogin = true
        var lastLoginRequestBody = ""
        val logoutAuthHeaders = CopyOnWriteArrayList<String>()
        var storedVaultBytes: ByteArray? = null
        val matrixHits = CopyOnWriteArrayList<String>()
        var messagesUnauthorizedOnce = true

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            matrixHits += path
            val (code, json) = when {
                path == "/.well-known/matrix/client" -> 404 to "{}"
                path == "/_matrix/client/v3/login" -> {
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    lastLoginRequestBody = buf.readUtf8()
                    if (returnMismatchedPersonIdNextLogin) {
                        returnMismatchedPersonIdNextLogin = false
                        200 to """{"user_id":"@$memberProfilePersonId:atelier.kodera.io","access_token":"mtx_leaked_bad","refresh_token":"mtx_ref_bad","device_id":"$deviceId"}"""
                    } else {
                        200 to """{"user_id":"@$oidcSub:atelier.kodera.io","access_token":"mtx_live_1","refresh_token":"mtx_ref_1","device_id":"$deviceId"}"""
                    }
                }
                path.startsWith("/_matrix/client/v3/directory/room/") -> 200 to
                    """{"room_id":"!roomAlpha:atelier.kodera.io"}"""
                path.endsWith("/join") -> 200 to """{"room_id":"!roomAlpha:atelier.kodera.io"}"""
                path == "/_matrix/client/v3/sync" -> 200 to """
                    {
                      "next_batch": "s_next_2",
                      "rooms": {
                        "join": {
                          "!roomAlpha:atelier.kodera.io": {
                            "timeline": { "limited": true, "prev_batch": "s_prev_1", "events": [] }
                          }
                        }
                      }
                    }
                """.trimIndent()
                path.endsWith("/messages") -> {
                    if (messagesUnauthorizedOnce) {
                        messagesUnauthorizedOnce = false
                        401 to """{"errcode":"M_UNKNOWN_TOKEN"}"""
                    } else {
                        200 to """{"chunk":[]}"""
                    }
                }
                path == "/_matrix/client/v3/refresh" -> 200 to
                    """{"access_token":"mtx_live_2","refresh_token":"mtx_ref_2"}"""
                path == "/_matrix/client/v3/logout" -> {
                    logoutAuthHeaders += (req.header("Authorization") ?: "")
                    200 to "{}"
                }
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(json.toResponseBody("application/json".toMediaType()))
                .build()
        }

        WireFixture(reply = { WireReply(status = 200, body = """{"organisation_id":"00000000-0000-4000-8000-000000000001","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"00000000-0000-4000-8000-000000000020","categories":[],"uncategorised_channels":[{"id":"00000000-0000-4000-8000-000000000010","kind":"text","name":"general","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","isConfidential":false}]}""".toByteArray()) }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                assertEquals("kodera.io", MatrixRoomClient.deriveMatrixDomain("https://api.kodera.io", LoopbackPolicy.REFUSE))
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, interceptor, fence = fence).use { client ->
                    // Mismatched `@<memberProfilePersonId>:...` MUST immediately call `/_matrix/client/v3/logout` and refuse!
                    val mismatchErr = assertThrows(MatrixClientException::class.java) {
                        client.authenticateWithSso(
                            homeserverOrigin = "https://atelier.kodera.io",
                            serverName = "atelier.kodera.io",
                            deviceId = deviceId,
                            expectedSubject = oidcSub,
                            ssoAuthorizer = { req ->
                                MatrixRoomClient.consumeSsoCallbackUri(
                                    "${req.callbackUri}&loginToken=sso_tok_bad",
                                    req.state,
                                )
                            },
                        )
                    }
                    assertEquals(MatrixClientError.FORBIDDEN, mismatchErr.reason)
                    assertEquals(listOf("Bearer mtx_leaked_bad"), logoutAuthHeaders.toList())

                    val transientForegroundSyncFence = SessionFence()
                    val transport = MatrixChannelConversationTransport(
                        roomClient = client,
                        organisationId = orgId,
                        organisationSlug = "atelier",
                        matrixDomain = "kodera.io",
                        vaultDeviceId = deviceId,
                        initialExpectedSubject = oidcSub,
                        expectedSubjectProvider = { oidcSub },
                        ssoAuthorizer = { req ->
                            // Simulate Activity backgrounding when the SSO Custom Tab launches,
                            // which invalidates the foreground `/sync` cycle fence while keeping `fence` active.
                            transientForegroundSyncFence.invalidate()
                            MatrixRoomClient.consumeSsoCallbackUri(
                                "${req.callbackUri}&loginToken=sso_tok_valid_01",
                                req.state,
                            )
                        },
                        loadVault = { _, _ -> storedVaultBytes },
                        saveVault = { _, _, bytes ->
                            storedVaultBytes = bytes
                            true
                        },
                    )
                    val boot = transport.bootstrapRoom(orgId, channelId, transientForegroundSyncFence)
                    assertTrue(transientForegroundSyncFence.isInvalidated)
                    assertTrue(lastLoginRequestBody.contains(""""type":"m.login.token""""))
                    assertTrue(lastLoginRequestBody.contains(""""token":"sso_tok_valid_01""""))
                    assertTrue(lastLoginRequestBody.contains(""""refresh_token":true"""))
                    assertEquals("!roomAlpha:atelier.kodera.io", boot.roomId)
                    assertEquals(true, boot.initialBatch.roomDeltas["!roomAlpha:atelier.kodera.io"]?.limited)
                    assertEquals("s_prev_1", boot.initialBatch.roomDeltas["!roomAlpha:atelier.kodera.io"]?.prevBatch)
                    assertEquals("@$oidcSub:atelier.kodera.io", transport.ownUserId)
                    assertNotNull(storedVaultBytes)

                    val backfilled = transport.backfillRoomMessages("!roomAlpha:atelier.kodera.io", "s_prev_1", 10)
                    assertTrue(backfilled.isEmpty())
                    assertTrue(matrixHits.contains("/_matrix/client/v3/refresh"))

                    assertTrue(transport.logoutIfAuthenticated())
                    assertEquals(listOf("Bearer mtx_leaked_bad", "Bearer mtx_live_2"), logoutAuthHeaders.toList())

                    val hitsBeforeFence = matrixHits.size
                    fence.invalidate()
                    val fencedErr = assertThrows(MatrixClientException::class.java) {
                        client.sync("https://atelier.kodera.io", "mtx_live_2", roomId = roomId)
                    }
                    assertEquals(MatrixClientError.SIGNED_OUT, fencedErr.reason)
                    assertEquals(hitsBeforeFence, matrixHits.size)
                }
            }
        }

        // 5. Regression (Item 4): Concurrent `sealIfActive` vs `retireAndWipe` never recreates a wiped vault.
        val tempVaultDir = java.nio.file.Files.createTempDirectory("kodera-vault-race").toFile()
        try {
            repeat(25) { round ->
                val roundDir = java.io.File(tempVaultDir, "round-$round")
                val vault = VaultTestKeys().vault(roundDir)
                val binding = VaultTestKeys.binding(orgId, deviceId)
                val vaultFiles = java.io.File(roundDir, "session/vault-v2")
                val raceFence = SessionFence()
                val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
                val tasks = ArrayList<java.util.concurrent.Future<*>>()
                val sampleBytes = VaultTestKeys.persisted(binding, "mtx_race")
                repeat(16) {
                    tasks += pool.submit {
                        runCatching {
                            vault.sealIfActive(sampleBytes, binding) { !raceFence.isInvalidated }
                        }
                    }
                }
                tasks += pool.submit {
                    vault.retireAndWipe { raceFence.invalidate() }
                }
                repeat(16) {
                    tasks += pool.submit {
                        runCatching {
                            vault.sealIfActive(sampleBytes, binding) { !raceFence.isInvalidated }
                        }
                    }
                }
                tasks.forEach { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
                pool.shutdownNow()
                assertTrue(raceFence.isInvalidated)
                assertTrue("Vault entry must never remain after retireAndWipe: ${vaultFiles.list()?.toList()}", vaultFiles.list().isNullOrEmpty())
                assertEquals(null, vault.open(binding) { !raceFence.isInvalidated })
            }
        } finally {
            tempVaultDir.deleteRecursively()
        }
    }

    @Test
    fun pushWakeupInboxAcceptsReminderAndSkipsUnknownFutureKinds() {
        val validBody = """
            {
              "data": [
                {
                  "id": "01935800-0000-7000-8000-000000000411",
                  "kind": "reminder",
                  "resourceId": "$channelId",
                  "createdAt": "2026-12-18T10:00:00Z",
                  "readAt": null
                },
                {
                  "id": "01935800-0000-7000-8000-000000000412",
                  "kind": "future_kind_v2",
                  "resourceId": "$channelId",
                  "createdAt": "2026-12-18T10:01:00Z",
                  "readAt": null
                }
              ],
              "has_more": false,
              "next_cursor": null
            }
        """.trimIndent()
        val malformedFutureBody = """
            {
              "data": [
                {
                  "id": "01935800-0000-7000-8000-000000000413",
                  "kind": "future_kind_v2",
                  "resourceId": "not-a-uuid",
                  "createdAt": "2026-12-18T10:02:00Z",
                  "readAt": null
                }
              ],
              "has_more": false,
              "next_cursor": null
            }
        """.trimIndent()
        var currentBody = validBody
        WireFixture(reply = { _ ->
            WireReply(status = 200, body = currentBody.toByteArray(Charsets.UTF_8))
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val coordinator = PushWakeupCoordinator(requester)
                val page = coordinator.fetchNotificationInbox(limit = 20)
                assertEquals(1, page.items.size)
                assertEquals(InboxNotificationKind.REMINDER, page.items.first().kind)
                assertEquals("01935800-0000-7000-8000-000000000411", page.items.first().id)

                currentBody = malformedFutureBody
                val err = assertThrows(PushWakeupException::class.java) {
                    coordinator.fetchNotificationInbox(limit = 20)
                }
                assertEquals(PushWakeupError.PROTOCOL_VIOLATION, err.reason)
            }
        }
    }
}
