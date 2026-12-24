package io.kodera.android.client

import com.google.gson.JsonParser
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileParityClientTests {
    private val orgId = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private val wsId = "0192f3a4-5b6c-7d8e-9f01-23456789abcd"
    private val channelId = "0192f3a4-5b6c-7d8e-9f01-23456789abcf"
    private val attachmentId = "01943f15-1111-7222-8333-123456789abc"
    private val inviteLinkId = "01943f15-2222-7222-8333-123456789abc"
    private val orgInviteId = "01943f15-3333-7222-8333-123456789abc"
    private val memberId = "01943f15-4444-7222-8333-123456789abc"
    private val hsOrigin = "https://acme.kodera.test"
    private val matrixToken = "syt_test_token_12345"
    private val jsonHeaders = listOf("Content-Type" to "application/json", "Cache-Control" to "no-store")

    // ── B3: Capabilities ──────────────────────────────────────────────────

    @Test
    fun workspaceCapabilitiesPersistAllServerFlagsAndDefaultFailClosed() {
        val fullJson = """{
            "organisation_id":"$orgId","state":"initialised",
            "setup":{"state":"ready","reason":null},"can_initialise":false,"id":"$wsId",
            "allow_member_channel_creation":true,"allow_member_invites":true,"allow_link_previews":true,
            "default_ui_mode":"simple","default_channel_id":"$channelId",
            "display_name":"Samourai","logo_url":"https://cdn.kodera.test/logo.png",
            "can_invite":true,"can_create_channel":true,"can_manage_workspace":true,
            "categories":[],
            "uncategorised_channels":[{"id":"$channelId","kind":"text","name":"General","template_key":"general",
                "topic":"","lifecycle":"active","room_state":"ready","is_confidential":false,"can_invite":true}]
        }""".toByteArray(Charsets.UTF_8)
        val full = CoreWorkspaceClient.decode(fullJson, orgId)
        assertTrue(full.allowMemberChannelCreation)
        assertTrue(full.allowMemberInvites)
        assertTrue(full.allowLinkPreviews)
        assertEquals("simple", full.defaultUiMode)
        assertEquals(channelId, full.defaultChannelId)
        assertEquals("Samourai", full.displayName)
        assertEquals("https://cdn.kodera.test/logo.png", full.logoUrl)
        assertTrue(full.effectiveCanInvite)
        assertTrue(full.effectiveCanCreateChannel)
        assertTrue(full.effectiveCanManageWorkspace)
        assertTrue(full.uncategorisedChannels.first().effectiveCanInvite)

        val minimalJson = """{
            "organisation_id":"$orgId","state":"initialised",
            "setup":{"state":"ready","reason":null},"can_initialise":false,"id":"$wsId",
            "categories":[],
            "uncategorised_channels":[{"id":"$channelId","kind":"text","name":"General","template_key":null,
                "topic":"","lifecycle":"active","room_state":"ready"}]
        }""".toByteArray(Charsets.UTF_8)
        val minimal = CoreWorkspaceClient.decode(minimalJson, orgId)
        assertFalse(minimal.allowMemberChannelCreation)
        assertFalse(minimal.allowMemberInvites)
        assertFalse(minimal.allowLinkPreviews)
        assertNull(minimal.defaultUiMode)
        assertNull(minimal.defaultChannelId)
        assertFalse(minimal.effectiveCanInvite)
        assertFalse(minimal.effectiveCanCreateChannel)
        assertFalse(minimal.effectiveCanManageWorkspace)
        assertFalse(minimal.uncategorisedChannels.first().effectiveCanInvite)
    }

    @Test
    fun matrixFetchCapabilitiesParsesResponseAndFailsClosedWhenOmitted() {
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    assertEquals("GET", req.method)
                    assertTrue(req.url.endsWith("/_matrix/client/v3/capabilities"))
                    MatrixHttpReply(
                        200,
                        """{"capabilities":{"m.change_password":{"enabled":true},"m.room_versions":{"default":"11","available":{"11":"stable"}},"m.set_displayname":{"enabled":true}}}""".toByteArray(),
                    )
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val caps = client.fetchCapabilities(hsOrigin, matrixToken)
                    assertTrue(caps.changePasswordEnabled)
                    assertEquals("11", caps.defaultRoomVersion)
                    assertEquals("stable", caps.availableRoomVersions["11"])
                    assertTrue(caps.setDisplayNameEnabled)
                    assertFalse(caps.setAvatarUrlEnabled)
                }

                val emptyStub = MatrixHttpStub { MatrixHttpReply(200, "{}".toByteArray()) }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = emptyStub).use { client ->
                    val caps = client.fetchCapabilities(hsOrigin, matrixToken)
                    assertFalse(caps.changePasswordEnabled)
                    assertNull(caps.defaultRoomVersion)
                    assertFalse(caps.setDisplayNameEnabled)
                    assertFalse(caps.setAvatarUrlEnabled)
                }
            }
        }
    }

    // ── B5: Attachment download, cancel & DM roomId upload ────────────────

    @Test
    fun attachmentDownloadValidatesHttpsMandatorySha256RejectsRedirectsAndEnforcesByteCap() {
        val sampleBytes = "PNG_SAMPLE_CONTENT".toByteArray(Charsets.UTF_8)
        val sampleSha = MatrixRoomClient.sha256LowercaseHex(sampleBytes)
        var capturedAuthHeader: String? = "initial"
        var omitShaInResolve = false
        WireFixture { req ->
            val path = req.target.substringBefore('?')
            when {
                req.method == "GET" && path == "/api/v1/organisations/$orgId/workspace/attachments/$attachmentId" -> {
                    val shaField = if (omitShaInResolve) "" else ""","sha256":"$sampleSha""""
                    WireReply(
                        200,
                        """{"id":"$attachmentId","filename":"photo.png","contentType":"image/png","sizeBytes":${sampleBytes.size}$shaField,"downloadUrl":"https://storage.kodera.test/file/1","expiresAt":"2026-12-31T00:00:00Z","disposition":"inline"}""".toByteArray(),
                        jsonHeaders,
                    )
                }
                req.method == "DELETE" && path == "/api/v1/organisations/$orgId/workspace/attachments/$attachmentId" ->
                    WireReply(204, ByteArray(0))
                else -> WireReply(404, ByteArray(0))
            }
        }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    capturedAuthHeader = req.authorizationHeader
                    when (req.url) {
                        "https://storage.kodera.test/file/1" -> MatrixHttpReply(200, sampleBytes, mapOf("Content-Type" to "image/png"))
                        "https://storage.kodera.test/redirect" -> MatrixHttpReply(302, ByteArray(0), mapOf("Location" to "https://evil.test/steal"))
                        "https://storage.kodera.test/huge" -> MatrixHttpReply(200, ByteArray(256), mapOf("Content-Type" to "application/octet-stream"))
                        else -> MatrixHttpReply(404)
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val meta = client.resolveAttachmentDownload(orgId, attachmentId)
                    assertEquals("photo.png", meta.filename)
                    assertEquals(AttachmentMimeType.PNG, meta.contentType)
                    assertEquals(sampleSha, meta.sha256)
                    assertEquals("https://storage.kodera.test/file/1", meta.downloadUrl)

                    val bytes = client.downloadAttachmentBytes(meta.downloadUrl, expectedSha256 = meta.sha256, maxBytes = 1024)
                    assertArrayEquals(sampleBytes, bytes)
                    assertNull(capturedAuthHeader)

                    // Missing sha256 from Core resolve MUST fail closed as PROTOCOL_VIOLATION.
                    omitShaInResolve = true
                    val missingShaErr = assertThrows(MatrixClientException::class.java) {
                        client.resolveAttachmentDownload(orgId, attachmentId)
                    }
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, missingShaErr.reason)

                    // Blank or malformed expectedSha256 on download MUST fail closed.
                    val blankShaErr = assertThrows(MatrixClientException::class.java) {
                        client.downloadAttachmentBytes(meta.downloadUrl, expectedSha256 = "", maxBytes = 1024)
                    }
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, blankShaErr.reason)

                    val redirectErr = assertThrows(MatrixClientException::class.java) {
                        client.downloadAttachmentBytes("https://storage.kodera.test/redirect", expectedSha256 = sampleSha, maxBytes = 1024)
                    }
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, redirectErr.reason)

                    val capErr = assertThrows(MatrixClientException::class.java) {
                        client.downloadAttachmentBytes("https://storage.kodera.test/huge", expectedSha256 = sampleSha, maxBytes = 64)
                    }
                    assertEquals(MatrixClientError.PAYLOAD_TOO_LARGE, capErr.reason)

                    assertNull(MatrixRoomClient.safeDownloadUrl("http://storage.kodera.test/file/1", LoopbackPolicy.REFUSE))
                    assertNull(MatrixRoomClient.safeDownloadUrl("https://user:pass@storage.kodera.test/file/1", LoopbackPolicy.REFUSE))
                    assertNull(MatrixRoomClient.safeDownloadUrl("https://storage.kodera.test/file/1#frag", LoopbackPolicy.REFUSE))

                    client.cancelAttachmentUpload(orgId, attachmentId)
                }
            }
        }
    }

    @Test
    fun uploadRoomAttachmentEnforcesFailClosedSecurityAndCleansUpPendingTicketOnPutFailure() {
        val raw = "hello dm file".toByteArray(Charsets.UTF_8)
        val sha = MatrixRoomClient.sha256LowercaseHex(raw)
        var capturedCreateBody = ""
        var failPut = false
        val deletedIds = mutableListOf<String>()
        WireFixture { req ->
            val path = req.target.substringBefore('?')
            when {
                req.method == "POST" && path == "/api/v1/organisations/$orgId/workspace/attachments/uploads" -> {
                    capturedCreateBody = String(req.body, Charsets.UTF_8)
                    WireReply(
                        201,
                        """{"attachmentId":"$attachmentId","uploadUrl":"https://storage.kodera.test/put/1","method":"PUT","headers":{"Content-Type":"text/plain"},"expiresAt":"2026-12-31T00:00:00Z"}""".toByteArray(),
                        jsonHeaders,
                    )
                }
                req.method == "POST" && path == "/api/v1/organisations/$orgId/workspace/attachments/$attachmentId/complete" ->
                    WireReply(
                        200,
                        """{"id":"$attachmentId","filename":"note.txt","contentType":"text/plain","sizeBytes":${raw.size},"sha256":"$sha"}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "DELETE" && path == "/api/v1/organisations/$orgId/workspace/attachments/$attachmentId" -> {
                    deletedIds += attachmentId
                    WireReply(204, ByteArray(0))
                }
                else -> WireReply(404, ByteArray(0))
            }
        }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    when {
                        req.method == "GET" && req.url.contains("/_matrix/client/v3/sync?") ->
                            MatrixHttpReply(
                                200,
                                """{"next_batch":"s_plain","rooms":{"join":{"!dmroom1:acme.kodera.test":{"state":{"events":[]},"timeline":{"events":[]}}}}}""".toByteArray(),
                            )
                        req.method == "PUT" && req.url == "https://storage.kodera.test/put/1" ->
                            if (failPut) MatrixHttpReply(503) else MatrixHttpReply(200, ByteArray(0))
                        else -> MatrixHttpReply(404)
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    // Missing homeserverOrigin fails closed.
                    val missingOrigin = assertThrows(MatrixClientException::class.java) {
                        client.uploadRoomAttachment(
                            organisationId = orgId,
                            roomId = "!dmroom1:acme.kodera.test",
                            payload = AttachmentUploadPayload("note.txt", AttachmentMimeType.PLAIN_TEXT, raw),
                            homeserverOrigin = null,
                        )
                    }
                    assertEquals(MatrixClientError.PLAINTEXT_FORBIDDEN, missingOrigin.reason)

                    // Bind + verify plaintext room state via sync, then upload succeeds with roomId.
                    client.bindDirectRoomSecurity(hsOrigin, "!dmroom1:acme.kodera.test")
                    client.sync(hsOrigin, matrixToken, since = null, roomId = "!dmroom1:acme.kodera.test")

                    val ref = client.uploadRoomAttachment(
                        organisationId = orgId,
                        roomId = "!dmroom1:acme.kodera.test",
                        payload = AttachmentUploadPayload("note.txt", AttachmentMimeType.PLAIN_TEXT, raw),
                        homeserverOrigin = hsOrigin,
                    )
                    assertEquals(attachmentId, ref.id)
                    val json = JsonParser.parseString(capturedCreateBody).asJsonObject
                    assertEquals("!dmroom1:acme.kodera.test", json.get("roomId").asString)
                    assertFalse(json.has("channelId"))
                    assertTrue(deletedIds.isEmpty())

                    // Presigned PUT failure cancels the pending upload ticket on Core.
                    failPut = true
                    assertThrows(MatrixClientException::class.java) {
                        client.uploadRoomAttachment(
                            organisationId = orgId,
                            roomId = "!dmroom1:acme.kodera.test",
                            payload = AttachmentUploadPayload("note.txt", AttachmentMimeType.PLAIN_TEXT, raw),
                            homeserverOrigin = hsOrigin,
                        )
                    }
                    assertEquals(listOf(attachmentId), deletedIds)
                }
            }
        }
    }

    @Test
    fun downloadAttachmentBytesVerifiesExpectedLengthAndSha256() {
        val sampleBytes = "verified-attachment-payload".toByteArray(Charsets.UTF_8)
        val validSha = MatrixRoomClient.sha256LowercaseHex(sampleBytes)
        val wrongSha = "0".repeat(64)
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub {
                    MatrixHttpReply(200, sampleBytes, mapOf("Content-Type" to "application/octet-stream"))
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val ok = client.downloadAttachmentBytes(
                        downloadUrl = "https://storage.kodera.test/verified",
                        expectedSizeBytes = sampleBytes.size,
                        expectedSha256 = validSha,
                    )
                    assertArrayEquals(sampleBytes, ok)

                    val badSha = assertThrows(MatrixClientException::class.java) {
                        client.downloadAttachmentBytes(
                            downloadUrl = "https://storage.kodera.test/verified",
                            expectedSizeBytes = sampleBytes.size,
                            expectedSha256 = wrongSha,
                        )
                    }
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, badSha.reason)

                    val badLen = assertThrows(MatrixClientException::class.java) {
                        client.downloadAttachmentBytes(
                            downloadUrl = "https://storage.kodera.test/verified",
                            expectedSizeBytes = sampleBytes.size + 5,
                            expectedSha256 = validSha,
                        )
                    }
                    assertEquals(MatrixClientError.PROTOCOL_VIOLATION, badLen.reason)
                }
            }
        }
    }

    // ── B6: Direct Messages & Memberships Directory ───────────────────────

    @Test
    fun directRoomAccountDataCreateLeaveInviteAndOverviewSyncWorkEndToEnd() {
        var storedDirectJson = """{"@alice:acme.kodera.test":["!dm1:acme.kodera.test"],"@eve:acme.kodera.test":["!dm_enc:acme.kodera.test"]}"""
        var sawHistoryVisibilityStatePut = false
        val syncUrls = mutableListOf<String>()
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    when {
                        req.method == "GET" && req.url.contains("/account_data/m.direct") ->
                            MatrixHttpReply(200, storedDirectJson.toByteArray())
                        req.method == "PUT" && req.url.contains("/account_data/m.direct") -> {
                            storedDirectJson = req.bodyUtf8 ?: "{}"
                            MatrixHttpReply(200, "{}".toByteArray())
                        }
                        req.method == "POST" && req.url.endsWith("/_matrix/client/v3/createRoom") -> {
                            val obj = JsonParser.parseString(req.bodyUtf8).asJsonObject
                            assertTrue(obj.get("is_direct").asBoolean)
                            assertEquals("private_chat", obj.get("preset").asString)
                            assertEquals("private", obj.get("visibility").asString)
                            assertFalse("Synapse policy rejects initial_state on DM createRoom", obj.has("initial_state"))
                            MatrixHttpReply(200, """{"room_id":"!dm2:acme.kodera.test"}""".toByteArray())
                        }
                        req.method == "PUT" && req.url.endsWith("/state/m.room.history_visibility/") -> {
                            val obj = JsonParser.parseString(req.bodyUtf8).asJsonObject
                            assertEquals("invited", obj.get("history_visibility").asString)
                            sawHistoryVisibilityStatePut = true
                            MatrixHttpReply(200, """{"event_id":"${'$'}hv1"}""".toByteArray())
                        }
                        req.method == "POST" && req.url.endsWith("/leave") ->
                            MatrixHttpReply(200, "{}".toByteArray())
                        req.method == "POST" && req.url.endsWith("/invite") ->
                            MatrixHttpReply(200, "{}".toByteArray())
                        req.method == "GET" && req.url.contains("/_matrix/client/v3/sync?") -> {
                            syncUrls += req.url
                            if (syncUrls.size == 1) {
                                // Call A: control sync (m.direct + invites; includes one non-direct invite that must be filtered out).
                                MatrixHttpReply(
                                    200,
                                    """{
                                        "next_batch":"s_dm_1",
                                        "account_data":{"events":[{"type":"m.direct","content":{"@alice:acme.kodera.test":["!dm1:acme.kodera.test"],"@eve:acme.kodera.test":["!dm_enc:acme.kodera.test"]}}]},
                                        "rooms":{
                                            "invite":{
                                                "!inv1:acme.kodera.test":{
                                                    "invite_state":{"events":[
                                                        {"type":"m.room.member","state_key":"@me:acme.kodera.test","sender":"@bob:acme.kodera.test","content":{"membership":"invite","is_direct":true}},
                                                        {"type":"m.room.member","state_key":"@bob:acme.kodera.test","sender":"@bob:acme.kodera.test","content":{"membership":"join","displayname":"Bob Martin"}}
                                                    ]}
                                                },
                                                "!inv_channel:acme.kodera.test":{
                                                    "invite_state":{"events":[
                                                        {"type":"m.room.member","state_key":"@me:acme.kodera.test","sender":"@bob:acme.kodera.test","content":{"membership":"invite","is_direct":false}}
                                                    ]}
                                                }
                                            }
                                        }
                                    }""".toByteArray(),
                                )
                            } else {
                                // Call B: DM-scoped sync with lazy_load_members + room filter.
                                val decoded = java.net.URLDecoder.decode(req.url, "UTF-8")
                                assertTrue(decoded.contains("\"lazy_load_members\":true"))
                                assertTrue(decoded.contains("!dm1:acme.kodera.test"))
                                assertTrue(decoded.contains("\"limit\":1"))
                                MatrixHttpReply(
                                    200,
                                    """{
                                        "next_batch":"s_dm_rooms",
                                        "rooms":{
                                            "join":{
                                                "!dm1:acme.kodera.test":{
                                                    "state":{"events":[
                                                        {"type":"m.room.member","state_key":"@alice:acme.kodera.test","content":{"membership":"join","displayname":"Alice Dupont"}}
                                                    ]},
                                                    "timeline":{"events":[
                                                        {"type":"m.room.message","event_id":"${'$'}ev1","sender":"@alice:acme.kodera.test","origin_server_ts":1700000000000,"content":{"msgtype":"m.text","body":"> <@eve:acme.kodera.test> Quoted words\n> and more\n\nBonjour!","m.relates_to":{"m.in_reply_to":{"event_id":"${'$'}ev0"}}}}
                                                    ]},
                                                    "unread_notifications":{"notification_count":3}
                                                },
                                                "!dm_enc:acme.kodera.test":{
                                                    "state":{"events":[
                                                        {"type":"m.room.encryption","content":{"algorithm":"m.megolm.v1.aes-sha2"}},
                                                        {"type":"m.room.member","state_key":"@eve:acme.kodera.test","content":{"membership":"join","displayname":"Eve"}}
                                                    ]},
                                                    "timeline":{"events":[
                                                        {"type":"m.room.message","event_id":"${'$'}ev2","sender":"@eve:acme.kodera.test","origin_server_ts":1700000001000,"content":{"msgtype":"m.text","body":"Secret preview"}}
                                                    ]},
                                                    "unread_notifications":{"notification_count":1}
                                                }
                                            }
                                        }
                                    }""".toByteArray(),
                                )
                            }
                        }
                        else -> MatrixHttpReply(404)
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val map = client.getDirectAccountData(hsOrigin, matrixToken, "@me:acme.kodera.test")
                    assertEquals(listOf("!dm1:acme.kodera.test"), map["@alice:acme.kodera.test"])

                    val created = client.createDirectRoom(hsOrigin, matrixToken, listOf("@bob:acme.kodera.test"))
                    assertEquals("!dm2:acme.kodera.test", created)
                    assertTrue(sawHistoryVisibilityStatePut)

                    val written = client.updateDirectAccountData(hsOrigin, matrixToken, "@me:acme.kodera.test") { current ->
                        DirectConversations.withDirect(current, created, listOf("@bob:acme.kodera.test"))
                    }
                    assertEquals(listOf("!dm2:acme.kodera.test"), written["@bob:acme.kodera.test"])

                    client.inviteToRoom(hsOrigin, matrixToken, "!dm1:acme.kodera.test", "@carol:acme.kodera.test")
                    client.declineInvite(hsOrigin, matrixToken, "!inv1:acme.kodera.test")

                    val overview = client.syncDirectOverview(hsOrigin, matrixToken, "@me:acme.kodera.test")
                    assertEquals("s_dm_1", overview.nextBatch)
                    // Non-direct invite (!inv_channel) MUST be filtered out.
                    assertEquals(1, overview.pendingInvites.size)
                    assertEquals("!inv1:acme.kodera.test", overview.pendingInvites.first().roomId)
                    assertEquals("@bob:acme.kodera.test", overview.pendingInvites.first().inviterUserId)
                    assertEquals("Bob Martin", overview.pendingInvites.first().inviterDisplayName)
                    assertTrue(overview.pendingInvites.first().isDirect)

                    assertEquals(2, overview.joinedDirects.size)
                    val plainDm = overview.joinedDirects.first { it.roomId == "!dm1:acme.kodera.test" }
                    assertEquals("Alice Dupont", plainDm.name)
                    assertEquals(3, plainDm.unread)
                    assertEquals("Bonjour!", plainDm.lastPreview)

                    val encDm = overview.joinedDirects.first { it.roomId == "!dm_enc:acme.kodera.test" }
                    assertNull("Encrypted DM preview must be masked", encDm.lastPreview)
                    assertEquals(setOf("!dm_enc:acme.kodera.test"), overview.encryptedRoomIds)
                }
            }
        }
    }

    @Test
    fun updateDirectAccountDataTreats404AsEmptyAndAbortsWriteOn500() {
        var getStatus = 404
        var putCalls = 0
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    when {
                        req.method == "GET" && req.url.contains("/account_data/m.direct") ->
                            MatrixHttpReply(getStatus, "{}".toByteArray())
                        req.method == "PUT" && req.url.contains("/account_data/m.direct") -> {
                            putCalls++
                            MatrixHttpReply(200, "{}".toByteArray())
                        }
                        else -> MatrixHttpReply(404)
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    // HTTP 404 starts from an empty map and writes the new mapping.
                    val from404 = client.updateDirectAccountData(hsOrigin, matrixToken, "@me:acme.kodera.test") { current ->
                        assertTrue(current.isEmpty())
                        DirectConversations.withDirect(current, "!dm1:acme.kodera.test", listOf("@alice:acme.kodera.test"))
                    }
                    assertEquals(listOf("!dm1:acme.kodera.test"), from404["@alice:acme.kodera.test"])
                    assertEquals(1, putCalls)

                    // HTTP 500 aborts the RMW without ever issuing PUT (never clobbers existing m.direct).
                    getStatus = 500
                    assertThrows(MatrixClientException::class.java) {
                        client.updateDirectAccountData(hsOrigin, matrixToken, "@me:acme.kodera.test") { current ->
                            DirectConversations.withDirect(current, "!dm2:acme.kodera.test", listOf("@bob:acme.kodera.test"))
                        }
                    }
                    assertEquals(1, putCalls)
                }
            }
        }
    }

    @Test
    fun syncDirectOverviewBatchesAllRoomsInChunksOfFiftyWithoutTruncation() {
        val totalRooms = 65
        val directMapJson = (1..totalRooms).joinToString(",") { i ->
            """"@user$i:acme.kodera.test":["!dm_$i:acme.kodera.test"]"""
        }
        var roomBatchCalls = 0
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    val decoded = java.net.URLDecoder.decode(req.url, "UTF-8")
                    if (!decoded.contains("\"rooms\":[")) {
                        MatrixHttpReply(
                            200,
                            """{"next_batch":"s_batch","account_data":{"events":[{"type":"m.direct","content":{$directMapJson}}]}}""".toByteArray(),
                        )
                    } else {
                        roomBatchCalls++
                        val filterJson = decoded.substringAfter("filter=").substringBefore("&")
                        val roomsArray = JsonParser.parseString(filterJson).asJsonObject
                            .getAsJsonObject("room").getAsJsonArray("rooms")
                        assertTrue("Each batch must stay <= 50 rooms", roomsArray.size() <= 50)
                        val joinedJson = roomsArray.joinToString(",") { el ->
                            val rId = el.asString
                            """"$rId":{"state":{"events":[]},"timeline":{"events":[]},"unread_notifications":{"notification_count":0}}"""
                        }
                        MatrixHttpReply(200, """{"next_batch":"s_r_$roomBatchCalls","rooms":{"join":{$joinedJson}}}""".toByteArray())
                    }
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val overview = client.syncDirectOverview(hsOrigin, matrixToken, "@me:acme.kodera.test")
                    assertEquals(2, roomBatchCalls)
                    assertEquals(totalRooms, overview.joinedDirects.size)
                }
            }
        }
    }

    @Test
    fun syncDirectOverviewNamesWhoWroteThePreviewAndLeavesOutTheWordsTheyQuote() {
        // The group's `m.direct` entry knows only Bob; Eve wrote its last message.
        fun room(event: String) = """{"state":{"events":[]},"timeline":{"events":[$event]}}"""
        val byEve = """{"type":"m.room.message","event_id":"${'$'}e1","sender":"@eve:acme.kodera.test","origin_server_ts":2,"content":{"msgtype":"m.text","body":"Hello all"}}"""
        val editedText = "* > <@eve:acme.kodera.test> Quoted words\\n\\nCorrected"
        val editedReply = """{"type":"m.room.message","event_id":"${'$'}e2","sender":"@bob:acme.kodera.test","origin_server_ts":1,"content":{"msgtype":"m.text","body":"$editedText","m.new_content":{"msgtype":"m.text","body":"$editedText"},"m.relates_to":{"rel_type":"m.replace","event_id":"${'$'}e0"}}}"""
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    val decoded = java.net.URLDecoder.decode(req.url, "UTF-8")
                    val rooms = if (decoded.contains("\"rooms\":[")) {
                        """"rooms":{"join":{"!group:acme.kodera.test":${room(byEve)},"!edited:acme.kodera.test":${room(editedReply)},"!empty:acme.kodera.test":${room("")}}}"""
                    } else {
                        """"account_data":{"events":[{"type":"m.direct","content":{"@bob:acme.kodera.test":["!group:acme.kodera.test","!edited:acme.kodera.test","!empty:acme.kodera.test"]}}]}"""
                    }
                    MatrixHttpReply(200, """{"next_batch":"s1",$rooms}""".toByteArray())
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val directs = client.syncDirectOverview(hsOrigin, matrixToken, "@me:acme.kodera.test")
                        .joinedDirects.associateBy { it.roomId }
                    val group = directs.getValue("!group:acme.kodera.test")
                    assertEquals(listOf("@bob:acme.kodera.test"), group.userIds)
                    assertEquals("Hello all", group.lastPreview)
                    assertEquals("@eve:acme.kodera.test", group.lastPreviewSender)
                    val edited = directs.getValue("!edited:acme.kodera.test")
                    assertEquals("Corrected", edited.lastPreview)
                    assertEquals("@bob:acme.kodera.test", edited.lastPreviewSender)
                    assertNull(directs.getValue("!empty:acme.kodera.test").lastPreviewSender)
                }
            }
        }
    }

    @Test
    fun createDirectRoomDecouplesHistoryVisibilityRetryFromRoomCreation() {
        var createRoomCalls = 0
        var historyPutCalls = 0
        var refreshCalls = 0
        val vaultBytes = PersistedMatrixSession(
            homeserverOrigin = hsOrigin,
            serverName = "acme.kodera.test",
            userId = "@me:acme.kodera.test",
            deviceId = "DEV1",
            accessToken = "old_access_tok",
            refreshToken = "old_refresh_tok",
        ).encodeVaultBytes()
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    when {
                        req.method == "POST" && req.url.endsWith("/_matrix/client/v3/createRoom") -> {
                            createRoomCalls++
                            MatrixHttpReply(200, """{"room_id":"!dm_once:acme.kodera.test"}""".toByteArray())
                        }
                        req.method == "PUT" && req.url.endsWith("/state/m.room.history_visibility/") -> {
                            historyPutCalls++
                            if (historyPutCalls == 1) MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                            else MatrixHttpReply(200, """{"event_id":"${'$'}hv_ok"}""".toByteArray())
                        }
                        req.method == "POST" && req.url.endsWith("/_matrix/client/v3/refresh") -> {
                            refreshCalls++
                            MatrixHttpReply(200, """{"access_token":"new_access_tok","refresh_token":"new_refresh_tok"}""".toByteArray())
                        }
                        else -> MatrixHttpReply(404)
                    }
                }
                var stored = vaultBytes
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val transport = MatrixChannelConversationTransport(
                        roomClient = client,
                        organisationId = orgId,
                        organisationSlug = "acme",
                        matrixDomain = "kodera.test",
                        vaultDeviceId = "DEV1",
                        initialExpectedSubject = "me",
                        expectedSubjectProvider = { "me" },
                        ssoAuthorizer = object : MatrixSsoAuthorizer {
                            override fun authorize(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = error("unused")
                        },
                        loadVault = { _, _ -> stored },
                        saveVault = { _, _, bytes -> stored = bytes; true },
                    )
                    val roomId = transport.createDirectRoom(listOf("@bob:acme.kodera.test"))
                    assertEquals("!dm_once:acme.kodera.test", roomId)
                    assertEquals("createRoom must run exactly once even when history_visibility PUT hits 401", 1, createRoomCalls)
                    assertEquals(2, historyPutCalls)
                    assertEquals(1, refreshCalls)
                }
            }
        }
    }

    @Test
    fun searchUserDirectoryFiltersOwnUserIdAndServiceAccounts() {
        WireFixture { WireReply(200, "{}".toByteArray(), jsonHeaders) }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val stub = MatrixHttpStub { req ->
                    assertEquals("POST", req.method)
                    assertTrue(req.url.endsWith("/_matrix/client/v3/user_directory/search"))
                    val body = JsonParser.parseString(req.bodyUtf8).asJsonObject
                    assertEquals("ali", body.get("search_term").asString)
                    MatrixHttpReply(
                        200,
                        """{"results":[
                            {"user_id":"@me:acme.kodera.test","display_name":"Me"},
                            {"user_id":"@kodera-agent:acme.kodera.test","display_name":"Agent"},
                            {"user_id":"@room-access:acme.kodera.test","display_name":"Access"},
                            {"user_id":"@alice:acme.kodera.test","display_name":"Alice Dupont","avatar_url":"mxc://acme.kodera.test/av1"},
                            {"user_id":"not-a-matrix-id","display_name":"Bad"}
                        ]}""".toByteArray(),
                    )
                }
                MatrixRoomClient(requester, LoopbackPolicy.REFUSE, httpStub = stub).use { client ->
                    val users = client.searchUserDirectory(hsOrigin, matrixToken, "ali", ownUserId = "@me:acme.kodera.test")
                    assertEquals(1, users.size)
                    assertEquals("@alice:acme.kodera.test", users.first().userId)
                    assertEquals("Alice Dupont", users.first().displayName)
                    assertEquals("mxc://acme.kodera.test/av1", users.first().avatarUrl)
                }
            }
        }
    }

    @Test
    fun coreMembershipsClientDecodesDirectoryPage() {
        WireFixture { req ->
            assertEquals("/api/v1/organisations/$orgId/memberships", req.target.substringBefore('?'))
            WireReply(
                200,
                """{"data":[{"id":"$memberId","organisation_id":"$orgId","display_name":"Camille","role":"org_member","state":"active","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}],"has_more":false,"next_cursor":null}""".toByteArray(),
                jsonHeaders,
            )
        }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val outcome = CoreMembershipsClient(requester).fetch(orgId)
                assertTrue(outcome is MembershipsOutcome.Loaded)
                val page = (outcome as MembershipsOutcome.Loaded).page
                assertEquals(1, page.members.size)
                assertEquals("Camille", page.members.first().displayName)
                assertNull(page.members.first().email)
            }
        }
    }

    // ── B14: Production Invitations Client ────────────────────────────────

    @Test
    fun coreInvitationsClientHandlesWorkspaceInviteLinksAndOrgEmailInvitations() {
        val orgToken = "a".repeat(48)
        WireFixture { req ->
            val path = req.target.substringBefore('?')
            when {
                req.method == "GET" && path == "/api/v1/organisations/$orgId/workspace/invite-links" ->
                    WireReply(
                        200,
                        """{"data":[{"id":"$inviteLinkId","expiresAt":"2026-12-31T00:00:00Z","maxUses":10,"usesCount":2,"revokedAt":null,"channelId":"$channelId","role":"org_member"}],"has_more":false,"next_cursor":null}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "POST" && path == "/api/v1/organisations/$orgId/workspace/invite-links" ->
                    WireReply(
                        201,
                        """{"link":{"id":"$inviteLinkId","expiresAt":"2026-12-31T00:00:00Z","maxUses":5,"usesCount":0,"revokedAt":null,"channelId":"$channelId","role":"org_member"},"code":"srv_code_123456","shareUrl":"https://app.kodera.test/join#srv_code_123456"}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "DELETE" && path == "/api/v1/organisations/$orgId/workspace/invite-links/$inviteLinkId" ->
                    WireReply(204, ByteArray(0))
                req.method == "POST" && path == "/api/v1/workspace-invites/preview" ->
                    WireReply(
                        200,
                        """{"organisationId":"$orgId","organisationName":"Samourai","role":"org_member","expiresAt":"2026-12-31T00:00:00Z"}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "POST" && path == "/api/v1/workspace-invites/redeem" ->
                    WireReply(
                        200,
                        """{"organisationId":"$orgId","membershipId":"$memberId"}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "GET" && path == "/api/v1/organisations/$orgId/invitations" ->
                    WireReply(
                        200,
                        """{"data":[{"id":"$orgInviteId","organisation_id":"$orgId","email":"new@acme.test","role":"org_member","state":"pending","expires_at":"2026-12-31T00:00:00Z","accepted_at":null,"last_sent_at":null,"created_at":"2026-12-01T00:00:00Z","sent_count":1}],"has_more":false,"next_cursor":null}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "POST" && path == "/api/v1/organisations/$orgId/invitations" ->
                    WireReply(
                        201,
                        """{"created":1,"skipped":0,"failed":0,"results":[{"email":"new@acme.test","outcome":"created","invitation":{"id":"$orgInviteId","organisation_id":"$orgId","email":"new@acme.test","role":"org_member","state":"pending"},"detail":null}]}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "POST" && path == "/api/v1/invitations/$orgInviteId/actions/resend" ->
                    WireReply(
                        200,
                        """{"id":"$orgInviteId","organisation_id":"$orgId","email":"new@acme.test","role":"org_member","state":"pending","sent_count":2}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "DELETE" && path == "/api/v1/invitations/$orgInviteId" ->
                    WireReply(204, ByteArray(0))
                req.method == "POST" && path == "/api/v1/invitations/preview" ->
                    WireReply(
                        200,
                        """{"organisation_name":"Samourai","inviter_display_name":"Alice","role":"org_member","expires_at":"2026-12-31T00:00:00Z"}""".toByteArray(),
                        jsonHeaders,
                    )
                req.method == "POST" && path == "/api/v1/invitations/accept" ->
                    WireReply(
                        200,
                        """{"id":"$memberId","organisation_id":"$orgId","role":"org_member","state":"active","display_name":"New User"}""".toByteArray(),
                        jsonHeaders,
                    )
                else -> WireReply(404, ByteArray(0))
            }
        }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = CoreInvitationsClient(requester)

                val listed = (client.listInviteLinks(orgId) as InvitationsOutcome.Success).value
                assertEquals(1, listed.links.size)

                val created = (client.createInviteLink(orgId, "2026-12-31T00:00:00Z", 5, channelId = channelId) as InvitationsOutcome.Success).value
                assertEquals("srv_code_123456", created.code)
                assertEquals("https://app.kodera.test/join#srv_code_123456", created.resolvedShareUrl)

                assertTrue(client.revokeInviteLink(orgId, inviteLinkId) is InvitationsOutcome.Success)

                val wsPreview = (client.previewWorkspaceInvite("srv_code_123456") as InvitationsOutcome.Success).value
                assertEquals("Samourai", wsPreview.organisationName)

                val wsRedeem = (client.redeemWorkspaceInvite("srv_code_123456") as InvitationsOutcome.Success).value
                assertEquals(memberId, wsRedeem.membershipId)

                val orgList = (client.listOrgInvitations(orgId) as InvitationsOutcome.Success).value
                assertEquals(1, orgList.invitations.size)

                val batch = (client.createOrgInvitation(orgId, listOf(OrgInvitationDraft("new@acme.test"))) as InvitationsOutcome.Success).value
                assertEquals(1, batch.created)

                val resent = (client.resendOrgInvitation(orgInviteId) as InvitationsOutcome.Success).value
                assertEquals(2, resent.sentCount)

                assertTrue(client.revokeOrgInvitation(orgInviteId) is InvitationsOutcome.Success)

                val orgPrev = (client.previewOrgInvitation(orgToken) as InvitationsOutcome.Success).value
                assertEquals("Alice", orgPrev.inviterDisplayName)

                val accepted = (client.acceptOrgInvitation(orgToken, displayName = "New User") as InvitationsOutcome.Success).value
                assertEquals(memberId, accepted.id)
                assertNotNull(accepted.displayName)
            }
        }
    }
}
