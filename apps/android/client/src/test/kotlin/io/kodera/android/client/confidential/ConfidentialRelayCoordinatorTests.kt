package io.kodera.android.client.confidential

import io.kodera.android.client.TransportFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConfidentialRelayCoordinatorTests {

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val wrongChannelId = "01950000-0000-7000-8000-0000000000ff"
    private val deviceId = "01950000-0000-7000-8000-0000000000a4"
    private val targetId = "01950000-0000-7000-8000-0000000000a5"
    private val commitOpId = "01950000-0000-7000-8000-0000000000c1"
    private val envId1 = "01950000-0000-7000-8000-0000000000e1"
    private val envId2 = "01950000-0000-7000-8000-0000000000e2"
    private val envId3 = "01950000-0000-7000-8000-0000000000e3"
    private val keyPkgId = "01950000-0000-7000-8000-0000000000d1"

    private val ownPub = ByteArray(32) { 0x11 }
    private val targetPub = ByteArray(32) { 0x22 }
    private val ownSigningKey = Base64.getEncoder().encodeToString(ownPub)
    private val targetSigningKey = Base64.getEncoder().encodeToString(targetPub)
    private val ownRosterEntry = ConfidentialRosterEntry(deviceId, ownSigningKey, ownPub)
    private val targetRosterEntry = ConfidentialRosterEntry(targetId, targetSigningKey, targetPub)
    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")
    private val hex64 = "a".repeat(64)

    private fun signedCommitBody(epoch: Long, ciphertextBytes: ByteArray = ByteArray(16) { (epoch + 1).toByte() }): Pair<ByteArray, String> {
        val ctB64 = Base64.getEncoder().encodeToString(ciphertextBytes)
        val sha = ConfidentialRelayClient.sha256Hex(ciphertextBytes)
        val json = """{"ciphertext":"$ctB64","deviceId":"$deviceId","deviceIds":["$deviceId"],"epoch":$epoch,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 1 })}"}"""
        return json.toByteArray(Charsets.US_ASCII) to sha
    }

    private fun signedClaimBody(target: String, epoch: Long): ByteArray =
        """{"deviceId":"$deviceId","epoch":$epoch,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 2 })}","targetDeviceId":"$target"}""".toByteArray(Charsets.US_ASCII)

    private fun discoveryOk(
        room: String = roomId,
        channel: String = channelId,
        algorithm: String = "io.kodera.mls.v1",
        epoch: Long = 0L,
    ) = ConfidentialRelayResult.Success(
        ConfidentialRoomDiscovery(room, channel, epoch, algorithm, false, listOf(deviceId), 0L, hex64, "2026-12-17T00:00:00Z", emptyList())
    )

    private fun emptyPage(epoch: Long, after: Long, devices: List<ConfidentialRosterEntry> = listOf(ownRosterEntry)) =
        ConfidentialRelayResult.Success(
            ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", epoch, false, false, after, devices, emptyList())
        )

    private open class FakeRelay : ConfidentialRelayApi {
        var discoverHandler: () -> ConfidentialRelayResult<ConfidentialRoomDiscovery> = {
            ConfidentialRelayResult.Success(
                ConfidentialRoomDiscovery(
                    "01950000-0000-7000-8000-0000000000a3",
                    "01950000-0000-7000-8000-0000000000a6",
                    0L,
                    "io.kodera.mls.v1",
                    false,
                    listOf("01950000-0000-7000-8000-0000000000a4"),
                    0L,
                    "a".repeat(64),
                    "2026-12-17T00:00:00Z",
                    emptyList(),
                )
            )
        }
        var listHandler: (Long) -> ConfidentialRelayResult<ConfidentialEnvelopePage> = {
            ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
        }
        var commitHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialEpochCommitted> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        var readOpHandler: (String, ConfidentialRecordedOperation, ByteArray) -> ConfidentialRelayResult<ConfidentialOperationOutcome> = { _, op, _ ->
            ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 0L))
        }
        var claimHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialKeyPackageClaim> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        var sendHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialEnvelopeAccepted> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        var revokeHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialRevokedDevice> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        var retireHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialParticipantRetired> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        var publishVerificationHandler: (ByteArray, String) -> ConfidentialRelayResult<ConfidentialVerificationBundlePublished> = { _, _ ->
            ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.OFFLINE))
        }
        val commitCalls = AtomicInteger()
        val claimCalls = AtomicInteger()
        val readOpCalls = AtomicInteger()
        val sendCalls = AtomicInteger()
        val revokeCalls = AtomicInteger()
        val retireCalls = AtomicInteger()
        val publishVerificationCalls = AtomicInteger()
        val sendKeys = Collections.synchronizedList(mutableListOf<String>())
        val claimBodies = Collections.synchronizedList(mutableListOf<Pair<String, ByteArray>>())
        val publishVerificationKeys = Collections.synchronizedList(mutableListOf<String>())

        override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) = discoverHandler()
        override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) = listHandler(after)
        override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialEpochCommitted> {
            commitCalls.incrementAndGet()
            return commitHandler(signedBody, idempotencyKey)
        }
        override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray): ConfidentialRelayResult<ConfidentialOperationOutcome> {
            readOpCalls.incrementAndGet()
            return readOpHandler(operationId, operation, signedBody)
        }
        override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialKeyPackageClaim> {
            claimCalls.incrementAndGet()
            claimBodies.add(idempotencyKey to signedBody.copyOf())
            return claimHandler(signedBody, idempotencyKey)
        }
        override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialEnvelopeAccepted> {
            sendCalls.incrementAndGet()
            sendKeys.add(idempotencyKey)
            return sendHandler(signedBody, idempotencyKey)
        }

        override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialRevokedDevice> {
            revokeCalls.incrementAndGet()
            return revokeHandler(signedBody, idempotencyKey)
        }
        override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialParticipantRetired> {
            retireCalls.incrementAndGet()
            return retireHandler(signedBody, idempotencyKey)
        }
        override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialVerificationBundlePublished> {
            publishVerificationCalls.incrementAndGet()
            publishVerificationKeys.add(idempotencyKey)
            return publishVerificationHandler(signedBody, idempotencyKey)
        }
        override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
    }

    private open class FakeEngine : ConfidentialRoomEngine {
        var restoreHandler: (List<ConfidentialRosterEntry>) -> ConfidentialRestoreResult = { ConfidentialRestoreResult.Absent }
        var createHandler: () -> Long = { 0L }
        var joinHandler: (ConfidentialRelayEnvelope, List<ConfidentialRosterEntry>) -> Long = { env, _ -> env.epoch }
        var ingestHandler: (ConfidentialRelayEnvelope, List<ConfidentialRosterEntry>) -> ConfidentialIngestResult = { _, _ -> ConfidentialIngestResult.Skipped }
        var stageAddHandler: (ConfidentialKeyPackageClaim, List<ConfidentialRosterEntry>) -> ConfidentialPendingCommit = { _, _ -> throw UnsupportedOperationException() }
        var stageRemoveHandler: (List<String>, List<ConfidentialRosterEntry>) -> ConfidentialPendingCommit = { _, _ -> throw UnsupportedOperationException() }
        var stageRotateHandler: (List<ConfidentialRosterEntry>) -> ConfidentialPendingCommit = { throw UnsupportedOperationException() }
        var confirmHandler: (String, Long) -> Long = { _, _ -> 1L }
        var abortHandler: (String, List<ConfidentialRosterEntry>) -> Long = { _, _ -> 0L }
        var prepareAppHandler: (ByteArray) -> ByteArray = { """{"app":1}""".toByteArray() }
        var signClaimHandler: (String, Long) -> ByteArray = { target, ep ->
            """{"deviceId":"01950000-0000-7000-8000-0000000000a4","epoch":$ep,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 2 })}","targetDeviceId":"$target"}""".toByteArray()
        }
        var signRevokeHandler: (String) -> ByteArray = { target ->
            """{"deviceId":"01950000-0000-7000-8000-0000000000a4","signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 3 })}","targetDeviceId":"$target"}""".toByteArray()
        }
        var signRetireHandler: (String, Long) -> ByteArray = { target, ep ->
            """{"deviceId":"01950000-0000-7000-8000-0000000000a4","epoch":$ep,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 4 })}","targetDeviceId":"$target"}""".toByteArray()
        }
        var prepareVerificationHandler: (Long) -> PreparedVerificationBundle = { rev ->
            val signer = Ed25519ConfidentialRelaySigner(ByteArray(32) { 0x01 })
            ConfidentialRelayRequestSigner.prepareVerificationBundle(
                scope = ConfidentialRelayScope(
                    "01950000-0000-7000-8000-0000000000a1",
                    "01950000-0000-7000-8000-0000000000a2",
                ),
                deviceId = "01950000-0000-7000-8000-0000000000a4",
                revision = rev,
                masterSeed = ByteArray(32) { 0x11 },
                selfSigningSeed = ByteArray(32) { 0x22 },
                signer = signer,
            )
        }
        var haltHandler: (ConfidentialRoomStop) -> Boolean = { true }
        var ownCrossSigningMasterKeyHandler: () -> String? = { null }
        var currentGroupDeviceIdsHandler: () -> Set<String>? = { setOf("01950000-0000-7000-8000-0000000000a4") }
        var sealedStop: ConfidentialRoomStop? = null

        val confirmCalls = AtomicInteger()
        val abortCalls = AtomicInteger()
        val signClaimCalls = AtomicInteger()
        val rotateCalls = AtomicInteger()
        val removeCalls = AtomicInteger()
        val preparedRevisions = Collections.synchronizedList(mutableListOf<Long>())
        val haltedStops = Collections.synchronizedList(mutableListOf<ConfidentialRoomStop>())
        val restoredRosters = Collections.synchronizedList(mutableListOf<List<ConfidentialRosterEntry>>())

        override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>): ConfidentialRestoreResult {
            restoredRosters.add(roster.toList())
            return restoreHandler(roster)
        }
        override fun create(roomId: String) = createHandler()
        override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = joinHandler(welcome, roster)
        override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = ingestHandler(envelope, roster)
        override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = stageAddHandler(target, roster)
        override fun stageRemove(roomId: String, targetDeviceIds: List<String>, roster: List<ConfidentialRosterEntry>): ConfidentialPendingCommit {
            removeCalls.incrementAndGet()
            return stageRemoveHandler(targetDeviceIds, roster)
        }
        override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>): ConfidentialPendingCommit {
            rotateCalls.incrementAndGet()
            return stageRotateHandler(roster)
        }
        override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long): Long {
            confirmCalls.incrementAndGet()
            return confirmHandler(pendingCommitId, sequence)
        }
        override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>): Long {
            abortCalls.incrementAndGet()
            return abortHandler(pendingCommitId, roster)
        }
        override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = prepareAppHandler(plaintext)
        override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long): ByteArray {
            signClaimCalls.incrementAndGet()
            return signClaimHandler(targetDeviceId, epoch)
        }
        override fun signRevokeDevice(targetDeviceId: String): ByteArray = signRevokeHandler(targetDeviceId)
        override fun signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: Long): ByteArray =
            signRetireHandler(targetDeviceId, epoch)
        override fun prepareVerificationBundle(revision: Long): PreparedVerificationBundle {
            preparedRevisions.add(revision)
            return prepareVerificationHandler(revision)
        }
        override fun ownCrossSigningMasterKeyBase64(): String? = ownCrossSigningMasterKeyHandler()
        override fun currentGroupDeviceIds(roomId: String): Set<String>? = currentGroupDeviceIdsHandler()
        override fun halt(roomId: String, stop: ConfidentialRoomStop): Boolean {
            haltedStops.add(stop)
            val ok = haltHandler(stop)
            if (ok) sealedStop = stop
            return ok
        }
        override fun readStop(roomId: String): ConfidentialRoomStop? = sealedStop
    }

    @Test fun krs1MatchesExactHardcodedGoldenBytes() {
        assertArrayEquals(
            byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x01),
            ConfidentialKrs1.encode(ConfidentialRoomStop.RE_ADMISSION_REQUIRED),
        )
        assertArrayEquals(
            byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x02),
            ConfidentialKrs1.encode(ConfidentialRoomStop.CATCH_UP_REQUIRED),
        )
        assertEquals(
            ConfidentialRoomStop.RE_ADMISSION_REQUIRED,
            ConfidentialKrs1.decode(byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x01)),
        )
        assertEquals(
            ConfidentialRoomStop.CATCH_UP_REQUIRED,
            ConfidentialKrs1.decode(byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x02)),
        )
        assertNull(ConfidentialKrs1.decode(byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x00)))
        assertNull(ConfidentialKrs1.decode(byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x03)))
        assertNull(ConfidentialKrs1.decode(byteArrayOf(0x4b, 0x52, 0x53, 0x31)))
    }

    @Test fun threeOperationsSerializeStrictlyFifoWithZeroSleep() {
        val op1Entered = CountDownLatch(1)
        val releaseOp1 = CountDownLatch(1)
        val op2Queued = CountDownLatch(1)
        val op3Queued = CountDownLatch(1)
        val enqueuedCount = AtomicInteger()
        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val currentCaller = ThreadLocal<String>()

        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk() }
            listHandler = { after ->
                val caller = currentCaller.get() ?: "unknown"
                executionOrder.add(caller)
                if (caller == "op1") {
                    op1Entered.countDown()
                    assertTrue(releaseOp1.await(5, TimeUnit.SECONDS))
                }
                emptyPage(0L, after)
            }
        }
        val engine = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(0L) }
        }
        val coordinator = ConfidentialRelayCoordinator(
            organisationId = orgId,
            roomId = roomId,
            channelId = channelId,
            deviceId = deviceId,
            signingKey = ownSigningKey,
            relay = relay,
            engine = engine,
            claimStore = InMemoryConfidentialClaimKeyStore(),
            persistence = InMemoryConfidentialRoomPersistence(),
            featureGate = enabledGate,
            onWaiterEnqueued = {
                when (enqueuedCount.incrementAndGet()) {
                    1 -> op2Queued.countDown()
                    2 -> op3Queued.countDown()
                }
            },
        )

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit<ConfidentialCoordinatorSnapshot> {
                currentCaller.set("op1")
                coordinator.sync()
            }
            assertTrue(op1Entered.await(5, TimeUnit.SECONDS))

            val f2 = pool.submit<ConfidentialCoordinatorSnapshot> {
                currentCaller.set("op2")
                coordinator.sync()
            }
            assertTrue(op2Queued.await(5, TimeUnit.SECONDS))

            val f3 = pool.submit<ConfidentialCoordinatorSnapshot> {
                currentCaller.set("op3")
                coordinator.sync()
            }
            assertTrue(op3Queued.await(5, TimeUnit.SECONDS))

            releaseOp1.countDown()
            assertEquals(ConfidentialRoomPhase.READY, f1.get(5, TimeUnit.SECONDS).phase)
            assertEquals(ConfidentialRoomPhase.READY, f2.get(5, TimeUnit.SECONDS).phase)
            assertEquals(ConfidentialRoomPhase.READY, f3.get(5, TimeUnit.SECONDS).phase)
            assertEquals(listOf("op1", "op2", "op3"), executionOrder)
        } finally {
            releaseOp1.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun queuedOperationCancellationThrowsCancellationExceptionWithoutExecuting() {
        val op1Entered = CountDownLatch(1)
        val releaseOp1 = CountDownLatch(1)
        val op2Queued = CountDownLatch(1)
        val calls = AtomicInteger()

        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk() }
            listHandler = { after ->
                if (calls.incrementAndGet() == 1) {
                    op1Entered.countDown()
                    releaseOp1.await(5, TimeUnit.SECONDS)
                }
                emptyPage(0L, after)
            }
        }
        val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(0L) } }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            onWaiterEnqueued = { op2Queued.countDown() },
        )

        val t1 = Thread { coordinator.sync() }
        var op2Error: Throwable? = null
        val t2 = Thread {
            try {
                coordinator.sync()
            } catch (e: Throwable) {
                op2Error = e
            }
        }
        t1.start()
        assertTrue(op1Entered.await(5, TimeUnit.SECONDS))
        t2.start()
        assertTrue(op2Queued.await(5, TimeUnit.SECONDS))
        t2.interrupt()
        t2.join(5_000)
        releaseOp1.countDown()
        t1.join(5_000)

        assertTrue("Expected CancellationException, got $op2Error", op2Error is CancellationException)
        assertEquals("Cancelled waiter must not execute", 1, calls.get())
    }

    @Test fun stagedCommitNeverAbortsOnUnknownOrUndecided409And403AndPreservesClaimSlot() {
        val (commitBody, _) = signedCommitBody(epoch = 2L)
        val claimKey = "01950000-0000-7000-8000-0000000000f1"
        val claimStore = InMemoryConfidentialClaimKeyStore()
        claimStore.retainOrLoad(roomId, targetId, 2L) {
            ConfidentialRetainedClaim(claimKey, signedClaimBody(targetId, 2L))
        }
        claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)))
        val pending = ConfidentialPendingCommit(
            id = commitOpId,
            commitRequestBody = commitBody,
        )

        val undecidedErrors = listOf(
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409)),
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403)),
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.OPERATION_CAP, 429)),
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.SERVICE_UNAVAILABLE, 503)),
            ConfidentialRelayError.Transport(TransportFailure.TIMEOUT),
        )

        for (postErr in undecidedErrors) {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(epoch = 2L, after = after) }
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(postErr) }
                readOpHandler = { _, op, _ ->
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L))
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = pending) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val settlement = coordinator.publishPendingCommit(pending)
            assertTrue("Expected RetainedUndecided for $postErr, got $settlement", settlement is CommitSettlement.RetainedUndecided)
            assertEquals("Must NEVER abort on unknown", 0, engine.abortCalls.get())
            assertEquals(0, engine.confirmCalls.get())
            assertNotNull("Claim slot MUST be preserved when commit is undecided", claimStore.load(roomId, targetId, 2L))
        }

        // Now verify recorded 403 refusal DOES abort and settle the claim slot with exact expectedKey.
        val relayRefused = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 2L) }
            listHandler = { after -> emptyPage(epoch = 2L, after = after) }
            commitHandler = { _, _ ->
                ConfidentialRelayResult.Failure(ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403)))
            }
            readOpHandler = { id, _, _ ->
                ConfidentialRelayResult.Success(
                    ConfidentialOperationOutcome.Refused(id, 2L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH, 403)
                )
            }
        }
        val engineRefused = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = pending) }
            abortHandler = { _, _ -> 2L }
        }
        val coordinatorRefused = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relayRefused, engineRefused,
            claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
        )
        val aborted = coordinatorRefused.publishPendingCommit(pending)
        assertEquals(CommitSettlement.Aborted(ConfidentialCommitAbortReason.Forbidden), aborted)
        assertEquals(1, engineRefused.abortCalls.get())
        assertNull("Claim slot MUST be settled on verified refusal abort", claimStore.load(roomId, targetId, 2L))
    }

    @Test fun publishPendingCommitEnforcesChannelBindingAndLatchesMismatch() {
        val (commitBody, _) = signedCommitBody(epoch = 1L)
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(channel = wrongChannelId) }
        }
        val engine = FakeEngine()
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )
        val settlement = coordinator.publishPendingCommit(ConfidentialPendingCommit(commitOpId, commitBody))
        assertEquals(CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.CHANNEL_MISMATCH), settlement)
        assertEquals("Must never publish when channel mismatches", 0, relay.commitCalls.get())
        assertTrue(coordinator.snapshot().channelMismatch)

        // Mismatch stays latched even if discovery later changes.
        relay.discoverHandler = { discoveryOk(channel = channelId) }
        assertEquals(ConfidentialRoomFailure.CHANNEL_MISMATCH, coordinator.sync().failure)
    }

    @Test fun withheldParkedRestoreHandlesAcceptedRefusedAndUnknown() {
        val (commitBody, commitSha) = signedCommitBody(epoch = 2L)
        val claimKey = "01950000-0000-7000-8000-0000000000f2"

        // 1) Accepted: fetches recorded roster via listEnvelopes(after = commitSeq - 1), 0 commitEpoch attempts!
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey, signedClaimBody(targetId, 2L)) }
            claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)))
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
            )
            val recordedRoster = listOf(ownRosterEntry, targetRosterEntry)
            val listAfters = mutableListOf<Long>()
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 3L) }
                listHandler = { after ->
                    listAfters.add(after)
                    when (after) {
                        0L -> emptyPage(epoch = 3L, after = 0L, devices = listOf(ownRosterEntry))
                        9L -> ConfidentialRelayResult.Success(
                            ConfidentialEnvelopePage(
                                roomId, "io.kodera.mls.v1", 3L, false, false, 10L, recordedRoster,
                                listOf(
                                    ConfidentialRelayEnvelope(
                                        envId1, ConfidentialEnvelopeKind.COMMIT, 3L, 10L, deviceId,
                                        ByteArray(16) { 3 }, recordedRoster,
                                    )
                                ),
                            )
                        )
                        else -> emptyPage(epoch = 3L, after = after, devices = recordedRoster)
                    }
                }
                readOpHandler = { id, _, _ ->
                    ConfidentialRelayResult.Success(
                        ConfidentialOperationOutcome.AcceptedCommit(id, 3L, 2L, 3L, 10L, commitSha)
                    )
                }
            }
            var restoreCount = 0
            val engine = FakeEngine().apply {
                restoreHandler = { roster ->
                    restoreCount++
                    if (restoreCount == 1) ConfidentialRestoreResult.Withheld(2L, parked)
                    else if (roster == recordedRoster && restoreCount == 2) {
                        ConfidentialRestoreResult.State(2L, pendingCommit = ConfidentialPendingCommit(commitOpId, commitBody))
                    } else {
                        ConfidentialRestoreResult.State(3L, confirmedSequence = 10L)
                    }
                }
                confirmHandler = { _, _ -> 3L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val snap = coordinator.sync()
            assertEquals("Withheld accepted must use 0 commitEpoch publish calls", 0, relay.commitCalls.get())
            assertTrue("Must query recorded roster at commitSequence - 1 (9)", 9L in listAfters)
            assertEquals(1, engine.confirmCalls.get())
            assertNull("Claim slot settled after withheld accepted confirm", claimStore.load(roomId, targetId, 2L))
            assertEquals(3L, snap.epoch)
        }

        // 2) Refused/Superseded: aborts parked commit and settles claim targets.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey, signedClaimBody(targetId, 2L)) }
            claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)))
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
            )
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 3L) }
                listHandler = { after -> emptyPage(epoch = 3L, after = after) }
                readOpHandler = { id, _, _ ->
                    ConfidentialRelayResult.Success(
                        ConfidentialOperationOutcome.Superseded(id, 3L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH)
                    )
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.Withheld(2L, parked) }
                abortHandler = { _, _ -> 2L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val snap = coordinator.sync()
            assertEquals(ConfidentialRoomFailure.CONFLICT, snap.failure)
            assertEquals(1, engine.abortCalls.get())
            assertNull(claimStore.load(roomId, targetId, 2L))
        }

        // 3) Unknown: verifies target's accepted claim via readOperation(claim-key-package) + re-claims + publishes.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey, signedClaimBody(targetId, 2L)) }
            claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)))
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
            )
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                var listStep = 0
                listHandler = { after ->
                    listStep++
                    if (listStep == 1) emptyPage(epoch = 2L, after = after)
                    else ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", 3L, false, false, 4L,
                            listOf(ownRosterEntry, targetRosterEntry),
                            listOf(
                                ConfidentialRelayEnvelope(
                                    envId1, ConfidentialEnvelopeKind.COMMIT, 3L, 4L, deviceId,
                                    ByteArray(16) { 3 }, listOf(ownRosterEntry, targetRosterEntry),
                                )
                            ),
                        )
                    )
                }
                readOpHandler = { id, op, _ ->
                    if (op == ConfidentialRecordedOperation.COMMIT_EPOCH) {
                        ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L))
                    } else {
                        ConfidentialRelayResult.Success(
                            ConfidentialOperationOutcome.AcceptedClaim(id, 2L, 2L, 2L, targetId, keyPkgId)
                        )
                    }
                }
                claimHandler = { _, _ ->
                    ConfidentialRelayResult.Success(
                        ConfidentialKeyPackageClaim(keyPkgId, targetId, targetSigningKey, targetPub, ByteArray(32) { 4 }, 2L)
                    )
                }
                commitHandler = { _, _ ->
                    ConfidentialRelayResult.Success(
                        ConfidentialEpochCommitted(3L, envId1, 4L, 4L, listOf(deviceId, targetId), commitSha)
                    )
                }
            }
            var restoreCount = 0
            val engine = FakeEngine().apply {
                restoreHandler = {
                    restoreCount++
                    when (restoreCount) {
                        1 -> ConfidentialRestoreResult.Withheld(2L, parked)
                        2 -> ConfidentialRestoreResult.State(2L, pendingCommit = ConfidentialPendingCommit(commitOpId, commitBody))
                        else -> ConfidentialRestoreResult.State(3L, confirmedSequence = 4L)
                    }
                }
                confirmHandler = { _, _ -> 3L }
                ingestHandler = { _, _ -> ConfidentialIngestResult.EpochAdvanced(3L) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val snap = coordinator.sync()
            assertEquals(ConfidentialRoomPhase.READY, snap.phase)
            assertEquals(1, relay.claimCalls.get())
            assertEquals(1, relay.commitCalls.get())
            assertNull(claimStore.load(roomId, targetId, 2L))
        }
    }

    @Test fun durableCursorRollsBackOnPersistenceFailureAndIncompleteDrainClearsReady() {
        val env1 = ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.APPLICATION, 1L, 1L, targetId, ByteArray(16) { 5 })
        val env2 = ConfidentialRelayEnvelope(envId2, ConfidentialEnvelopeKind.APPLICATION, 1L, 2L, targetId, ByteArray(16) { 6 })
        var failSecondPersist = true

        val persistence = object : ConfidentialRoomPersistence {
            override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long): ConfidentialPersistenceAck {
                if (cursor == 2L && failSecondPersist) return ConfidentialPersistenceAck.Unavailable
                return ConfidentialPersistenceAck.Committed(epoch, cursor)
            }
            override fun readHaltObligation(roomId: String) = ConfidentialHaltReadResult.None
            override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop) = true
            override fun clearHaltObligation(roomId: String) = Unit
        }
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 1L) }
            listHandler = { after ->
                when (after) {
                    0L -> ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 1L, false, true, 1L, listOf(ownRosterEntry), listOf(env1))
                    )
                    1L -> ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 1L, false, false, 2L, listOf(ownRosterEntry), listOf(env2))
                    )
                    else -> emptyPage(1L, after)
                }
            }
        }
        val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
        )

        val failedSnap = coordinator.sync()
        assertEquals(ConfidentialRoomPhase.ERROR, failedSnap.phase)
        assertEquals(ConfidentialRoomFailure.STORAGE, failedSnap.failure)
        assertEquals("durableCursor must stay at 1 after seq 2 failed", 1L, failedSnap.durableCursor)
        assertEquals("cursor must roll back to durableCursor", 1L, failedSnap.cursor)

        // Incomplete drain (pageBudget = 1) clears READY readiness.
        failSecondPersist = false
        val budgeted = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
            pageBudget = 1,
        )
        val partialSnap = budgeted.sync()
        assertTrue("Incomplete drain must not report READY", partialSnap.phase != ConfidentialRoomPhase.READY)
        assertEquals(1L, partialSnap.durableCursor)
    }

    @Test fun joinCancellationPropagatesWithoutHaltingIntoCatchUpRequired() {
        val oldWelcome = ConfidentialRelayEnvelope(
            envId1, ConfidentialEnvelopeKind.WELCOME, 1L, 1L, targetId, ByteArray(16) { 7 }, roster = null,
        )
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 5L) }
            listHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 5L, false, false, 1L, listOf(ownRosterEntry), listOf(oldWelcome))
                )
            }
        }
        val engine = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.Absent }
            joinHandler = { _, _ -> throw CancellationException("cancelled mid-join") }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )

        try {
            coordinator.sync()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertNull("Cancellation must NOT latch catchUpRequired terminal stop", coordinator.snapshot().terminalStop)
        assertTrue("Engine halt must NOT be called on cancellation", engine.haltedStops.isEmpty())

        // InterruptedException inside engine.join() ALSO propagates as CancellationException without halting!
        engine.joinHandler = { _, _ -> throw InterruptedException("interrupted mid-join") }
        try {
            coordinator.sync()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Clear thread interrupt flag for subsequent assertions.
            Thread.interrupted()
        }
        assertNull(coordinator.snapshot().terminalStop)
        assertTrue(engine.haltedStops.isEmpty())

        // Transient STORAGE / unknown RuntimeException from join does NOT permanently halt into catchUpRequired!
        engine.joinHandler = { _, _ -> throw ConfidentialEngineException(ConfidentialEngineRefusal.STORAGE) }
        val storageSnap = coordinator.sync()
        assertEquals(ConfidentialRoomFailure.STORAGE, storageSnap.failure)
        assertNull(storageSnap.terminalStop)
        assertTrue(engine.haltedStops.isEmpty())

        engine.joinHandler = { _, _ -> throw IllegalStateException("transient host fault") }
        val transientSnap = coordinator.sync()
        assertEquals(ConfidentialRoomFailure.STORAGE, transientSnap.failure)
        assertNull(transientSnap.terminalStop)
        assertTrue(engine.haltedStops.isEmpty())

        // SocketTimeoutException (a subclass of InterruptedIOException) MUST NOT map to CancellationException
        // and MUST NOT set the thread interrupt flag!
        engine.joinHandler = { _, _ -> throw SocketTimeoutException("read timed out") }
        val timeoutSnap = coordinator.sync()
        assertEquals(ConfidentialRoomFailure.STORAGE, timeoutSnap.failure)
        assertFalse("SocketTimeoutException must NOT set thread interrupt flag", Thread.currentThread().isInterrupted)
        assertNull(timeoutSnap.terminalStop)
        assertTrue(engine.haltedStops.isEmpty())

        // Definite membership/crypto refusal from join on older welcome without roster DOES halt into catchUpRequired!
        engine.joinHandler = { _, _ -> throw ConfidentialEngineException(ConfidentialEngineRefusal.UNAUTHORISED) }
        val haltedSnap = coordinator.sync()
        assertEquals(ConfidentialRoomStop.CATCH_UP_REQUIRED, haltedSnap.terminalStop)
        assertEquals(ConfidentialRoomFailure.CATCH_UP_REQUIRED, haltedSnap.failure)
        assertEquals(listOf(ConfidentialRoomStop.CATCH_UP_REQUIRED), engine.haltedStops)
    }

    @Test fun readmissionNewerWelcomeHaltsPermanently() {
        val newerWelcome = ConfidentialRelayEnvelope(
            envId2, ConfidentialEnvelopeKind.WELCOME, 4L, 5L, targetId, ByteArray(16) { 8 }, roster = listOf(ownRosterEntry),
        )
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 4L) }
            listHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 4L, false, false, 5L, listOf(ownRosterEntry), listOf(newerWelcome))
                )
            }
        }
        val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(2L) } }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )

        val snap = coordinator.sync()
        assertEquals(ConfidentialRoomStop.RE_ADMISSION_REQUIRED, snap.terminalStop)
        assertEquals(ConfidentialRoomFailure.RE_ADMISSION_REQUIRED, snap.failure)
    }

    @Test fun addDeviceBounded410RecoveryVerbatimClaimRetryMismatchedClaimAnd404() {
        // 1) Verbatim claim retry: 1 sign call across two addDevice calls when first fails transiently,
        //    and mismatched 200 claim preserves claim slot.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            var attempt = 0
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after) }
                claimHandler = { _, _ ->
                    attempt++
                    if (attempt == 1) {
                        ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.TIMEOUT))
                    } else {
                        // Mismatched epoch (99 != 1) -> MUST preserve slot!
                        ConfidentialRelayResult.Success(
                            ConfidentialKeyPackageClaim(keyPkgId, targetId, targetSigningKey, targetPub, ByteArray(16) { 5 }, 99L)
                        )
                    }
                }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.addDevice(targetId))
            assertFalse(coordinator.addDevice(targetId))
            assertEquals("Verbatim retry must sign claim-key-package only ONCE", 1, engine.signClaimCalls.get())
            assertEquals(relay.claimBodies[0].first, relay.claimBodies[1].first)
            assertArrayEquals(relay.claimBodies[0].second, relay.claimBodies[1].second)
            assertNotNull("Mismatched 200 claim MUST preserve slot", claimStore.load(roomId, targetId, 1L))
        }

        // 2) Generic 410 (not typed package-unavailable) does NOT rotate and preserves slot.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after) }
                claimHandler = { _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(410)) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.addDevice(targetId))
            assertEquals("Generic 410 must NOT trigger rotate", 0, engine.rotateCalls.get())
            assertNotNull("Generic 410 must preserve claim slot", claimStore.load(roomId, targetId, 1L))
        }

        // 3) Typed 410 package-unavailable: max 1 rotate, max 2 claims -> conflict on second 410.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            val (rotateBody, rotateSha) = signedCommitBody(epoch = 1L)
            var currentEpoch = 1L
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = currentEpoch) }
                listHandler = { after ->
                    if (currentEpoch == 2L && after < 1L) {
                        ConfidentialRelayResult.Success(
                            ConfidentialEnvelopePage(
                                roomId, "io.kodera.mls.v1", 2L, false, false, 1L, listOf(ownRosterEntry),
                                listOf(
                                    ConfidentialRelayEnvelope(
                                        envId1, ConfidentialEnvelopeKind.COMMIT, 2L, 1L, deviceId,
                                        ByteArray(16) { 2 }, listOf(ownRosterEntry),
                                    )
                                ),
                            )
                        )
                    } else {
                        emptyPage(currentEpoch, after)
                    }
                }
                claimHandler = { _, _ ->
                    ConfidentialRelayResult.Failure(
                        ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.PACKAGE_UNAVAILABLE, 410))
                    )
                }
                commitHandler = { _, _ ->
                    currentEpoch = 2L
                    ConfidentialRelayResult.Success(
                        ConfidentialEpochCommitted(2L, envId1, 1L, 1L, listOf(deviceId), rotateSha)
                    )
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(currentEpoch) }
                stageRotateHandler = { ConfidentialPendingCommit(commitOpId, rotateBody) }
                confirmHandler = { _, _ -> 2L }
                ingestHandler = { _, _ -> ConfidentialIngestResult.EpochAdvanced(2L) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.addDevice(targetId))
            assertEquals("Max 1 rotate", 1, engine.rotateCalls.get())
            assertEquals("Max 2 claims", 2, relay.claimCalls.get())
            assertEquals(ConfidentialRoomFailure.CONFLICT, coordinator.snapshot().failure)
        }

        // 4) Typed 404 not-found settles claim slot and reports DEVICE_UNAVAILABLE.
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after) }
                claimHandler = { _, _ ->
                    ConfidentialRelayResult.Failure(
                        ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.NOT_FOUND, 404))
                    )
                }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.addDevice(targetId))
            assertEquals(ConfidentialRoomFailure.DEVICE_UNAVAILABLE, coordinator.snapshot().failure)
            assertNull(claimStore.load(roomId, targetId, 1L))
        }
    }

    @Test fun applicationSendRetriesWithSingleIdempotencyKeyAndStopsImmediatelyOn4xx503ProtocolAndPayload() {
        // Retries up to 3 attempts on transient transport error with identical Idempotency-Key.
        run {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after) }
                sendHandler = { _, _ ->
                    if (sendCalls.get() < 3) ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.TIMEOUT))
                    else ConfidentialRelayResult.Success(ConfidentialEnvelopeAccepted(envId3, 9L, 1L))
                }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(ConfidentialRoomPhase.READY, coordinator.sync().phase)
            val accepted = coordinator.sendApplication("hello".toByteArray())
            assertEquals(9L, accepted?.sequence)
            assertEquals(3, relay.sendCalls.get())
            assertEquals(1, relay.sendKeys.toSet().size)
        }

        // Immediate stop (1 attempt only) on TLS, auth challenge, 403, 503, ProtocolViolation, PayloadTooLarge.
        val stopErrors = listOf(
            ConfidentialRelayError.Transport(TransportFailure.TLS),
            ConfidentialRelayError.Transport(TransportFailure.AUTHENTICATION_CHALLENGE),
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403)),
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.SERVICE_UNAVAILABLE, 503)),
            ConfidentialRelayError.ProtocolViolation,
            ConfidentialRelayError.PayloadTooLarge,
        )
        for (err in stopErrors) {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after) }
                sendHandler = { _, _ -> ConfidentialRelayResult.Failure(err) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(ConfidentialRoomPhase.READY, coordinator.sync().phase)
            assertNull(coordinator.sendApplication("hello".toByteArray()))
            assertEquals("Must stop immediately on $err", 1, relay.sendCalls.get())
        }
    }

    @Test fun persistProgressRejectsMismatchedEpochAndUndersizedCursor() {
        val env = ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.APPLICATION, 1L, 5L, targetId, ByteArray(16) { 3 })
        val badAcks = listOf(
            ConfidentialPersistenceAck.Committed(epoch = 99L, cursor = 5L),
            ConfidentialPersistenceAck.Committed(epoch = 1L, cursor = 4L),
            ConfidentialPersistenceAck.VerifiedReplay(epoch = 99L, persistedCursor = 5L),
            ConfidentialPersistenceAck.VerifiedReplay(epoch = 1L, persistedCursor = 1L),
            ConfidentialPersistenceAck.VerifiedReplay(epoch = 1L, persistedCursor = 3L), // durable=2, newCursor=5 -> 3 < 5 rejected!
        )
        for (badAck in badAcks) {
            val persistence = object : ConfidentialRoomPersistence {
                override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long) = badAck
                override fun readHaltObligation(roomId: String) = ConfidentialHaltReadResult.None
                override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop) = true
                override fun clearHaltObligation(roomId: String) = Unit
            }
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 1L, false, false, 5L, listOf(ownRosterEntry), listOf(env))
                    )
                }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
                initialCursor = 2L,
            )
            val snap = coordinator.sync()
            assertEquals("Expected STORAGE for $badAck", ConfidentialRoomFailure.STORAGE, snap.failure)
            assertEquals("durableCursor must not advance on bad ack $badAck", 2L, snap.durableCursor)
        }
    }

    @Test fun publishPendingCommitRejectsStaleOrUnbackedCommitViaFreshAuthoritativeRestore() {
        val (commitBody, _) = signedCommitBody(epoch = 2L)
        val (otherBody, _) = signedCommitBody(epoch = 2L, ciphertextBytes = ByteArray(16) { 0x99.toByte() })
        val pending = ConfidentialPendingCommit(commitOpId, commitBody)

        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 2L) }
            listHandler = { after -> emptyPage(epoch = 2L, after = after) }
        }
        // Restored engine has NO pending commit -> refuses to publish.
        val engineNoPending = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = null) } }
        val c1 = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engineNoPending,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )
        assertEquals(CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.CONFLICT), c1.publishPendingCommit(pending))
        assertEquals(0, relay.commitCalls.get())

        // Restored engine has DIFFERENT commit body for same id -> refuses to publish.
        val engineMismatch = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = ConfidentialPendingCommit(commitOpId, otherBody)) }
        }
        val c2 = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engineMismatch,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )
        assertEquals(CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.CONFLICT), c2.publishPendingCommit(pending))
        assertEquals(0, relay.commitCalls.get())
    }

    @Test fun messageDeliveredEnforcesDurableTwoPhaseHandoffAndAcknowledgement() {
        val env = ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.APPLICATION, 1L, 3L, targetId, ByteArray(16) { 9 })
        val deliveredMessages = mutableListOf<ConfidentialDeliveredMessage>()
        val ackedSequences = mutableListOf<Long>()
        val retiredCalls = mutableListOf<Pair<Long, List<ConfidentialDeliveryReceipt>>>()
        val eventOrder = mutableListOf<String>()
        val expectedReceipt = ConfidentialDeliveryReceipt(3L, "mls:3:$hex64", hex64)
        var returnedReceipts: List<ConfidentialDeliveryReceipt>? = null
        var acceptAck = true
        var emitPin = true

        val persistence = object : ConfidentialRoomPersistence {
            override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long) =
                ConfidentialPersistenceAck.Committed(epoch, cursor, hasHistoryPin = emitPin)
            override fun didDeliverVisibleHistory(
                roomId: String,
                sequence: Long,
                visibleReceipts: List<ConfidentialDeliveryReceipt>,
            ): Boolean {
                eventOrder.add("retire:$sequence")
                retiredCalls.add(sequence to visibleReceipts)
                return visibleReceipts == listOf(expectedReceipt)
            }
            override fun readHaltObligation(roomId: String) = ConfidentialHaltReadResult.None
            override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop) = true
            override fun clearHaltObligation(roomId: String) = Unit
        }
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 1L) }
            listHandler = { after ->
                if (after < 3L) {
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 1L, false, false, 3L, listOf(ownRosterEntry), listOf(env))
                    )
                } else emptyPage(1L, after)
            }
        }
        val engine = object : FakeEngine() {
            init {
                restoreHandler = { ConfidentialRestoreResult.State(1L) }
                ingestHandler = { _, _ -> ConfidentialIngestResult.MessageDelivered(3L, targetId, "secret-msg".toByteArray()) }
            }
            override fun acknowledgeDelivery(roomId: String, sequence: Long): ConfidentialDeliveryAckResult {
                eventOrder.add("ack:$sequence")
                if (!acceptAck) return ConfidentialDeliveryAckResult.FAILED
                val first = ackedSequences.none { it == sequence }
                ackedSequences.add(sequence)
                return if (first) ConfidentialDeliveryAckResult.ACKNOWLEDGED else ConfidentialDeliveryAckResult.ALREADY_ACKNOWLEDGED
            }
        }

        // 1) Missing onMessageDelivered handler when a history pin was committed MUST fail closed (STORAGE)!
        val noHandlerCoordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
            onMessageDelivered = null,
        )
        assertEquals(ConfidentialRoomFailure.STORAGE, noHandlerCoordinator.sync().failure)
        assertTrue(retiredCalls.isEmpty())
        assertTrue(ackedSequences.isEmpty())

        // 2) Returning null or empty receipts fails closed WITHOUT retiring pin or acknowledging!
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
            onMessageDelivered = { msg ->
                deliveredMessages.add(msg)
                returnedReceipts
            },
        )
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue(retiredCalls.isEmpty())
        assertTrue(ackedSequences.isEmpty())

        returnedReceipts = emptyList()
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue(retiredCalls.isEmpty())
        assertTrue(ackedSequences.isEmpty())

        // 2b) Receipt claiming a future sequence (> envelope.sequence) MUST fail closed without ack or retire!
        returnedReceipts = listOf(ConfidentialDeliveryReceipt(4L, "mls:4:$hex64", hex64))
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue(retiredCalls.isEmpty())
        assertTrue(ackedSequences.isEmpty())

        // 3) If engine.acknowledgeDelivery fails, pin MUST stay unretired on disk (didDeliverVisibleHistory NOT called)!
        returnedReceipts = listOf(expectedReceipt)
        acceptAck = false
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue("Pin MUST NOT be retired when acknowledgeDelivery fails", retiredCalls.isEmpty())
        assertEquals(0L, coordinator.snapshot().durableCursor)

        // 4) Once ack succeeds, engine.acknowledgeDelivery runs BEFORE didDeliverVisibleHistory retires the pin!
        eventOrder.clear()
        acceptAck = true
        val ok = coordinator.sync()
        assertEquals(ConfidentialRoomPhase.READY, ok.phase)
        assertEquals(listOf("ack:3", "retire:3"), eventOrder)
        assertEquals(listOf(3L to listOf(expectedReceipt)), retiredCalls)
        assertEquals(listOf(3L), ackedSequences)
        assertArrayEquals("secret-msg".toByteArray(), deliveredMessages.last().plaintextPayload)
    }

    @Test fun multiReceiptPendingDeliveryAcknowledgesAllSequencesIdempotentlyBeforePinRetirement() {
        val r2 = ConfidentialDeliveryReceipt(2L, "mls:2:$hex64", hex64)
        val r4 = ConfidentialDeliveryReceipt(4L, "mls:4:$hex64", hex64)
        val r5 = ConfidentialDeliveryReceipt(5L, "mls:5:$hex64", hex64)
        val pending = ConfidentialPendingDelivery(roomId, cursor = 5L, receipts = listOf(r5, r2, r4), sealedHistory = "KRY1-batch".toByteArray())
        val events = mutableListOf<String>()
        val alreadyAcked = HashSet<Long>()
        var pinStillPresent = true
        var failAckAtSeq: Long? = 4L
        var extraFutureReceipt = false

        val persistence = object : ConfidentialRoomPersistence {
            override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long) = ConfidentialPersistenceAck.Committed(epoch, cursor)
            override fun pendingVisibleDeliveries(roomId: String) = if (pinStillPresent) listOf(pending) else emptyList()
            override fun didDeliverVisibleHistory(roomId: String, sequence: Long, visibleReceipts: List<ConfidentialDeliveryReceipt>): Boolean {
                events.add("retire:$sequence")
                pinStillPresent = false
                return true
            }
            override fun readHaltObligation(roomId: String) = ConfidentialHaltReadResult.None
            override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop) = true
            override fun clearHaltObligation(roomId: String) = Unit
        }
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 1L) }
            listHandler = { after -> emptyPage(1L, after) }
        }
        val engine = object : FakeEngine() {
            init { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            override fun acknowledgeDelivery(roomId: String, sequence: Long): ConfidentialDeliveryAckResult {
                if (sequence == failAckAtSeq) {
                    events.add("ack:$sequence:FAILED")
                    return ConfidentialDeliveryAckResult.FAILED
                }
                val result = if (alreadyAcked.add(sequence)) {
                    ConfidentialDeliveryAckResult.ACKNOWLEDGED
                } else {
                    ConfidentialDeliveryAckResult.ALREADY_ACKNOWLEDGED
                }
                events.add("ack:$sequence:${result.name}")
                return result
            }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), persistence, enabledGate,
            onReplayPendingDelivery = { delivery ->
                if (extraFutureReceipt) delivery.receipts + ConfidentialDeliveryReceipt(6L, "mls:6:$hex64", hex64)
                else delivery.receipts
            },
        )

        // 0) Receipt beyond delivery.cursor (seq=6 > cursor=5) fails closed WITHOUT acknowledging or retiring!
        extraFutureReceipt = true
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue(pinStillPresent)
        assertTrue(events.isEmpty())
        extraFutureReceipt = false

        // 1) Failure acknowledging sequence 4 leaves pin unretired on disk after sequence 2 was ACKNOWLEDGED!
        assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.sync().failure)
        assertTrue("Pin MUST remain pending when any receipt ack fails", pinStillPresent)
        assertEquals(listOf("ack:2:ACKNOWLEDGED", "ack:4:FAILED"), events)

        // 2) Next sync sees 2 -> ALREADY_ACKNOWLEDGED (Rust Ok(false)), 4 -> ACKNOWLEDGED, 5 -> ACKNOWLEDGED,
        //    retires the pin cleanly, and reaches READY!
        events.clear()
        failAckAtSeq = null
        val snap = coordinator.sync()
        assertEquals(ConfidentialRoomPhase.READY, snap.phase)
        assertFalse(pinStillPresent)
        assertEquals(
            listOf("ack:2:ALREADY_ACKNOWLEDGED", "ack:4:ACKNOWLEDGED", "ack:5:ACKNOWLEDGED", "retire:5"),
            events,
        )
        assertEquals(5L, snap.durableCursor)
    }

    @Test fun cancellationDuringOrphanRecoveryLeavesOpenedFalseAndNextSyncSettlesPendingCommit() {
        val (commitBody, commitSha) = signedCommitBody(epoch = 2L)
        val orphanOpId = "01950000-0000-7000-8000-0000000000c8"
        val orphanClaimKey = "01950000-0000-7000-8000-0000000000f8"
        val backing = InMemoryConfidentialClaimKeyStore()
        backing.retainOrLoad(roomId, targetId, 1L) { ConfidentialRetainedClaim(orphanClaimKey, signedClaimBody(targetId, 1L)) }
        backing.bindOperationClaims(roomId, orphanOpId, listOf(ConfidentialClaimTarget(targetId, 1L, orphanClaimKey)))

        var cancelListOnce = true
        val claimStore = object : ConfidentialClaimKeyStore by backing {
            override fun listOperationClaimIds(roomId: String): List<String> {
                if (cancelListOnce) {
                    cancelListOnce = false
                    throw CancellationException("cancelled mid-orphan-recovery")
                }
                return backing.listOperationClaimIds(roomId)
            }
        }

        var confirmed = false
        val pending = ConfidentialPendingCommit(commitOpId, commitBody)
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 2L) }
            listHandler = { after ->
                if (confirmed && after < 5L) {
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", 3L, false, false, 5L, listOf(ownRosterEntry),
                            listOf(ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.COMMIT, 3L, 5L, deviceId, ByteArray(16) { 3 }, listOf(ownRosterEntry))),
                        )
                    )
                } else emptyPage(if (confirmed) 3L else 2L, after)
            }
            commitHandler = { _, _ ->
                ConfidentialRelayResult.Success(ConfidentialEpochCommitted(3L, envId1, 5L, 5L, listOf(deviceId), commitSha))
            }
        }
        val engine = FakeEngine().apply {
            restoreHandler = {
                if (!confirmed) ConfidentialRestoreResult.State(2L, pendingCommit = pending)
                else ConfidentialRestoreResult.State(3L, confirmedSequence = 5L)
            }
            confirmHandler = { _, _ ->
                confirmed = true
                3L
            }
            ingestHandler = { _, _ -> ConfidentialIngestResult.EpochAdvanced(3L) }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
        )

        // Sync 1: CancellationException during orphan recovery leaves `opened = false` and does NOT publish pendingCommit.
        try {
            coordinator.sync()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertEquals(0, relay.commitCalls.get())
        assertEquals(0, engine.confirmCalls.get())
        assertNotNull(backing.load(roomId, targetId, 1L))

        // Sync 2: Re-runs openFromPage(), settles orphaned binding, publishes & confirms pendingCommit, reaches READY!
        val snap = coordinator.sync()
        assertEquals(ConfidentialRoomPhase.READY, snap.phase)
        assertEquals(1, relay.commitCalls.get())
        assertEquals(1, engine.confirmCalls.get())
        assertTrue(backing.loadOperationClaims(roomId, orphanOpId).isEmpty())
        assertNull(backing.load(roomId, targetId, 1L))
        assertEquals(3L, snap.epoch)
    }

    @Test fun secondaryParkedRestoreRejectsMismatchedCommitRequestBodyInAcceptedAndUndecidedPaths() {
        val (parkedBody, commitSha) = signedCommitBody(epoch = 2L, ciphertextBytes = ByteArray(16) { 0x11 })
        val (otherBody, _) = signedCommitBody(epoch = 2L, ciphertextBytes = ByteArray(16) { 0x99.toByte() })
        val claimKey = "01950000-0000-7000-8000-0000000000f3"
        val parked = ConfidentialParkedCommit(
            id = commitOpId,
            commitRequestBody = parkedBody,
            targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
        )

        // 1) Accepted path: secondary restore returns same id but DIFFERENT commitRequestBody -> CONFLICT, 0 confirms!
        run {
            val recordedRoster = listOf(ownRosterEntry, targetRosterEntry)
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 3L) }
                listHandler = { after ->
                    when (after) {
                        0L -> emptyPage(epoch = 3L, after = 0L, devices = listOf(ownRosterEntry))
                        9L -> ConfidentialRelayResult.Success(
                            ConfidentialEnvelopePage(
                                roomId, "io.kodera.mls.v1", 3L, false, false, 10L, recordedRoster,
                                listOf(ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.COMMIT, 3L, 10L, deviceId, ByteArray(16) { 3 }, recordedRoster)),
                            )
                        )
                        else -> emptyPage(3L, after, recordedRoster)
                    }
                }
                readOpHandler = { id, _, _ ->
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.AcceptedCommit(id, 3L, 2L, 3L, 10L, commitSha))
                }
            }
            var restores = 0
            val engine = FakeEngine().apply {
                restoreHandler = {
                    restores++
                    if (restores == 1) ConfidentialRestoreResult.Withheld(2L, parked)
                    else ConfidentialRestoreResult.State(2L, pendingCommit = ConfidentialPendingCommit(commitOpId, otherBody))
                }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(ConfidentialRoomFailure.CONFLICT, coordinator.sync().failure)
            assertEquals(0, engine.confirmCalls.get())
            assertEquals(0, relay.commitCalls.get())
        }

        // 2) Undecided path: secondary restore returns same id but DIFFERENT commitRequestBody -> CONFLICT, 0 publishes!
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey, signedClaimBody(targetId, 2L)) }
            claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)))
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(epoch = 2L, after = after) }
                readOpHandler = { id, op, _ ->
                    if (op == ConfidentialRecordedOperation.COMMIT_EPOCH) {
                        ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L))
                    } else {
                        ConfidentialRelayResult.Success(ConfidentialOperationOutcome.AcceptedClaim(id, 2L, 2L, 2L, targetId, keyPkgId))
                    }
                }
                claimHandler = { _, _ ->
                    ConfidentialRelayResult.Success(
                        ConfidentialKeyPackageClaim(keyPkgId, targetId, targetSigningKey, targetPub, ByteArray(32) { 4 }, 2L)
                    )
                }
            }
            var restores = 0
            val engine = FakeEngine().apply {
                restoreHandler = {
                    restores++
                    if (restores == 1) ConfidentialRestoreResult.Withheld(2L, parked)
                    else ConfidentialRestoreResult.State(2L, pendingCommit = ConfidentialPendingCommit(commitOpId, otherBody))
                }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(ConfidentialRoomFailure.CONFLICT, coordinator.sync().failure)
            assertEquals(0, relay.commitCalls.get())
            assertEquals(0, engine.confirmCalls.get())
        }
    }

    @Test fun diskOnlyOperationClaimsRejectConflictingReplacementAndPreserveBindingOnSettleFailure() {
        val (commitBody, _) = signedCommitBody(epoch = 2L)
        val boundKey = "01950000-0000-7000-8000-0000000000f4"
        val replacementKey = "01950000-0000-7000-8000-0000000000f5"

        // 1) Undecided parked recovery MUST reject slot holding conflicting replacementKey != boundKey!
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(replacementKey, signedClaimBody(targetId, 2L)) }
            claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, boundKey)))
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
                claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, replacementKey)), // inline must be ignored!
            )
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(epoch = 2L, after = after) }
                readOpHandler = { _, op, _ -> ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L)) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.Withheld(2L, parked) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(ConfidentialRoomFailure.NETWORK, coordinator.sync().failure)
            assertEquals("Conflicting replacement key must not be re-claimed", 0, relay.claimCalls.get())
            assertEquals(0, relay.commitCalls.get())
        }

        // 2) Failed claimStore.settle MUST propagate STORAGE and preserve durable operation binding (no clearOperationClaims)!
        run {
            val backing = InMemoryConfidentialClaimKeyStore()
            backing.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(boundKey, signedClaimBody(targetId, 2L)) }
            backing.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, boundKey)))
            var clearCalls = 0
            val failingSettleStore = object : ConfidentialClaimKeyStore by backing {
                override fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String): Boolean {
                    throw ConfidentialClaimStorageException()
                }
                override fun clearOperationClaims(roomId: String, operationId: String) {
                    clearCalls++
                    backing.clearOperationClaims(roomId, operationId)
                }
            }
            val pending = ConfidentialPendingCommit(commitOpId, commitBody)
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(epoch = 2L, after = after) }
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403))) }
                readOpHandler = { id, _, _ ->
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Refused(id, 2L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH, 403))
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = pending) }
                abortHandler = { _, _ -> 2L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                failingSettleStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.STORAGE), coordinator.publishPendingCommit(pending))
            assertEquals("Binding must NOT be cleared when settle fails", 0, clearCalls)
            assertEquals(1, backing.loadOperationClaims(roomId, commitOpId).size)
            assertNotNull(backing.load(roomId, targetId, 2L))

            // Restart / next drain recovers the orphaned binding cleanly WITHOUT touching an active pendingCommit's binding!
            val activeOpId = "01950000-0000-7000-8000-0000000000c9"
            val activeClaimKey = "01950000-0000-7000-8000-0000000000f9"
            backing.retainOrLoad(roomId, targetId, 3L) { ConfidentialRetainedClaim(activeClaimKey, signedClaimBody(targetId, 3L)) }
            backing.bindOperationClaims(roomId, activeOpId, listOf(ConfidentialClaimTarget(targetId, 3L, activeClaimKey)))
            val (activeCommitBody, _) = signedCommitBody(epoch = 3L)
            val activePending = ConfidentialPendingCommit(activeOpId, activeCommitBody)
            val relayRestart = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 3L) }
                listHandler = { after -> emptyPage(epoch = 3L, after = after) }
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.Transport(TransportFailure.TIMEOUT)) }
                readOpHandler = { _, op, _ -> ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 3L)) }
            }
            val engineRestart = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(3L, pendingCommit = activePending) }
            }
            val recoveredCoordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relayRestart, engineRestart,
                backing, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            recoveredCoordinator.sync()
            assertTrue("Orphaned binding MUST be settled and cleared on next sync", backing.loadOperationClaims(roomId, commitOpId).isEmpty())
            assertNull("Orphaned slot MUST be reclaimed on next sync", backing.load(roomId, targetId, 2L))
            assertEquals("Active pendingCommit binding MUST remain untouched", 1, backing.loadOperationClaims(roomId, activeOpId).size)
            assertNotNull("Active pendingCommit slot MUST remain untouched", backing.load(roomId, targetId, 3L))
        }

        // 3) Inline caller-supplied claimTargets WITHOUT a persisted disk binding are NOT settled!
        run {
            val claimStore = InMemoryConfidentialClaimKeyStore()
            claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(boundKey, signedClaimBody(targetId, 2L)) }
            val pendingWithOnlyInline = ConfidentialPendingCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, boundKey)),
            )
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(epoch = 2L, after = after) }
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403))) }
                readOpHandler = { id, _, _ ->
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Refused(id, 2L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH, 403))
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L, pendingCommit = pendingWithOnlyInline) }
                abortHandler = { _, _ -> 2L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                claimStore, InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertEquals(CommitSettlement.Aborted(ConfidentialCommitAbortReason.Forbidden), coordinator.publishPendingCommit(pendingWithOnlyInline))
            assertNotNull("Unbound slot must NOT be settled from caller-supplied inline claimTargets", claimStore.load(roomId, targetId, 2L))
        }
    }

    @Test fun rotateSucceedsWhenRekeyRequiredWhileSendApplicationIsBlocked() {
        val (rotateBody, rotateSha) = signedCommitBody(epoch = 1L)
        var currentEpoch = 1L
        var rekey = true
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = currentEpoch) }
            listHandler = { after ->
                if (currentEpoch == 2L && after < 1L) {
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", 2L, false, false, 1L, listOf(ownRosterEntry),
                            listOf(ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.COMMIT, 2L, 1L, deviceId, ByteArray(16) { 2 }, listOf(ownRosterEntry))),
                        )
                    )
                } else {
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", currentEpoch, rekey, false, after, listOf(ownRosterEntry), emptyList())
                    )
                }
            }
            commitHandler = { _, _ ->
                currentEpoch = 2L
                rekey = false
                ConfidentialRelayResult.Success(ConfidentialEpochCommitted(2L, envId1, 1L, 1L, listOf(deviceId), rotateSha))
            }
        }
        val engine = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(currentEpoch) }
            stageRotateHandler = { ConfidentialPendingCommit(commitOpId, rotateBody) }
            confirmHandler = { _, _ -> 2L }
            ingestHandler = { _, _ -> ConfidentialIngestResult.EpochAdvanced(2L) }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )

        val synced = coordinator.sync()
        assertEquals(ConfidentialRoomPhase.READY, synced.phase)
        assertTrue(synced.rekeyRequired)

        // sendApplication MUST be blocked while rekeyRequired == true!
        assertNull(coordinator.sendApplication("blocked".toByteArray()))
        assertEquals(ConfidentialRoomFailure.REKEY_REQUIRED, coordinator.snapshot().failure)

        // rotate() MUST succeed while rekeyRequired == true and clear rekeyRequired!
        assertTrue(coordinator.rotate())
        assertFalse(coordinator.snapshot().rekeyRequired)
        assertEquals(2L, coordinator.snapshot().epoch)
    }

    @Test fun authorityInvalidationInSettlementNeverSwallowedAndSealedVaultStopBreaksHaltLoop() {
        // 1) Authority invalidation during settleOperationClaimTargets propagates as AUTHORITY_INVALIDATED!
        val (commitBody, commitSha) = signedCommitBody(epoch = 1L)
        val pending = ConfidentialPendingCommit(commitOpId, commitBody)
        val invalidatingStore = object : ConfidentialClaimKeyStore {
            override fun load(roomId: String, targetDeviceId: String, epoch: Long) = null
            override fun retainOrLoad(roomId: String, targetDeviceId: String, epoch: Long, create: () -> ConfidentialRetainedClaim) = throw ConfidentialAuthorityInvalidatedException()
            override fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String) = throw ConfidentialAuthorityInvalidatedException()
            override fun pruneEpochsBelow(roomId: String, minEpoch: Long) = throw ConfidentialAuthorityInvalidatedException()
            override fun bindOperationClaims(roomId: String, operationId: String, targets: List<ConfidentialClaimTarget>) = Unit
            override fun loadOperationClaims(roomId: String, operationId: String): List<ConfidentialClaimTarget> = throw ConfidentialAuthorityInvalidatedException()
            override fun clearOperationClaims(roomId: String, operationId: String) = Unit
            override fun listOperationClaimIds(roomId: String): List<String> = emptyList()
        }
        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 1L) }
            listHandler = { after -> emptyPage(1L, after) }
            commitHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialEpochCommitted(2L, envId1, 1L, 1L, listOf(deviceId), commitSha)) }
        }
        val engine = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(1L, pendingCommit = pending) }
            confirmHandler = { _, _ -> 2L }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            invalidatingStore, InMemoryConfidentialRoomPersistence(), enabledGate,
        )
        assertEquals(ConfidentialRoomFailure.AUTHORITY_INVALIDATED, coordinator.sync().failure)

        // 2) If persistence already holds a Sealed stop after an earlier engine.halt() == false,
        //    next sync terminates immediately with the stop instead of looping STORAGE!
        var sealedInVault: ConfidentialRoomStop? = null
        val vaultPersistence = object : ConfidentialRoomPersistence {
            override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long) = ConfidentialPersistenceAck.Committed(epoch, cursor)
            override fun readHaltObligation(roomId: String) = sealedInVault?.let { ConfidentialHaltReadResult.Sealed(it) } ?: ConfidentialHaltReadResult.None
            override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop): Boolean {
                sealedInVault = stop
                return true
            }
            override fun clearHaltObligation(roomId: String) = Unit
        }
        val newerWelcome = ConfidentialRelayEnvelope(envId2, ConfidentialEnvelopeKind.WELCOME, 4L, 5L, targetId, ByteArray(16) { 8 }, roster = listOf(ownRosterEntry))
        val relay2 = FakeRelay().apply {
            discoverHandler = { discoveryOk(epoch = 4L) }
            listHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 4L, false, false, 5L, listOf(ownRosterEntry), listOf(newerWelcome))
                )
            }
        }
        val engine2 = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(2L) }
            haltHandler = { false } // engine.halt fails, but vault sealed it!
        }
        val c2 = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay2, engine2,
            InMemoryConfidentialClaimKeyStore(), vaultPersistence, enabledGate,
        )
        // First sync: vault seals KRS1, engine.halt returns false -> STORAGE.
        assertEquals(ConfidentialRoomFailure.STORAGE, c2.sync().failure)
        // Second sync: honourObligation sees Sealed stop from vault -> terminates immediately!
        val second = c2.sync()
        assertEquals(ConfidentialRoomStop.RE_ADMISSION_REQUIRED, second.terminalStop)
        assertEquals(ConfidentialRoomFailure.RE_ADMISSION_REQUIRED, second.failure)
    }

    @Test fun publishOwnVerificationBundlePerformsBoundedSingleRetryOn409AndFailsClosedOtherwise() {
        // 1) 409 with strictly increasing X-Kodera-Next-Verification-Revision -> single retry succeeds!
        run {
            var attempt = 0
            val relay = FakeRelay().apply {
                publishVerificationHandler = { _, _ ->
                    if (attempt++ == 0) {
                        ConfidentialRelayResult.Failure(
                            ConfidentialRelayError.Problem(
                                ConfidentialProblem(
                                    type = ConfidentialProblemTypes.CONFLICT,
                                    status = 409,
                                    nextVerificationRevision = 4L,
                                )
                            )
                        )
                    } else {
                        ConfidentialRelayResult.Success(ConfidentialVerificationBundlePublished(deviceId, 4L))
                    }
                }
            }
            val engine = FakeEngine()
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val result = coordinator.publishOwnVerificationBundle(initialRevision = 1L)
            assertTrue(result is ConfidentialVerificationPublishResult.Success)
            val ok = result as ConfidentialVerificationPublishResult.Success
            assertEquals(deviceId, ok.deviceId)
            assertEquals(4L, ok.revision)
            assertEquals(listOf(1L, 4L), engine.preparedRevisions)
            assertEquals(2, relay.publishVerificationCalls.get())
            assertFalse("Retry must use a fresh Idempotency-Key", relay.publishVerificationKeys[0] == relay.publishVerificationKeys[1])
            assertEquals(crossSigningSecurityCode(orgId, deviceId, ok.masterKey), ok.securityCode)
        }

        // 2) Missing or non-increasing X-Kodera-Next-Verification-Revision -> fail-closed with 0 retries.
        for (badNext in listOf(null, 1L, 2L)) {
            val relay = FakeRelay().apply {
                publishVerificationHandler = { _, _ ->
                    ConfidentialRelayResult.Failure(
                        ConfidentialRelayError.Problem(
                            ConfidentialProblem(
                                type = ConfidentialProblemTypes.CONFLICT,
                                status = 409,
                                nextVerificationRevision = badNext,
                            )
                        )
                    )
                }
            }
            val engine = FakeEngine()
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val result = coordinator.publishOwnVerificationBundle(initialRevision = 2L)
            assertEquals(ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.CONFLICT), result)
            assertEquals("Must NOT retry on missing/non-increasing revision $badNext", 1, relay.publishVerificationCalls.get())
        }

        // 3) Second consecutive 409 -> fail-closed after at most 2 total attempts.
        run {
            val relay = FakeRelay().apply {
                publishVerificationHandler = { _, _ ->
                    ConfidentialRelayResult.Failure(
                        ConfidentialRelayError.Problem(
                            ConfidentialProblem(
                                type = ConfidentialProblemTypes.CONFLICT,
                                status = 409,
                                nextVerificationRevision = 9L,
                            )
                        )
                    )
                }
            }
            val engine = FakeEngine()
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            val result = coordinator.publishOwnVerificationBundle(initialRevision = 1L)
            assertEquals(ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.CONFLICT), result)
            assertEquals(2, relay.publishVerificationCalls.get())
        }
    }

    @Test fun removeDeviceCommitsClearsRekeyAndNeverAbortsOnUnknown() {
        // 1) Happy path: drain -> stageRemove -> commitEpoch 201 -> confirm -> clears rekeyRequired -> discovery refreshed.
        run {
            val (commitBody, commitSha) = signedCommitBody(epoch = 2L)
            var currentEpoch = 2L
            var currentRekey = true
            var currentRoster = listOf(ownRosterEntry, targetRosterEntry)
            val relay = FakeRelay().apply {
                discoverHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialRoomDiscovery(
                            roomId, channelId, currentEpoch, "io.kodera.mls.v1", currentRekey,
                            currentRoster.map { it.deviceId }, 5L, hex64, "2026-12-17T00:00:00Z", emptyList(),
                        )
                    )
                }
                listHandler = { after ->
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", currentEpoch, currentRekey, false, after, currentRoster, emptyList())
                    )
                }
                commitHandler = { _, _ ->
                    currentEpoch = 3L
                    currentRekey = false
                    currentRoster = listOf(ownRosterEntry)
                    ConfidentialRelayResult.Success(ConfidentialEpochCommitted(3L, envId1, 6L, 6L, listOf(deviceId), commitSha))
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(currentEpoch) }
                stageRemoveHandler = { targets, nextRoster ->
                    assertEquals(listOf(targetId), targets)
                    assertEquals(listOf(ownRosterEntry), nextRoster)
                    ConfidentialPendingCommit(commitOpId, commitBody)
                }
                confirmHandler = { _, _ -> 3L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertTrue(coordinator.removeDevice(targetId))
            assertEquals(1, engine.removeCalls.get())
            assertEquals(1, engine.confirmCalls.get())
            assertEquals(0, engine.abortCalls.get())
            assertFalse(coordinator.snapshot().rekeyRequired)
            assertEquals(listOf(ownRosterEntry), coordinator.snapshot().roster)
        }

        // 2) NEVER-ABORT-ON-UNKNOWN: 409 / timeout / 5xx with readOperation=Unknown must NEVER call abortPendingCommit!
        for (transientError in listOf(
            ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409)),
            ConfidentialRelayError.Transport(TransportFailure.TIMEOUT),
            ConfidentialRelayError.HttpStatus(503),
        )) {
            val (commitBody, _) = signedCommitBody(epoch = 2L)
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(2L, after, listOf(ownRosterEntry, targetRosterEntry)) }
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(transientError) }
                readOpHandler = { _, op, _ -> ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L)) }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L) }
                stageRemoveHandler = { _, _ -> ConfidentialPendingCommit(commitOpId, commitBody) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.removeDevice(targetId))
            assertEquals("Must NEVER abort on unknown for $transientError", 0, engine.abortCalls.get())
        }

        // 3) Cannot remove own device via removeDevice.
        run {
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, FakeRelay(), FakeEngine(),
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.removeDevice(deviceId))
            assertEquals(ConfidentialRoomFailure.PROTOCOL_VIOLATION, coordinator.snapshot().failure)
        }
    }

    @Test fun retireRevokeAndRekeyRoomEnforceRekeyGateAndWipeTrustStoreOnSelfRevoke() {
        val memberId = "01950000-0000-7000-8000-0000000000a2"
        val trustStore = InMemoryConfidentialTrustStore()
        val trustScope = ConfidentialTrustScope(orgId, memberId, deviceId)
        val pinnedKey = Base64.getEncoder().encodeToString(ByteArray(32) { 0x77 })
        trustStore.pin(trustScope, targetId, pinnedKey)

        // 1) Admin retires peer -> rekeyRequired becomes true -> sendApplication refuses fail-closed -> rekeyRoom clears it!
        run {
            val (commitBody, commitSha) = signedCommitBody(epoch = 1L)
            var currentEpoch = 1L
            var currentRekey = false
            var currentRoster = listOf(ownRosterEntry, targetRosterEntry)
            var currentSeq = 0L
            val relay = FakeRelay().apply {
                discoverHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialRoomDiscovery(
                            roomId, channelId, currentEpoch, "io.kodera.mls.v1", currentRekey,
                            currentRoster.map { it.deviceId }, currentSeq, hex64, "2026-12-17T00:00:00Z", emptyList(),
                        )
                    )
                }
                listHandler = { after ->
                    val nextAfter = maxOf(after, currentSeq)
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", currentEpoch, currentRekey, false, nextAfter, currentRoster, emptyList())
                    )
                }
                retireHandler = { _, _ ->
                    currentRekey = true
                    ConfidentialRelayResult.Success(ConfidentialParticipantRetired(epoch = 1L, rekeyRequired = true))
                }
                commitHandler = { _, _ ->
                    currentEpoch = 2L
                    currentRekey = false
                    currentRoster = listOf(ownRosterEntry)
                    currentSeq = 3L
                    ConfidentialRelayResult.Success(ConfidentialEpochCommitted(2L, envId1, 3L, 3L, listOf(deviceId), commitSha))
                }
                sendHandler = { _, _ ->
                    ConfidentialRelayResult.Success(ConfidentialEnvelopeAccepted(envId2, 4L, currentEpoch))
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(currentEpoch) }
                stageRemoveHandler = { _, _ -> ConfidentialPendingCommit(commitOpId, commitBody) }
                confirmHandler = { _, _ -> 2L }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
                membershipId = memberId,
                trustStore = trustStore,
            )
            assertTrue(coordinator.retireParticipant(targetId))
            assertTrue(coordinator.snapshot().rekeyRequired)

            // Composer send MUST refuse fail-closed while rekeyRequired == true!
            assertNull(coordinator.sendApplication("blocked".toByteArray()))
            assertEquals(ConfidentialRoomFailure.REKEY_REQUIRED, coordinator.snapshot().failure)
            assertEquals(0, relay.sendCalls.get())

            // Admin remediates via rekeyRoom([targetId]) -> stageRemove -> commit -> rekeyRequired cleared -> send succeeds!
            assertTrue(coordinator.rekeyRoom(listOf(targetId)))
            assertFalse(coordinator.snapshot().rekeyRequired)
            assertNotNull(coordinator.sendApplication("allowed".toByteArray()))
            assertEquals(1, relay.sendCalls.get())
        }

        // 2) Self-revoke fences coordinator, wipes trust store, and invokes callback!
        run {
            var selfRevokeCallbackCalled = 0
            val relay = FakeRelay().apply {
                revokeHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialRevokedDevice(deviceId, revoked = true)) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, FakeEngine(),
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
                membershipId = memberId,
                trustStore = trustStore,
                onSelfDeviceRevoked = { selfRevokeCallbackCalled++ },
            )
            assertTrue(coordinator.revokeDevice(deviceId))
            assertEquals(1, selfRevokeCallbackCalled)
            assertTrue(coordinator.snapshot().selfDeviceRevoked)
            assertTrue("Trust store must be wiped on self-device revocation", trustStore.read(trustScope).isEmpty())
            assertEquals(ConfidentialRoomFailure.UNAUTHORISED, coordinator.sync().failure)
        }
    }

    @Test fun rekeyRoomEmptyListDiffsMlsGroupAgainstDiscoveryAndRemovesRetiredMembers() {
        val (commitBody, commitSha) = signedCommitBody(epoch = 2L)
        var currentEpoch = 2L
        var currentRekey = true
        var currentSeq = 2L
        val removedTargets = mutableListOf<List<String>>()
        val relay = FakeRelay().apply {
            // Core already dropped retired targetId from discovery.deviceIds and page.devices!
            discoverHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialRoomDiscovery(
                        roomId, channelId, currentEpoch, "io.kodera.mls.v1", currentRekey,
                        listOf(deviceId), currentSeq, hex64, "2026-12-17T00:00:00Z", emptyList(),
                    )
                )
            }
            listHandler = { after ->
                ConfidentialRelayResult.Success(
                    ConfidentialEnvelopePage(
                        roomId, "io.kodera.mls.v1", currentEpoch, currentRekey, false,
                        maxOf(after, currentSeq), listOf(ownRosterEntry), emptyList(),
                    )
                )
            }
            commitHandler = { _, _ ->
                currentEpoch = 3L
                currentRekey = false
                currentSeq = 3L
                ConfidentialRelayResult.Success(ConfidentialEpochCommitted(3L, envId1, 3L, 3L, listOf(deviceId), commitSha))
            }
        }
        val engine = FakeEngine().apply {
            restoreHandler = { ConfidentialRestoreResult.State(currentEpoch) }
            // Local MLS engine still holds retired targetId in its group!
            currentGroupDeviceIdsHandler = { setOf(deviceId, targetId) }
            stageRemoveHandler = { targets, nextRoster ->
                removedTargets.add(targets)
                assertEquals(listOf(ownRosterEntry), nextRoster)
                ConfidentialPendingCommit(commitOpId, commitBody)
            }
            confirmHandler = { _, _ -> 3L }
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
        )

        // Exact UI call path: rekeyRoom(emptyList()) MUST call stageRemove([targetId]), NEVER stageRotate!
        assertTrue(coordinator.rekeyRoom(emptyList()))
        assertEquals(listOf(listOf(targetId)), removedTargets)
        assertEquals(1, engine.removeCalls.get())
        assertEquals(0, engine.rotateCalls.get())
        assertFalse(coordinator.snapshot().rekeyRequired)
    }

    @Test fun retireRejectsRekeyRequiredFalseAndHoldsRekeyTrueAcrossSameEpochDiscovery() {
        // 1) Server returning rekeyRequired == false is rejected fail-closed as PROTOCOL_VIOLATION.
        run {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after, listOf(ownRosterEntry, targetRosterEntry)) }
                retireHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialParticipantRetired(epoch = 1L, rekeyRequired = false)) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.retireParticipant(targetId))
            assertEquals(ConfidentialRoomFailure.PROTOCOL_VIOLATION, coordinator.snapshot().failure)
        }

        // 2) After retiring a peer at epoch 1, even if a same-epoch poll/discovery returns rekeyRequired=false,
        //    coordinator holds rekeyRequired=true until a newer epoch / confirmed commit clears it.
        run {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 1L) }
                listHandler = { after -> emptyPage(1L, after, listOf(ownRosterEntry, targetRosterEntry)) }
                retireHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialParticipantRetired(epoch = 1L, rekeyRequired = true)) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertTrue(coordinator.retireParticipant(targetId))
            assertTrue(coordinator.snapshot().rekeyRequired)
            coordinator.sync()
            assertTrue("Must hold rekeyRequired=true at same epoch 1", coordinator.snapshot().rekeyRequired)
            assertNull(coordinator.sendApplication("blocked".toByteArray()))
            assertEquals(ConfidentialRoomFailure.REKEY_REQUIRED, coordinator.snapshot().failure)
        }
    }

    @Test fun trustDeviceEnforcesExpectedMasterKeyToctouAndSurfacesTrustStoreReadFailures() {
        val memberId = "01950000-0000-7000-8000-0000000000a2"
        val targetSigner = Ed25519ConfidentialRelaySigner(ByteArray(32) { 0x22 })
        val targetRoster = ConfidentialRosterEntry(targetId, Base64.getEncoder().encodeToString(targetSigner.signingPublicKey), targetSigner.signingPublicKey)
        val preparedV1 = ConfidentialRelayRequestSigner.prepareVerificationBundle(
            ConfidentialRelayScope(orgId, memberId), targetId, 1L, ByteArray(32) { 0x31 }, ByteArray(32) { 0x32 }, targetSigner,
        )
        val objV1 = io.kodera.android.client.StrictJson.parse(preparedV1.request.body).let {
            (it as io.kodera.android.client.JsonValue.ObjectValue).fields
        }
        val bundleV1 = ConfidentialVerificationBundleEntry(
            deviceId = targetId,
            membershipId = memberId,
            revision = 1L,
            masterKey = (objV1["masterKey"] as io.kodera.android.client.JsonValue.StringValue).value,
            selfSigningKey = (objV1["selfSigningKey"] as io.kodera.android.client.JsonValue.StringValue).value,
            signingKey = targetRoster.signingKey,
            crossSigningSignature = (objV1["crossSigningSignature"] as io.kodera.android.client.JsonValue.StringValue).value,
            deviceSignature = (objV1["deviceSignature"] as io.kodera.android.client.JsonValue.StringValue).value,
            signature = (objV1["signature"] as io.kodera.android.client.JsonValue.StringValue).value,
        )
        val otherKey = Base64.getEncoder().encodeToString(ByteArray(32) { 0x77 })

        val trustStore = InMemoryConfidentialTrustStore()
        val relay = FakeRelay().apply {
            discoverHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialRoomDiscovery(
                        roomId, channelId, 1L, "io.kodera.mls.v1", false,
                        listOf(deviceId, targetId), 1L, hex64, "2026-12-17T00:00:00Z", listOf(bundleV1),
                    )
                )
            }
            listHandler = { after -> emptyPage(1L, after, listOf(ownRosterEntry, targetRoster)) }
        }
        val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            membershipId = memberId,
            trustStore = trustStore,
        )
        coordinator.sync()
        assertNotNull(coordinator.refreshDiscovery())

        // TOCTOU: pinning with stale/wrong expectedMasterKeyBase64 MUST fail!
        assertFalse(coordinator.trustDevice(targetId, otherKey))
        assertTrue(trustStore.read(ConfidentialTrustScope(orgId, memberId, deviceId)).isEmpty())

        // Matching expectedMasterKeyBase64 pins cleanly.
        assertTrue(coordinator.trustDevice(targetId, bundleV1.masterKey))
        assertEquals(bundleV1.masterKey, trustStore.read(ConfidentialTrustScope(orgId, memberId, deviceId))[targetId])

        // Failing trust store read MUST fail closed with STORAGE (never silently return empty map).
        val brokenStore = object : ConfidentialTrustStore {
            override fun read(scope: ConfidentialTrustScope): Map<String, String> = throw ConfidentialTrustStorageException()
            override fun pin(scope: ConfidentialTrustScope, deviceId: String, masterKeyBase64: String) = throw ConfidentialTrustStorageException()
            override fun unpin(scope: ConfidentialTrustScope, deviceId: String) = throw ConfidentialTrustStorageException()
            override fun wipeScope(scope: ConfidentialTrustScope) = Unit
            override fun wipeAll() = Unit
        }
        val cBroken = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            membershipId = memberId,
            trustStore = brokenStore,
        )
        // Unreadable trust store MUST NOT block sync() messaging, while refreshDiscovery() fails with STORAGE!
        val synced = cBroken.sync()
        assertEquals(ConfidentialRoomPhase.READY, synced.phase)
        assertTrue(synced.trustStoreUnreadable)
        assertNull(cBroken.refreshDiscovery())
        assertTrue(cBroken.snapshot().trustStoreUnreadable)
        assertEquals(ConfidentialRoomFailure.STORAGE, cBroken.snapshot().failure)
    }

    @Test fun r2FixesFailClosedNullGroupLiveTrustRefreshLocalEpochRekeyAndFailLoudSelfRevoke() {
        val memberId = "01950000-0000-7000-8000-0000000000a2"

        // 1) currentGroupDeviceIds == null (or missing ownDeviceId) with rekeyRoom(emptyList()) fails closed
        //    with UNAUTHORISED and NEVER falls through to stageRotate!
        for (badGroup in listOf(null, setOf(targetId))) {
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = 2L) }
                listHandler = { after -> emptyPage(2L, after, listOf(ownRosterEntry)) }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L) }
                currentGroupDeviceIdsHandler = { badGroup }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.rekeyRoom(emptyList()))
            assertEquals(ConfidentialRoomFailure.UNAUTHORISED, coordinator.snapshot().failure)
            assertEquals(0, engine.rotateCalls.get())
            assertEquals(0, engine.removeCalls.get())
        }

        // 2) trustDevice refreshes LIVE discovery before pinning: a server-side master-key rotation between
        //    sheet open and tap is caught and rejected even though the cached discovery had V1!
        run {
            val targetSigner = Ed25519ConfidentialRelaySigner(ByteArray(32) { 0x22 })
            val targetRoster = ConfidentialRosterEntry(
                targetId,
                Base64.getEncoder().encodeToString(targetSigner.signingPublicKey),
                targetSigner.signingPublicKey,
            )
            fun makeBundle(rev: Long, masterByte: Byte, selfByte: Byte): ConfidentialVerificationBundleEntry {
                val p = ConfidentialRelayRequestSigner.prepareVerificationBundle(
                    ConfidentialRelayScope(orgId, memberId), targetId, rev,
                    ByteArray(32) { masterByte }, ByteArray(32) { selfByte }, targetSigner,
                )
                val obj = (io.kodera.android.client.StrictJson.parse(p.request.body) as io.kodera.android.client.JsonValue.ObjectValue).fields
                return ConfidentialVerificationBundleEntry(
                    deviceId = targetId,
                    membershipId = memberId,
                    revision = rev,
                    masterKey = (obj["masterKey"] as io.kodera.android.client.JsonValue.StringValue).value,
                    selfSigningKey = (obj["selfSigningKey"] as io.kodera.android.client.JsonValue.StringValue).value,
                    signingKey = targetRoster.signingKey,
                    crossSigningSignature = (obj["crossSigningSignature"] as io.kodera.android.client.JsonValue.StringValue).value,
                    deviceSignature = (obj["deviceSignature"] as io.kodera.android.client.JsonValue.StringValue).value,
                    signature = (obj["signature"] as io.kodera.android.client.JsonValue.StringValue).value,
                )
            }
            val bundleV1 = makeBundle(1L, 0x31, 0x32)
            val bundleV2 = makeBundle(2L, 0x41, 0x42)
            var activeBundle = bundleV1
            val trustStore = InMemoryConfidentialTrustStore()
            val relay = FakeRelay().apply {
                discoverHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialRoomDiscovery(
                            roomId, channelId, 1L, "io.kodera.mls.v1", false,
                            listOf(deviceId, targetId), 1L, hex64, "2026-12-17T00:00:00Z", listOf(activeBundle),
                        )
                    )
                }
                listHandler = { after -> emptyPage(1L, after, listOf(ownRosterEntry, targetRoster)) }
            }
            val engine = FakeEngine().apply { restoreHandler = { ConfidentialRestoreResult.State(1L) } }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
                membershipId = memberId,
                trustStore = trustStore,
            )
            coordinator.sync()
            assertNotNull(coordinator.refreshDiscovery()) // Sheet sees V1
            activeBundle = bundleV2 // Server rotates key to V2 before user taps "Mark as verified"!
            assertFalse(coordinator.trustDevice(targetId, bundleV1.masterKey))
            assertEquals(ConfidentialRoomFailure.CONFLICT, coordinator.snapshot().failure)
            assertTrue(trustStore.read(ConfidentialTrustScope(orgId, memberId, deviceId)).isEmpty())
            // Pinning with V2 succeeds once user compares the new code.
            assertTrue(coordinator.trustDevice(targetId, bundleV2.masterKey))
            assertEquals(bundleV2.masterKey, trustStore.read(ConfidentialTrustScope(orgId, memberId, deviceId))[targetId])
        }

        // 3) rekeyPinnedAtEpoch MUST NOT clear when discovery advertises epoch+1 before local MLS epoch advances!
        run {
            var discoveryEpoch = 1L
            var localEpoch = 1L
            val relay = FakeRelay().apply {
                discoverHandler = { discoveryOk(epoch = discoveryEpoch) }
                listHandler = { after ->
                    if (localEpoch == 1L && discoveryEpoch == 2L && after == 0L) {
                        val commitEnv = ConfidentialRelayEnvelope(
                            envId1, ConfidentialEnvelopeKind.COMMIT, 2L, 1L, deviceId, ByteArray(16) { 9 }, listOf(ownRosterEntry),
                        )
                        ConfidentialRelayResult.Success(
                            ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 2L, false, false, 1L, listOf(ownRosterEntry), listOf(commitEnv))
                        )
                    } else {
                        emptyPage(localEpoch, after, listOf(ownRosterEntry, targetRosterEntry))
                    }
                }
                retireHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialParticipantRetired(1L, rekeyRequired = true)) }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(localEpoch) }
                ingestHandler = { env, _ ->
                    if (env.kind == ConfidentialEnvelopeKind.COMMIT) {
                        localEpoch = env.epoch
                        ConfidentialIngestResult.EpochAdvanced(env.epoch)
                    } else {
                        ConfidentialIngestResult.Skipped
                    }
                }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertTrue(coordinator.retireParticipant(targetId))
            assertTrue(coordinator.snapshot().rekeyRequired)

            // Server discovery advertises epoch=2, rekeyRequired=false BEFORE local MLS engine ingests epoch 2!
            discoveryEpoch = 2L
            assertNotNull(coordinator.refreshDiscovery())
            assertTrue("rekeyRequired MUST stay true until local MLS epoch advances past 1", coordinator.snapshot().rekeyRequired)

            // Once sync() ingests the epoch-2 commit locally, rekeyRequired clears cleanly.
            val synced = coordinator.sync()
            assertEquals(2L, synced.epoch)
            assertFalse(synced.rekeyRequired)
        }

        // 4) Self-revoke with failing onSelfDeviceRevoked teardown MUST keep coordinator fenced,
        //    record STORAGE failure, and return false (never swallow and return true)!
        run {
            val relay = FakeRelay().apply {
                revokeHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialRevokedDevice(deviceId, revoked = true)) }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, FakeEngine(),
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
                onSelfDeviceRevoked = { throw IllegalStateException("custody missing") },
            )
            assertFalse(coordinator.revokeDevice(deviceId))
            assertTrue(coordinator.snapshot().selfDeviceRevoked)
            assertEquals(ConfidentialRoomFailure.STORAGE, coordinator.snapshot().failure)
            assertEquals(ConfidentialRoomFailure.UNAUTHORISED, coordinator.sync().failure)
        }
    }

    @Test fun r3MicroFixesEnforceMlsMembershipForExplicitTargetsAndStrictLocalEpochAdvanceForRekeyPin() {
        // 1) rekeyRoom(explicitTargets) MUST STILL fail closed with UNAUTHORISED when currentGroupDeviceIds
        //    returns null or omits ownDeviceId — never invoking stageRemove or clearing rekeyRequired!
        for (badGroup in listOf<Set<String>?>(null, setOf(targetId))) {
            val relay = FakeRelay().apply {
                discoverHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialRoomDiscovery(
                            roomId, channelId, 2L, "io.kodera.mls.v1", true,
                            listOf(deviceId, targetId), 2L, hex64, "2026-12-17T00:00:00Z", emptyList(),
                        )
                    )
                }
                listHandler = { after ->
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", 2L, true, false, after,
                            listOf(ownRosterEntry, targetRosterEntry), emptyList(),
                        )
                    )
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(2L) }
                currentGroupDeviceIdsHandler = { badGroup }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertFalse(coordinator.rekeyRoom(listOf(targetId)))
            assertEquals(ConfidentialRoomFailure.UNAUTHORISED, coordinator.snapshot().failure)
            assertTrue(coordinator.snapshot().rekeyRequired)
            assertEquals(0, engine.removeCalls.get())
            assertEquals(0, engine.rotateCalls.get())
        }

        // 2) Confirming a commit whose local epoch does NOT strictly advance past rekeyPinnedAtEpoch
        //    MUST NOT clear rekeyPinnedAtEpoch or rekeyRequired (strict localEpoch > pinnedEpoch).
        run {
            var localEpoch = 2L
            var currentSeq = 0L
            val (body2to3, sha2to3) = signedCommitBody(epoch = 2L)
            val (body3to4, sha3to4) = signedCommitBody(epoch = 3L)
            val relay = FakeRelay().apply {
                discoverHandler = {
                    ConfidentialRelayResult.Success(
                        ConfidentialRoomDiscovery(
                            roomId, channelId, localEpoch, "io.kodera.mls.v1", false,
                            listOf(deviceId, targetId), currentSeq, hex64, "2026-12-17T00:00:00Z", emptyList(),
                        )
                    )
                }
                listHandler = { after ->
                    ConfidentialRelayResult.Success(
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", localEpoch, false, false, maxOf(after, currentSeq),
                            listOf(ownRosterEntry, targetRosterEntry), emptyList(),
                        )
                    )
                }
                // Server reports retired at epoch 3 (ahead of local epoch 2), pinning rekeyPinnedAtEpoch = 3.
                retireHandler = { _, _ -> ConfidentialRelayResult.Success(ConfidentialParticipantRetired(3L, rekeyRequired = true)) }
                commitHandler = { _, _ ->
                    currentSeq += 1L
                    val nextEpoch = localEpoch + 1L
                    val sha = if (localEpoch == 2L) sha2to3 else sha3to4
                    ConfidentialRelayResult.Success(
                        ConfidentialEpochCommitted(nextEpoch, envId1, currentSeq, currentSeq, listOf(deviceId, targetId), sha)
                    )
                }
            }
            val engine = FakeEngine().apply {
                restoreHandler = { ConfidentialRestoreResult.State(localEpoch) }
                currentGroupDeviceIdsHandler = { setOf(deviceId, targetId) }
                stageRotateHandler = {
                    if (localEpoch == 2L) ConfidentialPendingCommit(commitOpId, body2to3)
                    else ConfidentialPendingCommit("01950000-0000-7000-8000-0000000000c2", body3to4)
                }
                confirmHandler = { _, _ ->
                    localEpoch += 1L
                    localEpoch
                }
            }
            val coordinator = ConfidentialRelayCoordinator(
                orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
                InMemoryConfidentialClaimKeyStore(), InMemoryConfidentialRoomPersistence(), enabledGate,
            )
            assertTrue(coordinator.retireParticipant(targetId))
            assertTrue(coordinator.snapshot().rekeyRequired)

            // Rotate advances local epoch 2 -> 3, which is NOT strictly > pinned epoch 3: rekeyRequired stays true!
            assertTrue(coordinator.rotate())
            assertEquals(3L, coordinator.snapshot().epoch)
            assertTrue("rekeyRequired must stay true until local epoch > pinnedEpoch (3)", coordinator.snapshot().rekeyRequired)

            // Next rotate advances local epoch 3 -> 4 (> 3): pin clears cleanly!
            assertTrue(coordinator.rotate())
            assertEquals(4L, coordinator.snapshot().epoch)
            assertFalse(coordinator.snapshot().rekeyRequired)
        }
    }
}
