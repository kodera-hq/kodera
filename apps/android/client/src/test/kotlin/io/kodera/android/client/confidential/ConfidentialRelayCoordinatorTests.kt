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
        val commitCalls = AtomicInteger()
        val claimCalls = AtomicInteger()
        val readOpCalls = AtomicInteger()
        val sendCalls = AtomicInteger()
        val sendKeys = Collections.synchronizedList(mutableListOf<String>())
        val claimBodies = Collections.synchronizedList(mutableListOf<Pair<String, ByteArray>>())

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
        override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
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
        var stageRotateHandler: (List<ConfidentialRosterEntry>) -> ConfidentialPendingCommit = { throw UnsupportedOperationException() }
        var confirmHandler: (String, Long) -> Long = { _, _ -> 1L }
        var abortHandler: (String, List<ConfidentialRosterEntry>) -> Long = { _, _ -> 0L }
        var prepareAppHandler: (ByteArray) -> ByteArray = { """{"app":1}""".toByteArray() }
        var signClaimHandler: (String, Long) -> ByteArray = { target, ep ->
            """{"deviceId":"01950000-0000-7000-8000-0000000000a4","epoch":$ep,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 2 })}","targetDeviceId":"$target"}""".toByteArray()
        }
        var haltHandler: (ConfidentialRoomStop) -> Boolean = { true }
        var sealedStop: ConfidentialRoomStop? = null

        val confirmCalls = AtomicInteger()
        val abortCalls = AtomicInteger()
        val signClaimCalls = AtomicInteger()
        val rotateCalls = AtomicInteger()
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
        val executionOrder = Collections.synchronizedList(mutableListOf<Int>())

        val relay = FakeRelay().apply {
            discoverHandler = { discoveryOk() }
            val callIndex = AtomicInteger()
            listHandler = { after ->
                val idx = callIndex.incrementAndGet()
                executionOrder.add(idx)
                if (idx == 1) {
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
            val f1 = pool.submit<ConfidentialCoordinatorSnapshot> { coordinator.sync() }
            assertTrue(op1Entered.await(5, TimeUnit.SECONDS))

            val f2 = pool.submit<ConfidentialCoordinatorSnapshot> { coordinator.sync() }
            assertTrue(op2Queued.await(5, TimeUnit.SECONDS))

            val f3 = pool.submit<ConfidentialCoordinatorSnapshot> { coordinator.sync() }
            assertTrue(op3Queued.await(5, TimeUnit.SECONDS))

            releaseOp1.countDown()
            assertEquals(ConfidentialRoomPhase.READY, f1.get(5, TimeUnit.SECONDS).phase)
            assertEquals(ConfidentialRoomPhase.READY, f2.get(5, TimeUnit.SECONDS).phase)
            assertEquals(ConfidentialRoomPhase.READY, f3.get(5, TimeUnit.SECONDS).phase)
            assertEquals(listOf(1, 2, 3), executionOrder)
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
        val pending = ConfidentialPendingCommit(
            id = commitOpId,
            commitRequestBody = commitBody,
            claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)),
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
                commitHandler = { _, _ -> ConfidentialRelayResult.Failure(postErr) }
                readOpHandler = { _, op, _ ->
                    ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(op, 2L))
                }
            }
            val engine = FakeEngine()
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
            commitHandler = { _, _ ->
                ConfidentialRelayResult.Failure(ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.FORBIDDEN, 403)))
            }
            readOpHandler = { id, _, _ ->
                ConfidentialRelayResult.Success(
                    ConfidentialOperationOutcome.Refused(id, 2L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH, 403)
                )
            }
        }
        val engineRefused = FakeEngine().apply { abortHandler = { _, _ -> 2L } }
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
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
                claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)),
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
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
                claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)),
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
            val parked = ConfidentialParkedCommit(
                id = commitOpId,
                commitRequestBody = commitBody,
                targets = listOf(ConfidentialParkedTarget(targetId, targetPub)),
                claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, claimKey)),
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

        // Non-cancellation error from join on older welcome without roster DOES halt into catchUpRequired!
        engine.joinHandler = { _, _ -> throw IllegalStateException("missing epoch roster") }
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

        // Immediate stop (1 attempt only) on 403, 503, ProtocolViolation, PayloadTooLarge.
        val stopErrors = listOf(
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
}
