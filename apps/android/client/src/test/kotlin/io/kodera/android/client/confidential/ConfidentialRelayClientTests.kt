package io.kodera.android.client.confidential

import io.kodera.android.client.ConfidentialHttpMethod
import io.kodera.android.client.ConfidentialRequesterReply
import io.kodera.android.client.CoreReply
import io.kodera.android.client.CoreRequester
import io.kodera.android.client.FakeTokens
import io.kodera.android.client.Fixtures
import io.kodera.android.client.WireFixture
import io.kodera.android.client.WireReply
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileLockInterruptionException
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConfidentialRelayClientTests {

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val memberId = "01950000-0000-7000-8000-0000000000a2"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val deviceId = "01950000-0000-7000-8000-0000000000a4"
    private val targetId = "01950000-0000-7000-8000-0000000000a5"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val keyPkgId = "01950000-0000-7000-8000-0000000000a7"
    private val envId = "01950000-0000-7000-8000-0000000000a8"
    private val opId = "01950000-0000-7000-8000-0000000000a9"
    private val idemKey = "01950000-0000-7000-8000-0000000000aa"
    private val accountId = "01950000-0000-7000-8000-0000000000ab"

    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")
    private val b64Key32 = Base64.getEncoder().encodeToString(ByteArray(32) { 0x11 })
    private val b64Sig64 = Base64.getEncoder().encodeToString(ByteArray(64) { 0x22 })
    private val b64Cipher16 = Base64.getEncoder().encodeToString(ByteArray(16) { 0x33 })
    private val hex64 = "a".repeat(64)
    private val jsonHeaders = listOf("Content-Type" to "application/json", "Cache-Control" to "no-store", "X-Request-Id" to "req-1")

    private fun jsonReply(status: Int, body: String, extraHeaders: List<Pair<String, String>> = emptyList()): WireReply =
        WireReply(status, body.toByteArray(Charsets.UTF_8), jsonHeaders + extraHeaders)

    @Test fun allThirteenEndpointsRoundTripAndSendExactHeadersAndVerbatimBodies() {
        val scope = ConfidentialRelayScope(orgId, memberId)
        val signer = Ed25519ConfidentialRelaySigner(ByteArray(32) { (it + 1).toByte() })
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey("backup".toByteArray(), Kvkb1Context(orgId, accountId, 1L), ByteArray(32) { 0x77 })
        val capsuleB64 = Base64.getEncoder().encodeToString(capsule)
        val capsuleSha = ConfidentialRelayClient.sha256Hex(capsule)

        val regBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RegisterDevice, signer).body
        val revokeBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RevokeDevice(deviceId, targetId), signer).body
        val pkgBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.PublishKeyPackage(deviceId, ByteArray(32) { 5 }), signer).body
        val roomBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.CreateRoom(deviceId, channelId), signer).body
        val claimBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.ClaimKeyPackage(deviceId, roomId, targetId, 0L), signer).body
        val commitBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.CommitEpoch(deviceId, roomId, 2L, listOf(deviceId), ByteArray(16) { 7 }), signer).body
        val retireBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RetireRoomDevice(deviceId, roomId, targetId, 1L), signer).body
        val appBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.SendApplication(deviceId, roomId, 1L, ByteArray(16) { 9 }), signer).body
        val bundleBody = ConfidentialRelayRequestSigner.prepareVerificationBundle(scope, deviceId, 1L, ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 }, signer).request.body
        val backupBody = ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.PublishKeyBackup(deviceId, 1L, capsule), signer).body

        WireFixture(maxRequestBytes = 800_000, reply = { req ->
            when {
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/devices" ->
                    jsonReply(201, """{"deviceId":"$deviceId","signingKey":"$b64Key32"}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/devices/revoke" ->
                    jsonReply(200, """{"deviceId":"$targetId","revoked":true}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/key-packages" ->
                    jsonReply(201, """{"keyPackageId":"$keyPkgId","reference":"$b64Key32","expiresAt":"2026-12-25T00:00:00Z"}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms" ->
                    jsonReply(201, """{"roomId":"$roomId","algorithm":"io.kodera.mls.v1","epoch":0,"deviceIds":["$deviceId"]}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/key-packages/claims" ->
                    jsonReply(200, """{"keyPackageId":"$keyPkgId","deviceId":"$targetId","signingKey":"$b64Key32","keyPackage":"$b64Cipher16","epoch":0}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/commits" ->
                    jsonReply(201, """{"epoch":1,"commitEnvelopeId":"$envId","commitSequence":1,"headSequence":1,"deviceIds":["$deviceId"],"commitSha256":"$hex64"}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/participants/retire" ->
                    jsonReply(200, """{"epoch":1,"rekeyRequired":true}""")
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/envelopes" ->
                    jsonReply(201, """{"envelopeId":"$envId","sequence":2,"epoch":1}""")
                req.method == "GET" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/envelopes?deviceId=$deviceId&after=1" ->
                    jsonReply(
                        200,
                        """{"roomId":"$roomId","algorithm":"io.kodera.mls.v1","epoch":1,"rekeyRequired":false,"hasMore":false,"nextAfter":2,"devices":[{"deviceId":"$deviceId","signingKey":"$b64Key32"}],"envelopes":[{"id":"$envId","kind":"application","epoch":1,"sequence":2,"senderDeviceId":"$deviceId","ciphertext":"$b64Cipher16"}]}""",
                    )
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/operations/$opId" ->
                    jsonReply(
                        200,
                        """{"idempotencyKey":"$opId","roomEpoch":3,"outcome":"accepted","operation":"commit","requestEpoch":2,"epoch":3,"commitSequence":5,"commitSha256":"$hex64"}""",
                    )
                req.method == "GET" && req.target == "/api/v1/organisations/$orgId/confidential/rooms/$roomId/discovery?deviceId=$deviceId" ->
                    jsonReply(
                        200,
                        """{"roomId":"$roomId","channelId":"$channelId","epoch":1,"algorithm":"io.kodera.mls.v1","rekeyRequired":false,"deviceIds":["$deviceId"],"commitSequence":1,"commitDigest":"$hex64","acceptedAt":"2026-12-17T00:00:00Z","verificationBundles":[]}""",
                    )
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/verification-bundles" ->
                    jsonReply(201, """{"deviceId":"$deviceId","revision":1}""")
                req.method == "GET" && req.target == "/api/v1/organisations/$orgId/confidential/key-backup" ->
                    jsonReply(
                        200,
                        """{"backupEpoch":1,"kdfKind":"recovery-key","iterations":0,"capsuleSha256":"$capsuleSha","sourceDeviceId":"$deviceId","publishedAt":"2026-12-17T00:00:00Z","capsule":"$capsuleB64"}""",
                    )
                req.method == "POST" && req.target == "/api/v1/organisations/$orgId/confidential/key-backup" ->
                    jsonReply(
                        201,
                        """{"backupEpoch":1,"kdfKind":"recovery-key","iterations":0,"capsuleSha256":"$capsuleSha","sourceDeviceId":"$deviceId","publishedAt":"2026-12-17T00:00:00Z"}""",
                    )
                req.method == "DELETE" && req.target == "/api/v1/organisations/$orgId/confidential/key-backup" ->
                    WireReply(204, ByteArray(0), listOf("Cache-Control" to "no-store", "X-Kodera-Next-Backup-Epoch" to "2"))
                else -> WireReply(500, "unexpected ${req.method} ${req.target}".toByteArray(), emptyList())
            }
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = ConfidentialRelayClient(requester, enabledGate)

                assertTrue(client.registerDevice(orgId, regBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.revokeDevice(orgId, revokeBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.publishKeyPackage(orgId, pkgBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.createRoom(orgId, roomBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.claimKeyPackage(orgId, roomId, claimBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.commitEpoch(orgId, roomId, commitBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.retireRoomDevice(orgId, roomId, retireBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.sendEnvelope(orgId, roomId, appBody, idemKey) is ConfidentialRelayResult.Success)
                assertTrue(client.listEnvelopes(orgId, roomId, deviceId, 1L) is ConfidentialRelayResult.Success)

                val opRes = client.readOperation(orgId, roomId, opId, ConfidentialRecordedOperation.COMMIT_EPOCH, commitBody)
                assertTrue(opRes is ConfidentialRelayResult.Success)
                val opReq = wire.requests.last()
                assertNull("read-operation MUST omit Idempotency-Key", opReq.headers["idempotency-key"])
                assertEquals(
                    """{"operation":"commit-epoch","request":${String(commitBody, Charsets.US_ASCII)}}""",
                    String(opReq.body, Charsets.US_ASCII),
                )

                assertTrue(client.discoverRoom(orgId, roomId, deviceId) is ConfidentialRelayResult.Success)
                assertTrue(client.publishVerificationBundle(orgId, bundleBody, idemKey) is ConfidentialRelayResult.Success)
                val backupRes = client.getKeyBackup(orgId)
                assertTrue(backupRes is ConfidentialRelayResult.Success)
                assertArrayEquals(capsule, (backupRes as ConfidentialRelayResult.Success).value.capsule)
                assertTrue(client.publishKeyBackup(orgId, backupBody, idemKey) is ConfidentialRelayResult.Success)
                val discRes = client.discardKeyBackup(orgId)
                assertEquals(ConfidentialRelayResult.Success(ConfidentialKeyBackupDiscarded(2L)), discRes)

                // Every request carries Cache-Control: no-store.
                assertEquals(15, wire.requests.size)
                assertTrue(wire.requests.all { it.headers["cache-control"] == "no-store" })
            }
        }
    }

    @Test fun queryParamPathFencingRejectsDisallowedParametersBeforeTokenFetch() {
        val tokens = FakeTokens()
        WireFixture(reply = { jsonReply(200, "{}") }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val base = "/api/v1/organisations/$orgId/confidential"
                val envelopes = "$base/rooms/$roomId/envelopes"
                val discovery = "$base/rooms/$roomId/discovery"
                val commits = "$base/rooms/$roomId/commits"
                val backup = "$base/key-backup"

                val rejected = listOf(
                    envelopes to listOf("cursor" to "abc"),
                    envelopes to listOf("limit" to "50"),
                    envelopes to listOf("deviceId" to "00000000-0000-0000-0000-000000000000"),
                    envelopes to listOf("deviceId" to deviceId, "after" to "-1"),
                    envelopes to listOf("deviceId" to deviceId, "after" to "01"),
                    envelopes to listOf("deviceId" to deviceId, "after" to (CONFIDENTIAL_MAX_SAFE_INTEGER + 1L).toString()),
                    envelopes to listOf("deviceId" to deviceId, "deviceId" to deviceId),
                    discovery to listOf("deviceId" to deviceId, "after" to "0"),
                    discovery to listOf("cursor" to "abc"),
                    commits to listOf("deviceId" to deviceId),
                    backup to listOf("limit" to "10"),
                    backup to listOf("cursor" to "abc"),
                )
                for ((path, query) in rejected) {
                    assertEquals(
                        "Should refuse $path?$query",
                        ConfidentialRequesterReply.PathRefused,
                        requester.sendConfidential(ConfidentialHttpMethod.GET, path, query),
                    )
                    // Legacy standard get() also refuses confidential queries.
                    assertEquals(CoreReply.PathRefused, requester.get(path, query) { it.code })
                }
                // read-operation rejects Idempotency-Key even if valid UUID.
                assertEquals(
                    ConfidentialRequesterReply.PathRefused,
                    requester.sendConfidential(
                        ConfidentialHttpMethod.POST,
                        "$base/rooms/$roomId/operations/$opId",
                        jsonBody = "{}".toByteArray(),
                        idempotencyKey = idemKey,
                    ),
                )
                // Generic CoreRequester.get/post refuses confidential paths even without query params,
                // including 5-segment `/confidential`, uppercase org UUIDs, and mixed-case route literals!
                val upperBase = "/api/v1/organisations/${orgId.uppercase()}/confidential"
                val mixedCaseBase = "/API/V1/Organisations/${orgId.uppercase()}/CONFIDENTIAL"
                assertEquals(CoreReply.PathRefused, requester.get(base) { it.code })
                assertEquals(CoreReply.PathRefused, requester.get(upperBase) { it.code })
                assertEquals(CoreReply.PathRefused, requester.get("$upperBase/key-backup") { it.code })
                assertEquals(CoreReply.PathRefused, requester.get(mixedCaseBase) { it.code })
                assertEquals(CoreReply.PathRefused, requester.get("$mixedCaseBase/key-backup") { it.code })
                assertEquals(CoreReply.PathRefused, requester.post("/Api/v1/ORGANISATIONS/$orgId/Confidential/rooms/$roomId/commits", "{}".toByteArray()) { it.code })
                assertEquals(CoreReply.PathRefused, requester.get(backup) { it.code })
                assertEquals(CoreReply.PathRefused, requester.post(commits, "{}".toByteArray()) { it.code })
                assertEquals(0, tokens.requested.get())
                assertTrue(wire.requests.isEmpty())
            }
        }
    }

    @Test fun requestCapsAnd512KiBResponseCapEnforcedBeforeParse() {
        val tokens = FakeTokens()
        val exact512k = ByteArray(CoreRequester.CONFIDENTIAL_RESPONSE_BODY_LIMIT) { ' '.code.toByte() }
        val over512k = ByteArray(CoreRequester.CONFIDENTIAL_RESPONSE_BODY_LIMIT + 1) { ' '.code.toByte() }

        WireFixture(maxRequestBytes = 800_000, reply = { req ->
            when {
                req.target.endsWith("/discovery?deviceId=$deviceId") ->
                    WireReply(200, over512k, jsonHeaders, declaredLength = over512k.size.toLong())
                req.target.endsWith("/key-backup") ->
                    WireReply(200, over512k, jsonHeaders, chunked = true)
                req.target.endsWith("/commits") ->
                    jsonReply(201, """{"epoch":1,"commitEnvelopeId":"$envId","commitSequence":1,"headSequence":1,"commitSha256":"$hex64"}""")
                req.target.endsWith("/operations/$opId") ->
                    WireReply(404, ByteArray(0), jsonHeaders)
                else -> WireReply(200, exact512k, jsonHeaders)
            }
        }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = ConfidentialRelayClient(requester, enabledGate)

                // Standard CoreRequester.post retains 65536 B cap.
                assertEquals(CoreReply.Unsendable, requester.post("/api/v1/resource", ByteArray(65_537) { 'a'.code.toByte() }) { it.code })

                // Over-cap commit (> 786_432 B) refused BEFORE token fetch.
                assertEquals(
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.PayloadTooLarge),
                    client.commitEpoch(orgId, roomId, ByteArray(786_433) { ' '.code.toByte() }, idemKey),
                )
                assertEquals(0, tokens.requested.get())

                // Exact 786_432 B commit succeeds on the wire.
                val commitPrefix = """{"epoch":0,"pad":""""
                val commitSuffix = """"}"""
                val padLen = 786_432 - commitPrefix.length - commitSuffix.length
                val exactCommit = (commitPrefix + "a".repeat(padLen) + commitSuffix).toByteArray(Charsets.US_ASCII)
                assertEquals(786_432, exactCommit.size)
                assertTrue(client.commitEpoch(orgId, roomId, exactCommit, idemKey) is ConfidentialRelayResult.Success)

                // read-operation accepts 786_432 B signed body wrapped up to 787_456 B and maps 404 -> Unknown.
                val opResult = client.readOperation(orgId, roomId, opId, ConfidentialRecordedOperation.COMMIT_EPOCH, exactCommit)
                assertEquals(
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(ConfidentialRecordedOperation.COMMIT_EPOCH, 0L)),
                    opResult,
                )

                // Declared Content-Length > 512 KiB refused as ResponseTooLarge.
                assertEquals(
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.ResponseTooLarge),
                    client.discoverRoom(orgId, roomId, deviceId),
                )

                // Chunked streaming body > 512 KiB refused incrementally as ResponseTooLarge.
                assertEquals(
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.ResponseTooLarge),
                    client.getKeyBackup(orgId),
                )
            }
        }
    }

    @Test fun problemHeadersAnd403BodyArePreservedAndMissing2xxContentTypeFailsClosed() {
        WireFixture(reply = { req ->
            when {
                req.target.endsWith("/devices") ->
                    WireReply(201, """{"deviceId":"$deviceId","signingKey":"$b64Key32"}""".toByteArray(), listOf("Cache-Control" to "no-store"))
                req.target.endsWith("/verification-bundles") ->
                    WireReply(
                        409,
                        """{"type":"https://kodera.io/problems/conflict","title":"Refused","status":409,"request_id":"req-409"}""".toByteArray(),
                        listOf(
                            "Content-Type" to "application/problem+json",
                            "X-Request-Id" to "req-409",
                            "X-Kodera-Next-Verification-Revision" to "4",
                            "Idempotency-Replayed" to "true",
                        ),
                    )
                req.target.endsWith("/envelopes") ->
                    WireReply(
                        403,
                        """{"type":"https://kodera.io/problems/forbidden","title":"Muted","status":403,"request_id":"req-403","retry_after_s":-5}""".toByteArray(),
                        listOf("Content-Type" to "application/problem+json", "X-Request-Id" to "req-403"),
                    )
                req.target.endsWith("/key-backup") ->
                    WireReply(
                        404,
                        """{"type":"https://kodera.io/problems/not-found","title":"Gone","status":404,"request_id":"req-404"}""".toByteArray(),
                        listOf("Content-Type" to "application/problem+json", "X-Kodera-Next-Backup-Epoch" to "7"),
                    )
                else ->
                    WireReply(
                        503,
                        """{"type":"https://kodera.io/problems/service-unavailable","title":"Down","status":503,"request_id":"req-503"}""".toByteArray(),
                        listOf("Content-Type" to "application/problem+json", "Retry-After" to "12"),
                    )
            }
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val client = ConfidentialRelayClient(requester, enabledGate)
                val body = """{"a":1}""".toByteArray()

                // Missing Content-Type on 2xx -> ProtocolViolation.
                assertEquals(
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation),
                    client.registerDevice(orgId, body, idemKey),
                )

                // 409 preserves X-Kodera-Next-Verification-Revision and Idempotency-Replayed.
                val conflict = (client.publishVerificationBundle(orgId, body, idemKey) as ConfidentialRelayResult.Failure).error
                assertTrue(conflict is ConfidentialRelayError.Problem)
                val conflictProblem = (conflict as ConfidentialRelayError.Problem).problem
                assertEquals(409, conflictProblem.status)
                assertEquals(4L, conflictProblem.nextVerificationRevision)
                assertTrue(conflictProblem.idempotencyReplayed)

                // 403 body is NOT swallowed, retry_after_s is clamped >= 0.
                val forbidden = (client.sendEnvelope(orgId, roomId, body, idemKey) as ConfidentialRelayResult.Failure).error
                val forbiddenProblem = (forbidden as ConfidentialRelayError.Problem).problem
                assertEquals(403, forbiddenProblem.status)
                assertEquals(ConfidentialProblemTypes.FORBIDDEN, forbiddenProblem.type)
                assertEquals(0L, forbiddenProblem.retryAfterSeconds)

                // 404 preserves X-Kodera-Next-Backup-Epoch.
                val notFound = (client.getKeyBackup(orgId) as ConfidentialRelayResult.Failure).error
                assertEquals(7L, (notFound as ConfidentialRelayError.Problem).problem.nextBackupEpoch)

                // 503 preserves Retry-After header.
                val unavailable = (client.discoverRoom(orgId, roomId, deviceId) as ConfidentialRelayResult.Failure).error
                assertEquals(12L, (unavailable as ConfidentialRelayError.Problem).problem.retryAfterSeconds)
            }
        }
    }

    @Test fun strictEnvelopePageAndOperationOutcomeParsersRejectMalformedPayloads() {
        // Empty non-terminal page rejected.
        val emptyHasMore = """{"roomId":"$roomId","algorithm":"io.kodera.mls.v1","epoch":0,"rekeyRequired":false,"hasMore":true,"nextAfter":0,"devices":[{"deviceId":"$deviceId","signingKey":"$b64Key32"}],"envelopes":[]}"""
        assertFailsParse { ConfidentialRelayClient.parseEnvelopePage(emptyHasMore.toByteArray(), roomId, 0L) }

        // Roster on application envelope rejected.
        val appWithRoster = """{"roomId":"$roomId","algorithm":"io.kodera.mls.v1","epoch":0,"rekeyRequired":false,"hasMore":false,"nextAfter":1,"devices":[{"deviceId":"$deviceId","signingKey":"$b64Key32"}],"envelopes":[{"id":"$envId","kind":"application","epoch":0,"sequence":1,"senderDeviceId":"$deviceId","ciphertext":"$b64Cipher16","roster":[{"deviceId":"$deviceId","signingKey":"$b64Key32"}]}]}"""
        assertFailsParse { ConfidentialRelayClient.parseEnvelopePage(appWithRoster.toByteArray(), roomId, 0L) }

        // Non-increasing sequence rejected.
        val badSeq = """{"roomId":"$roomId","algorithm":"io.kodera.mls.v1","epoch":0,"rekeyRequired":false,"hasMore":false,"nextAfter":2,"devices":[{"deviceId":"$deviceId","signingKey":"$b64Key32"}],"envelopes":[{"id":"$envId","kind":"application","epoch":0,"sequence":2,"senderDeviceId":"$deviceId","ciphertext":"$b64Cipher16"}]}"""
        assertFailsParse { ConfidentialRelayClient.parseEnvelopePage(badSeq.toByteArray(), roomId, 2L) }

        // Extraneous `status` field on `accepted` commit rejected.
        val extraStatusOnAccepted = """{"idempotencyKey":"$opId","roomEpoch":2,"outcome":"accepted","operation":"commit","requestEpoch":1,"epoch":2,"commitSequence":3,"commitSha256":"$hex64","status":201}"""
        assertFailsParse { ConfidentialRelayClient.parseOperationOutcome(extraStatusOnAccepted.toByteArray(), opId) }

        // Refused with 429 rejected.
        val refused429 = """{"idempotencyKey":"$opId","roomEpoch":1,"outcome":"refused","operation":"commit","requestEpoch":1,"reason":"refused","status":429}"""
        assertFailsParse { ConfidentialRelayClient.parseOperationOutcome(refused429.toByteArray(), opId) }

        // Superseded with roomEpoch <= requestEpoch rejected.
        val badSuperseded = """{"idempotencyKey":"$opId","roomEpoch":1,"outcome":"refused","operation":"commit","requestEpoch":1,"reason":"superseded"}"""
        assertFailsParse { ConfidentialRelayClient.parseOperationOutcome(badSuperseded.toByteArray(), opId) }

        // Superseded with extraneous `status` rejected.
        val supersededWithStatus = """{"idempotencyKey":"$opId","roomEpoch":2,"outcome":"refused","operation":"commit","requestEpoch":1,"reason":"superseded","status":409}"""
        assertFailsParse { ConfidentialRelayClient.parseOperationOutcome(supersededWithStatus.toByteArray(), opId) }

        // Valid superseded passes.
        val validSuperseded = """{"idempotencyKey":"$opId","roomEpoch":2,"outcome":"refused","operation":"commit","requestEpoch":1,"reason":"superseded"}"""
        val parsedSuperseded = ConfidentialRelayClient.parseOperationOutcome(validSuperseded.toByteArray(), opId)
        assertEquals(
            ConfidentialOperationOutcome.Superseded(opId, 2L, 1L, ConfidentialRecordedOperation.COMMIT_EPOCH),
            parsedSuperseded,
        )
    }

    @Test fun disabledFeatureGateRefusesAllCallsWithoutTouchingRequester() {
        val tokens = FakeTokens()
        WireFixture(reply = { jsonReply(200, "{}") }).use { wire ->
            CoreRequester("https://core.test", tokens, wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                val releaseGate = ConfidentialRelayFeatureGate(isDebugBuild = false, flagValue = "true")
                assertFalse(releaseGate.isEnabled)
                val client = ConfidentialRelayClient(requester, releaseGate)
                assertEquals(
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.FeatureDisabled),
                    client.discoverRoom(orgId, roomId, deviceId),
                )
                assertEquals(0, tokens.requested.get())
                assertTrue(wire.requests.isEmpty())
            }
        }
    }

    @Test fun interruptedConfidentialRequestPropagatesCancellationInsteadOfTimeout() {
        // 1) Distinguish SocketTimeoutException (network timeout) from non-timeout interrupt I/O exceptions.
        assertFalse(CoreRequester.isInterruptIoException(SocketTimeoutException("read timed out")))
        assertTrue(CoreRequester.isInterruptIoException(InterruptedIOException("interrupted")))
        assertTrue(CoreRequester.isInterruptIoException(ClosedByInterruptException()))
        assertTrue(CoreRequester.isInterruptIoException(FileLockInterruptionException()))

        // 2) Live thread interruption during sendConfidential propagates CancellationException and preserves interrupt flag.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        WireFixture(reply = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            jsonReply(200, "{}")
        }).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                var caught: Throwable? = null
                var interruptedFlagAfter = false
                val worker = Thread {
                    try {
                        requester.sendConfidential(
                            ConfidentialHttpMethod.GET,
                            "/api/v1/organisations/$orgId/confidential/key-backup",
                        )
                    } catch (error: Throwable) {
                        caught = error
                        interruptedFlagAfter = Thread.currentThread().isInterrupted
                    }
                }
                worker.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                worker.interrupt()
                release.countDown()
                worker.join(5_000)

                assertTrue("Expected CancellationException on interrupted I/O, got $caught", caught is CancellationException)
                assertTrue("Thread interrupt flag must be preserved", interruptedFlagAfter)
            }
        }
    }

    @Test fun parseErrorResponseFlagsOversizedOrMalformedNextBackupEpochHeader() {
        val problem409 = """{"type":"https://kodera.io/problems/conflict","status":409,"title":"Conflict"}""".toByteArray()
        for (badHeader in listOf("9007199254740992", "0", "-1", "not-a-number")) {
            val response = io.kodera.android.client.ConfidentialHttpResponse(
                status = 409,
                rawHeaders = listOf(
                    "Content-Type" to "application/problem+json",
                    "X-Kodera-Next-Backup-Epoch" to badHeader,
                ),
                body = problem409,
            )
            val parsed = ConfidentialRelayClient.parseErrorResponse(response) as ConfidentialRelayError.Problem
            assertNull(badHeader, parsed.problem.nextBackupEpoch)
            assertTrue(badHeader, parsed.problem.nextBackupEpochMalformed)
        }
        val validResponse = io.kodera.android.client.ConfidentialHttpResponse(
            status = 409,
            rawHeaders = listOf(
                "Content-Type" to "application/problem+json",
                "X-Kodera-Next-Backup-Epoch" to "9007199254740991",
            ),
            body = problem409,
        )
        val validParsed = ConfidentialRelayClient.parseErrorResponse(validResponse) as ConfidentialRelayError.Problem
        assertEquals(9007199254740991L, validParsed.problem.nextBackupEpoch)
        assertFalse(validParsed.problem.nextBackupEpochMalformed)

        val absentResponse = io.kodera.android.client.ConfidentialHttpResponse(
            status = 409,
            rawHeaders = listOf("Content-Type" to "application/problem+json"),
            body = problem409,
        )
        val absentParsed = ConfidentialRelayClient.parseErrorResponse(absentResponse) as ConfidentialRelayError.Problem
        assertNull(absentParsed.problem.nextBackupEpoch)
        assertFalse(absentParsed.problem.nextBackupEpochMalformed)
    }

    @Test fun parseParticipantRetiredRejectsRekeyRequiredFalseFailClosed() {
        assertFailsParse {
            ConfidentialRelayClient.parseParticipantRetired("""{"epoch":1,"rekeyRequired":false}""".toByteArray())
        }
        val valid = ConfidentialRelayClient.parseParticipantRetired("""{"epoch":1,"rekeyRequired":true}""".toByteArray())
        assertEquals(ConfidentialParticipantRetired(epoch = 1L, rekeyRequired = true), valid)
    }

    private fun assertFailsParse(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected protocol violation")
        } catch (_: RuntimeException) {
            // Expected fail-closed parser refusal.
        }
    }
}
