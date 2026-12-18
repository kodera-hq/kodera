package io.kodera.android.client

import com.google.gson.JsonParser
import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class NativePushSubscriptionTests {
    private val deviceId = "01935800-0000-7000-8000-000000000042"
    private val orgId = "01935800-0000-7000-8000-000000000001"
    private val validFcmToken = "fcm_token_valid_0123456789_abcdef:APA91bExample"
    private val validUpEndpoint = "https://push.ntfy.example.org/up_abc123?k=1"

    private class MemoryTokens : AccessTokenProvider {
        override fun accessToken(forceRefresh: Boolean): AccessToken = AccessToken("core_bearer_tok", 1L)
        override fun endSession(token: AccessToken) = Unit
    }

    private class SoftwareKeys : SessionKeys {
        private var key: SecretKey? = null
        override fun existing(): SecretKey? = key
        override fun getOrCreate(): SecretKey =
            key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        override fun destroy() { key = null }
    }

    @Test
    fun coreNativeFcmSubscriptionSendsExactStrictKeySetAndAccepts204() {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        WireFixture(reply = { req ->
            requests += "${req.method} ${req.target}" to String(req.body, Charsets.UTF_8)
            WireReply(status = 204, body = ByteArray(0))
        }).use { wire ->
            CoreRequester("https://core.test", MemoryTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val coordinator = PushWakeupCoordinator(requester)
                val payload = NativePushSubscriptionPayload.Fcm(validFcmToken)
                coordinator.registerNativeSubscription(deviceId, payload)

                assertEquals(1, requests.size)
                assertEquals("PUT /api/v1/push/subscriptions/$deviceId", requests[0].first)
                val body = JsonParser.parseString(requests[0].second).asJsonObject
                assertEquals(setOf("transport", "platform", "token", "appId"), body.keySet())
                assertEquals("fcm", body["transport"].asString)
                assertEquals("android", body["platform"].asString)
                assertEquals(validFcmToken, body["token"].asString)
                assertEquals("io.kodera.app", body["appId"].asString)
            }
        }
    }

    @Test
    fun coreNativeUnifiedPushSubscriptionCanonicalizesAndSendsExactStrictKeySet() {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        WireFixture(reply = { req ->
            requests += "${req.method} ${req.target}" to String(req.body, Charsets.UTF_8)
            WireReply(status = 204, body = ByteArray(0))
        }).use { wire ->
            CoreRequester("https://core.test", MemoryTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val coordinator = PushWakeupCoordinator(requester)
                val payload = NativePushSubscriptionPayload.UnifiedPush("HTTPS://PUSH.EXAMPLE.ORG:443")
                assertEquals("https://push.example.org/", payload.endpoint)
                coordinator.registerNativeSubscription(deviceId, payload)

                assertEquals(1, requests.size)
                assertEquals("PUT /api/v1/push/subscriptions/$deviceId", requests[0].first)
                val body = JsonParser.parseString(requests[0].second).asJsonObject
                assertEquals(setOf("transport", "platform", "endpoint", "appId"), body.keySet())
                assertEquals("unifiedpush", body["transport"].asString)
                assertEquals("android", body["platform"].asString)
                assertEquals("https://push.example.org/", body["endpoint"].asString)
                assertEquals("io.kodera.app", body["appId"].asString)
            }
        }
    }

    @Test
    fun coreNativeDeleteSubscriptionIsIdempotentOn204And404() {
        val statuses = ArrayDeque(listOf(204, 404))
        val paths = CopyOnWriteArrayList<String>()
        WireFixture(reply = { req ->
            paths += "${req.method} ${req.target}"
            WireReply(status = statuses.removeFirst(), body = ByteArray(0))
        }).use { wire ->
            CoreRequester("https://core.test", MemoryTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val coordinator = PushWakeupCoordinator(requester)
                coordinator.deleteNativeSubscription(deviceId)
                coordinator.deleteNativeSubscription(deviceId)
                assertEquals(
                    listOf(
                        "DELETE /api/v1/push/subscriptions/$deviceId",
                        "DELETE /api/v1/push/subscriptions/$deviceId",
                    ),
                    paths.toList(),
                )
            }
        }
    }

    @Test
    fun nativePushValidationRejectsSsrfIpLiteralsFragmentsAndMalformedTokens() {
        // Valid endpoints & canonicalization
        assertEquals(
            "https://push.example.org/up?token=1",
            NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint("HTTPS://PUSH.EXAMPLE.ORG:443/up?token=1"),
        )
        assertEquals(
            "https://push.example.org/",
            NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint("https://push.example.org."),
        )

        // Rejected UnifiedPush endpoints (HTTP, fragments, userinfo, non-443 ports, IP literals, non-canonical hosts)
        val rejectedEndpoints = listOf(
            "",
            "http://push.example.org/up",
            "https://push.example.org/up#fragment",
            "https://user:pass@push.example.org/up",
            "https://push.example.org:8443/up",
            "https://127.0.0.1/up",
            "https://10.0.0.1/up",
            "https://[::1]/up",
            "https://[::ffff:10.0.0.1]/up",
            "https://127.1/up",
            "https://0177.0.0.1/up",
            "https://0x7f000001/up",
            "https://2130706433/up",
            "https://localhost/up",
            "https://sub.localhost/up",
            "https://printer.local/up",
            "https://router.home.arpa/up",
            "https://push.example.org\\bad",
            "https://push.example.org/%ZZ",
            "https://push.example.org/with space",
            "https://push.example.org/" + "a".repeat(2050),
        )
        for (bad in rejectedEndpoints) {
            assertNull("Expected endpoint to be rejected: $bad", NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint(bad))
            assertThrows(PushWakeupException::class.java) {
                NativePushSubscriptionPayload.UnifiedPush(bad)
            }
        }

        // Rejected FCM tokens
        val rejectedTokens = listOf("", "short_15_chars_", "a".repeat(513), "token with spaces 123456", "token\nnewline123456")
        for (bad in rejectedTokens) {
            assertNull("Expected FCM token to be rejected: $bad", NativePushValidation.validateFcmToken(bad))
            assertThrows(PushWakeupException::class.java) {
                NativePushSubscriptionPayload.Fcm(bad)
            }
        }
    }

    @Test
    fun matrixPusherSetRegistersWithOrganisationIdAndDeletesWithExplicitNullKind() {
        val requests = CopyOnWriteArrayList<MatrixHttpInspection>()
        val stub = MatrixHttpStub { req ->
            requests += req
            MatrixHttpReply(200, "{}".toByteArray())
        }
        val client = MatrixSessionExchangeClient(stub, { 0L }, { _, _ -> }, { 0.0 })
        val session = PersistedMatrixSession(
            homeserverOrigin = "https://atelier.matrix.kodera.io",
            serverName = "atelier.matrix.kodera.io",
            userId = "@member:atelier.matrix.kodera.io",
            deviceId = "KDRABCDEFGHJKLMNPQRSTUVWX2",
            accessToken = "mtx_access_1",
            refreshToken = "mtx_refresh_1",
        )
        val registration = MatrixPusherRegistration.forCoreGateway(
            coreOrigin = "https://api.kodera.io",
            pushkey = validUpEndpoint,
            appId = NativePushValidation.DEFAULT_APP_ID,
            organisationId = orgId,
            deviceDisplayName = "Pixel",
            lang = "fr",
            profileTag = "android_main",
        )

        client.setPusher(session, registration)
        assertTrue(client.deletePusher(session, validUpEndpoint, NativePushValidation.DEFAULT_APP_ID))

        assertEquals(2, requests.size)
        // 1. Register payload
        val registerJson = JsonParser.parseString(requests[0].bodyUtf8).asJsonObject
        assertEquals("http", registerJson["kind"].asString)
        assertEquals("io.kodera.app", registerJson["app_id"].asString)
        assertEquals(validUpEndpoint, registerJson["pushkey"].asString)
        assertEquals("Kodera", registerJson["app_display_name"].asString)
        assertEquals("Pixel", registerJson["device_display_name"].asString)
        assertEquals("fr", registerJson["lang"].asString)
        assertEquals("android_main", registerJson["profile_tag"].asString)
        val data = registerJson["data"].asJsonObject
        assertEquals("https://api.kodera.io/_matrix/push/v1/notify", data["url"].asString)
        assertEquals("event_id_only", data["format"].asString)
        assertEquals(orgId, data["organisation_id"].asString)

        // 2. Delete payload (`kind: null` explicitly serialized!)
        val deleteJson = JsonParser.parseString(requests[1].bodyUtf8).asJsonObject
        assertTrue(deleteJson.has("kind"))
        assertTrue(deleteJson["kind"].isJsonNull)
        assertEquals("io.kodera.app", deleteJson["app_id"].asString)
        assertEquals(validUpEndpoint, deleteJson["pushkey"].asString)
    }

    @Test
    fun matrixDeletePusherHandlesUnknownTokenAsIdempotentAndFailsClosedOn5xxOrSoftLogout() {
        val responses = ArrayDeque(
            listOf(
                MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray()),
                MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN","soft_logout":true}""".toByteArray()),
                MatrixHttpReply(503, "{}".toByteArray()),
            )
        )
        val stub = MatrixHttpStub { responses.removeFirst() }
        val client = MatrixSessionExchangeClient(stub, { 0L }, { _, _ -> }, { 0.0 })
        val origin = "https://atelier.matrix.kodera.io"

        assertTrue(client.deletePusher(origin, "mtx_tok", validFcmToken))
        assertFalse(client.deletePusher(origin, "mtx_tok", validFcmToken))
        assertFalse(client.deletePusher(origin, "mtx_tok", validFcmToken))

        // Standalone path also handles 200 and M_UNKNOWN_TOKEN cleanly.
        val standaloneStub = MatrixHttpStub { MatrixHttpReply(200, "{}".toByteArray()) }
        assertTrue(
            MatrixRoomClient.deletePusherStandalone(
                homeserverOrigin = origin,
                matrixAccessToken = "mtx_tok",
                pushkey = validFcmToken,
                loopback = LoopbackPolicy.REFUSE,
                httpStub = standaloneStub,
            )
        )
    }

    @Test
    fun dec3ParserAcceptsValidWakeupsAndRejectsCleartextOversizeAndMalformedInputs() {
        // Valid FCM data-only wakeup
        val fcm = Dec3PushWakeupParser.parseFcmData(
            mapOf("event_id" to "\$ev_123", "room_id" to "!room1:atelier.kodera.io", "unread" to "7")
        )
        assertNotNull(fcm)
        assertEquals("\$ev_123", fcm!!.eventId)
        assertEquals("!room1:atelier.kodera.io", fcm.roomId)
        assertEquals(7, fcm.unreadCount)
        assertTrue(fcm.shouldNotifyUser)

        // Valid UnifiedPush JSON wakeup
        val upJson = """{"notification":{"event_id":"${'$'}ev_456","room_id":"!room2:atelier.kodera.io","counts":{"unread":3}}}"""
        val up = Dec3PushWakeupParser.parseUnifiedPushBytes(upJson.toByteArray())
        assertNotNull(up)
        assertEquals("\$ev_456", up!!.eventId)
        assertEquals("!room2:atelier.kodera.io", up.roomId)
        assertEquals(3, up.unreadCount)
        assertTrue(up.shouldNotifyUser)

        // Valid empty/badge-only wakeup does not notify visibly
        val silentUp = Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{}}""".toByteArray())
        assertNotNull(silentUp)
        assertFalse(silentUp!!.shouldNotifyUser)

        // Reject FCM payload with notification block
        assertNull(
            Dec3PushWakeupParser.parseFcmData(
                mapOf("event_id" to "\$ev_123", "room_id" to "!room1:atelier.kodera.io"),
                hasNotificationBlock = true,
            )
        )

        // Reject ANY cleartext field in FCM data map or UnifiedPush JSON
        val cleartextKeys = listOf(
            "sender", "sender_display_name", "room_name", "room_alias",
            "content", "body", "title", "message", "alert", "tweaks",
        )
        for (forbidden in cleartextKeys) {
            assertNull(
                "FCM must reject cleartext key $forbidden",
                Dec3PushWakeupParser.parseFcmData(
                    mapOf("event_id" to "\$ev_1", "room_id" to "!r:a.io", forbidden to "secret")
                ),
            )
            val badUp = """{"notification":{"event_id":"${'$'}ev_1","room_id":"!r:a.io","$forbidden":"secret"}}"""
            assertNull(
                "UnifiedPush must reject cleartext key $forbidden",
                Dec3PushWakeupParser.parseUnifiedPushBytes(badUp.toByteArray()),
            )
        }

        // Reject oversize > 16 KiB BEFORE parsing
        val oversize = ("{\"notification\":{\"event_id\":\"\$" + "a".repeat(Dec3PushWakeupParser.MAX_WAKEUP_BYTES) + "\"}}").toByteArray()
        assertTrue(oversize.size > Dec3PushWakeupParser.MAX_WAKEUP_BYTES)
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes(oversize))

        // Reject duplicate JSON keys, extra top-level keys, non-integer unread, invalid room/event IDs
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{"event_id":"${'$'}a","event_id":"${'$'}b"}}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{},"extra":1}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{"counts":{"unread":"3"}}}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{"counts":{"unread":-1}}}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{"event_id":"no_dollar"}}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseUnifiedPushBytes("""{"notification":{"room_id":"!bad..room:example.org"}}""".toByteArray()))
        assertNull(Dec3PushWakeupParser.parseFcmData(mapOf("unread" to "01")))
    }

    @Test
    fun pushCleanupStoreSealsWith0600PermsAndRetriesTransientFailuresUntilComplete() {
        val dir = Files.createTempDirectory("kodera-push-cleanup-test").toFile()
        try {
            val keys = SoftwareKeys()
            val store = PushCleanupStore(dir, keys, LoopbackPolicy.REFUSE)
            val cleanupId = PendingPushCleanup.deterministicId(
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validFcmToken,
                coreDeviceId = deviceId,
                issuer = "https://id.kodera.test/realms/acme",
                matrixHomeserverOrigin = "https://acme.matrix.kodera.test",
            )
            store.enqueue(
                PendingPushCleanup(
                    id = cleanupId,
                    appId = NativePushValidation.DEFAULT_APP_ID,
                    pushkey = validFcmToken,
                    coreDeviceId = deviceId,
                    issuer = "https://id.kodera.test/realms/acme",
                    organisationId = orgId,
                    matrixHomeserverOrigin = "https://acme.matrix.kodera.test",
                    matrixAccessToken = "mtx_secret_token_999",
                    corePending = true,
                    matrixPending = true,
                )
            )
            val sealedFile = File(dir, "$cleanupId.sealed")
            assertTrue(sealedFile.isFile)
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(sealedFile.toPath()))
            val rawDisk = String(sealedFile.readBytes(), Charsets.ISO_8859_1)
            assertFalse("Matrix token must be sealed on disk", rawDisk.contains("mtx_secret_token_999"))
            assertFalse("Pushkey must be sealed on disk", rawDisk.contains(validFcmToken))

            // 1. Matrix succeeds, Core fails transiently -> record stays with matrixPending=false, corePending=true
            var coreCalls = 0
            var matrixCalls = 0
            assertFalse(
                store.replay(
                    deleteCore = { coreCalls++; false },
                    deleteMatrix = { matrixCalls++; true },
                )
            )
            assertEquals(1, coreCalls)
            assertEquals(1, matrixCalls)
            val remaining = store.pending().single()
            assertFalse(remaining.matrixPending)
            assertNull(remaining.matrixAccessToken)
            assertTrue(remaining.corePending)

            // 2. Subsequent retry completes Core leg and deletes the sealed file
            assertTrue(
                store.replay(
                    deleteCore = { coreCalls++; true },
                    deleteMatrix = { matrixCalls++; true },
                )
            )
            assertEquals(2, coreCalls)
            assertEquals(1, matrixCalls)
            assertTrue(store.pending().isEmpty())
            assertFalse(sealedFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun matrixPusherEnforcesSpecCapsAndTreats403And410AsTerminal() {
        val over512Pushkey = "https://push.example.org/" + "a".repeat(500)
        assertTrue(over512Pushkey.toByteArray(Charsets.UTF_8).size > NativePushValidation.MAX_MATRIX_PUSHKEY_BYTES)
        assertNull(NativePushValidation.validateMatrixPushkey(over512Pushkey))
        assertThrows(IllegalArgumentException::class.java) {
            MatrixPusherRegistration.forCoreGateway(
                coreOrigin = "https://api.kodera.io",
                pushkey = over512Pushkey,
            )
        }
        val over64AppId = "io.kodera." + "a".repeat(60)
        assertTrue(over64AppId.length > NativePushValidation.MAX_MATRIX_APP_ID_LENGTH)
        assertNull(NativePushValidation.validateMatrixAppId(over64AppId))
        assertThrows(IllegalArgumentException::class.java) {
            MatrixPusherRegistration.forCoreGateway(
                coreOrigin = "https://api.kodera.io",
                pushkey = validFcmToken,
                appId = over64AppId,
            )
        }

        // HTTP 403, 404, 410 are terminal on both MatrixSessionExchangeClient and MatrixRoomClient standalone paths.
        val responses = ArrayDeque(
            listOf(
                MatrixHttpReply(403, "{}".toByteArray()),
                MatrixHttpReply(404, "{}".toByteArray()),
                MatrixHttpReply(410, "{}".toByteArray()),
            )
        )
        val stub = MatrixHttpStub { responses.removeFirst() }
        val client = MatrixSessionExchangeClient(stub, { 0L }, { _, _ -> }, { 0.0 })
        val origin = "https://atelier.matrix.kodera.io"
        assertTrue(client.deletePusher(origin, "mtx_tok", validFcmToken))
        assertTrue(client.deletePusher(origin, "mtx_tok", validFcmToken))
        assertTrue(client.deletePusher(origin, "mtx_tok", validFcmToken))

        val standaloneResponses = ArrayDeque(
            listOf(
                MatrixHttpReply(403, "{}".toByteArray()),
                MatrixHttpReply(410, "{}".toByteArray()),
            )
        )
        val standaloneStub = MatrixHttpStub { standaloneResponses.removeFirst() }
        assertTrue(
            MatrixRoomClient.deletePusherStandalone(
                homeserverOrigin = origin,
                matrixAccessToken = "mtx_tok",
                pushkey = validFcmToken,
                loopback = LoopbackPolicy.REFUSE,
                httpStub = standaloneStub,
            )
        )
        assertTrue(
            MatrixRoomClient.deletePusherStandalone(
                homeserverOrigin = origin,
                matrixAccessToken = "mtx_tok",
                pushkey = validFcmToken,
                loopback = LoopbackPolicy.REFUSE,
                httpStub = standaloneStub,
            )
        )

        // Core DELETE treats 410 as idempotent success as well.
        WireFixture(reply = { WireReply(status = 410, body = ByteArray(0)) }).use { wire ->
            CoreRequester("https://core.test", MemoryTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                PushWakeupCoordinator(requester).deleteNativeSubscription(deviceId)
            }
        }
    }

    @Test
    fun pushCleanupStoreHonorsSerializedNamesPropagatesStorageFailuresTracksCorruptFilesAndExpiresAfterTtl() {
        // 1. Fixed versioned JSON fixture compatibility for @SerializedName R8 safety
        val fixtureId = "deadbeef".repeat(8)
        val fixedJson = """
            {
              "id": "$fixtureId",
              "app_id": "io.kodera.app",
              "pushkey": "$validFcmToken",
              "core_device_id": "$deviceId",
              "issuer": "https://id.kodera.test/realms/acme",
              "organisation_id": "$orgId",
              "matrix_homeserver_origin": "https://acme.matrix.kodera.test",
              "matrix_access_token": "mtx_fixture_tok",
              "core_pending": true,
              "matrix_pending": true,
              "created_at_ms": 1700000000000
            }
        """.trimIndent()
        val gson = com.google.gson.Gson()
        val decoded = gson.fromJson(fixedJson, PendingPushCleanup::class.java)
        assertEquals(fixtureId, decoded.id)
        assertEquals("io.kodera.app", decoded.appId)
        assertEquals(validFcmToken, decoded.pushkey)
        assertEquals(deviceId, decoded.coreDeviceId)
        assertEquals("https://id.kodera.test/realms/acme", decoded.issuer)
        assertEquals(orgId, decoded.organisationId)
        assertEquals("https://acme.matrix.kodera.test", decoded.matrixHomeserverOrigin)
        assertEquals("mtx_fixture_tok", decoded.matrixAccessToken)
        assertTrue(decoded.corePending)
        assertTrue(decoded.matrixPending)
        assertEquals(1_700_000_000_000L, decoded.createdAtMs)
        val reencoded = JsonParser.parseString(gson.toJson(decoded)).asJsonObject
        assertEquals("io.kodera.app", reencoded["app_id"].asString)
        assertEquals(deviceId, reencoded["core_device_id"].asString)
        assertEquals(1_700_000_000_000L, reencoded["created_at_ms"].asLong)

        // 2. Storage/Keystore failure propagates out of enqueue() as TokenStoreException (never swallowed)
        val brokenDir = Files.createTempDirectory("kodera-push-cleanup-fail").toFile()
        try {
            val failingKeys = object : SessionKeys {
                override fun existing(): SecretKey? = throw IllegalStateException("keystore offline")
                override fun getOrCreate(): SecretKey = throw IllegalStateException("keystore offline")
                override fun destroy() = Unit
            }
            val brokenStore = PushCleanupStore(brokenDir, failingKeys, LoopbackPolicy.REFUSE)
            assertThrows(TokenStoreException::class.java) {
                brokenStore.enqueue(decoded)
            }
        } finally {
            brokenDir.deleteRecursively()
        }

        // 3. Transient Keystore outage preserves sealed file as unresolved; permanent AEAD corruption is purged so replay never wedges!
        val dir = Files.createTempDirectory("kodera-push-cleanup-ttl").toFile()
        try {
            var nowMs = 1_700_000_000_000L
            val realKeys = SoftwareKeys()
            var transientOutage = false
            val flakyKeys = object : SessionKeys {
                override fun existing(): SecretKey? {
                    if (transientOutage) throw IllegalStateException("keystore transient outage")
                    return realKeys.existing()
                }
                override fun getOrCreate(): SecretKey {
                    if (transientOutage) throw IllegalStateException("keystore transient outage")
                    return realKeys.getOrCreate()
                }
                override fun destroy() = realKeys.destroy()
            }
            val store = PushCleanupStore(dir, flakyKeys, LoopbackPolicy.REFUSE, clockMs = { nowMs })
            val ttlRecord = PendingPushCleanup(
                id = decoded.id,
                appId = decoded.appId,
                pushkey = decoded.pushkey,
                coreDeviceId = decoded.coreDeviceId,
                issuer = decoded.issuer,
                organisationId = decoded.organisationId,
                matrixHomeserverOrigin = decoded.matrixHomeserverOrigin,
                matrixAccessToken = decoded.matrixAccessToken,
                corePending = true,
                matrixPending = true,
                createdAtMs = nowMs,
            )
            store.enqueue(ttlRecord)
            val sealedFile = File(dir, "${decoded.id}.sealed")
            assertTrue(sealedFile.isFile)

            // 3a. Transient Keystore outage leaves file on disk and reports unresolved
            transientOutage = true
            assertTrue("Transiently unreadable .sealed file must be flagged unresolved", store.hasPendingOrUnresolved())
            assertFalse("replay() must fail closed on transient Keystore outage", store.replay({ true }, { true }))
            assertTrue("Transient outage must preserve sealed file", sealedFile.isFile)
            transientOutage = false

            // 3b. Permanent AEAD/framing corruption while Keystore is healthy is purged during replay (no infinite signOutFinishing wedge)
            val corruptFile = File(dir, "corrupt99.sealed").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            assertTrue(store.hasPendingOrUnresolved())
            assertFalse(store.replay(deleteCore = { false }, deleteMatrix = { false }))
            assertFalse("Permanently corrupted file must be purged on replay", corruptFile.exists())
            assertTrue("Valid pending record remains intact", sealedFile.isFile)

            // 4. Abandoned cleanup records past bounded 7-day TTL are purged so old Matrix tokens cannot linger forever
            nowMs += PushCleanupStore.MAX_PENDING_AGE_MS - 1_000L
            assertFalse(store.replay(deleteCore = { false }, deleteMatrix = { false }))
            assertEquals(1, store.pending().size)

            nowMs += 2_000L
            var replayCalls = 0
            assertTrue(
                "Expired record beyond 7-day TTL must be purged cleanly",
                store.replay(deleteCore = { replayCalls++; false }, deleteMatrix = { replayCalls++; false }),
            )
            assertEquals(0, replayCalls)
            assertFalse(store.hasPendingOrUnresolved())
            assertTrue(store.pending().isEmpty())

            // 5. supersedeCoreCleanup clears matching Core leg (and preserves independent Matrix leg & other issuers)
            val otherDeviceId = "01935800-0000-7000-8000-000000000099"
            val coreOnly = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validFcmToken, deviceId, "https://id.kodera.test/realms/acme", null),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validFcmToken,
                coreDeviceId = deviceId,
                issuer = "https://id.kodera.test/realms/acme",
                corePending = true,
                matrixPending = false,
                createdAtMs = nowMs,
            )
            val bothLegs = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validUpEndpoint, deviceId, "https://id.kodera.test/realms/acme", "https://acme.matrix.kodera.test"),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validUpEndpoint,
                coreDeviceId = deviceId,
                issuer = "https://id.kodera.test/realms/acme",
                matrixHomeserverOrigin = "https://acme.matrix.kodera.test",
                matrixAccessToken = "mtx_leg_tok",
                corePending = true,
                matrixPending = true,
                createdAtMs = nowMs,
            )
            val otherIssuer = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validFcmToken, otherDeviceId, "https://id.kodera.test/realms/other", null),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validFcmToken,
                coreDeviceId = otherDeviceId,
                issuer = "https://id.kodera.test/realms/other",
                corePending = true,
                matrixPending = false,
                createdAtMs = nowMs,
            )
            store.enqueue(coreOnly)
            store.enqueue(bothLegs)
            store.enqueue(otherIssuer)
            assertEquals(2, store.supersedeCoreCleanup("https://id.kodera.test/realms/acme", deviceId))
            val remaining = store.pending()
            assertEquals(2, remaining.size)
            val remainingBoth = remaining.single { it.id == bothLegs.id }
            assertFalse("Core leg must be superseded", remainingBoth.corePending)
            assertTrue("Independent Matrix leg must be preserved", remainingBoth.matrixPending)
            val remainingOther = remaining.single { it.id == otherIssuer.id }
            assertTrue("Unrelated issuer/device cleanup must be untouched", remainingOther.corePending)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pushCleanupStoreSupersedeMatrixConcurrentReplayAndVanishedKeyTtlPurge() {
        val dir = Files.createTempDirectory("kodera-push-cleanup-r4").toFile()
        try {
            var nowMs = 1_700_000_000_000L
            val keys = SoftwareKeys()
            val store = PushCleanupStore(dir, keys, LoopbackPolicy.REFUSE, clockMs = { nowMs })
            val hsOrigin = "https://acme.matrix.kodera.test"
            val otherOrigin = "https://other.matrix.kodera.test"
            val issuer = "https://id.kodera.test/realms/acme"

            // 1. supersedeMatrixCleanup clears matching Matrix leg while preserving independent Core leg & unrelated entries
            val matrixOnly = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validUpEndpoint, null, issuer, hsOrigin),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validUpEndpoint,
                coreDeviceId = null,
                issuer = issuer,
                matrixHomeserverOrigin = hsOrigin,
                matrixAccessToken = "mtx_tok_1",
                corePending = false,
                matrixPending = true,
                createdAtMs = nowMs,
            )
            val bothLegs = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validUpEndpoint, deviceId, issuer, hsOrigin),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validUpEndpoint,
                coreDeviceId = deviceId,
                issuer = issuer,
                matrixHomeserverOrigin = hsOrigin,
                matrixAccessToken = "mtx_tok_2",
                corePending = true,
                matrixPending = true,
                createdAtMs = nowMs,
            )
            val unrelatedMatrix = PendingPushCleanup(
                id = PendingPushCleanup.deterministicId(NativePushValidation.DEFAULT_APP_ID, validFcmToken, null, issuer, otherOrigin),
                appId = NativePushValidation.DEFAULT_APP_ID,
                pushkey = validFcmToken,
                coreDeviceId = null,
                issuer = issuer,
                matrixHomeserverOrigin = otherOrigin,
                matrixAccessToken = "mtx_tok_3",
                corePending = false,
                matrixPending = true,
                createdAtMs = nowMs,
            )
            store.enqueue(matrixOnly)
            store.enqueue(bothLegs)
            store.enqueue(unrelatedMatrix)

            assertEquals(2, store.supersedeMatrixCleanup(hsOrigin, validUpEndpoint, NativePushValidation.DEFAULT_APP_ID))
            val afterMatrixSupersede = store.pending()
            assertEquals(2, afterMatrixSupersede.size)
            val remainingBoth = afterMatrixSupersede.single { it.id == bothLegs.id }
            assertFalse("Matrix leg must be superseded", remainingBoth.matrixPending)
            assertNull("Matrix access token must be scrubbed when matrixPending cleared", remainingBoth.matrixAccessToken)
            assertTrue("Independent Core leg must be preserved", remainingBoth.corePending)
            assertTrue(afterMatrixSupersede.any { it.id == unrelatedMatrix.id && it.matrixPending })
            store.removeById(bothLegs.id)
            store.removeById(unrelatedMatrix.id)

            // 2. Concurrent supersession during replay: while deleteMatrix runs, supersedeCoreCleanup clears corePending;
            //    replay MUST NOT write back corePending=true and MUST skip deleteCore!
            store.enqueue(bothLegs)
            var matrixDeleteCalls = 0
            var coreDeleteCalls = 0
            val replayOk = store.replay(
                deleteMatrix = {
                    matrixDeleteCalls++
                    // Concurrent registration restores Core subscription while replay is mid-flight on Matrix leg!
                    assertEquals(1, store.supersedeCoreCleanup(issuer, deviceId))
                    true
                },
                deleteCore = {
                    coreDeleteCalls++
                    true
                },
            )
            assertTrue(replayOk)
            assertEquals(1, matrixDeleteCalls)
            assertEquals("Concurrently superseded Core leg must be skipped by replay", 0, coreDeleteCalls)
            assertTrue(store.pending().isEmpty())

            // 3. Vanished Keystore key (keys.existing() == null): fresh file stays unresolved, expired (>7d mtime) is purged!
            store.enqueue(matrixOnly)
            val sealedFile = File(dir, "${matrixOnly.id}.sealed")
            assertTrue(sealedFile.isFile)
            sealedFile.setLastModified(nowMs - 1_000L)
            keys.destroy()
            assertNull(keys.existing())
            assertFalse("Fresh file with missing key stays unresolved", store.replay({ true }, { true }))
            assertTrue(sealedFile.isFile)

            nowMs += PushCleanupStore.MAX_PENDING_AGE_MS + 5_000L
            assertTrue("Expired file (>7d mtime) with vanished key must be purged", store.replay({ true }, { true }))
            assertFalse(sealedFile.exists())
            assertFalse(store.hasPendingOrUnresolved())
        } finally {
            dir.deleteRecursively()
        }
    }
}
