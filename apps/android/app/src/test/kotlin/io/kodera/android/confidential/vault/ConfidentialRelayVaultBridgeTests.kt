package io.kodera.android.confidential.vault

import io.kodera.android.client.confidential.CommitSettlement
import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialClaimStorageException
import io.kodera.android.client.confidential.ConfidentialClaimTarget
import io.kodera.android.client.confidential.ConfidentialDeliveryAckResult
import io.kodera.android.client.confidential.ConfidentialDeliveryReceipt
import io.kodera.android.client.confidential.ConfidentialEnvelopeKind
import io.kodera.android.client.confidential.ConfidentialEnvelopePage
import io.kodera.android.client.confidential.ConfidentialEpochCommitted
import io.kodera.android.client.confidential.ConfidentialHaltReadResult
import io.kodera.android.client.confidential.ConfidentialIngestResult
import io.kodera.android.client.confidential.ConfidentialKeyPackageClaim
import io.kodera.android.client.confidential.ConfidentialKrs1
import io.kodera.android.client.confidential.ConfidentialOperationOutcome
import io.kodera.android.client.confidential.ConfidentialParkedCommit
import io.kodera.android.client.confidential.ConfidentialParkedTarget
import io.kodera.android.client.confidential.ConfidentialPendingCommit
import io.kodera.android.client.confidential.ConfidentialPersistenceAck
import io.kodera.android.client.confidential.ConfidentialRecordedOperation
import io.kodera.android.client.confidential.ConfidentialRelayApi
import io.kodera.android.client.confidential.ConfidentialRelayCoordinator
import io.kodera.android.client.confidential.ConfidentialRelayError
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRelayResult
import io.kodera.android.client.confidential.ConfidentialRestoreResult
import io.kodera.android.client.confidential.ConfidentialRetainedClaim
import io.kodera.android.client.confidential.ConfidentialRoomDiscovery
import io.kodera.android.client.confidential.ConfidentialRoomEngine
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomPhase
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialRosterEntry
import io.kodera.android.client.confidential.ConfidentialRelayEnvelope
import io.kodera.android.client.confidential.ConfidentialRevokedDevice
import io.kodera.android.client.confidential.ConfidentialTrustScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialRelayVaultBridgeTests {

    @get:Rule val temporary = TemporaryFolder()
    private val base get() = temporary.root.canonicalFile

    private val ownerId = "01950000-0000-7000-8000-0000000000a0"
    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val memberId = "01950000-0000-7000-8000-0000000000a2"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val deviceId = "01950000-0000-7000-8000-0000000000a4"
    private val targetId = "01950000-0000-7000-8000-0000000000a5"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val commitOpId = "01950000-0000-7000-8000-0000000000c1"
    private val claimKey1 = "01950000-0000-7000-8000-0000000000d1"
    private val claimKey2 = "01950000-0000-7000-8000-0000000000d2"
    private val envId1 = "01950000-0000-7000-8000-0000000000e1"
    private val pubHex = "24".repeat(32)
    private val ownPub = ByteArray(32) { 0x24 }
    private val ownSigningKey = Base64.getEncoder().encodeToString(ownPub)
    private val ownRosterEntry = ConfidentialRosterEntry(deviceId, ownSigningKey, ownPub)
    private val scope = ConfidentialRoomScope(ownerId, orgId, memberId, pubHex, deviceId, roomId)
    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")

    private fun checkpoint(initial: Boolean, tag: String): ConfidentialBytes =
        ConfidentialBytes("KRH1".toByteArray() + ByteArray(8) + (if (initial) "KRI1" else "KDR1").toByteArray() + tag.toByteArray())

    private fun openStore(): AtomicConfidentialVaultStore =
        AtomicConfidentialVaultStore(base, "vault", {})

    private fun seedInitialRoom(
        store: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken,
        epoch: ULong,
        cursor: ULong,
    ) {
        val deviceReq = ConfidentialDeviceCasRequest(
            expectedHostGen = 0uL,
            newHostGen = 1uL,
            expectedDeviceNativeGen = 0uL,
            newNativeGen = 1uL,
            checkpoint = ConfidentialBytes("device-cp".toByteArray()),
            httpRecord = ConfidentialBytes("http-rec".toByteArray()),
            kmve1 = ConfidentialBytes("KMVE1".toByteArray()),
        )
        val roomReq = ConfidentialRoomCasRequest(
            scope = scope,
            expectedRoomGen = 0uL,
            roomGen = 1uL,
            expectedMarksGen = 0uL,
            marksGen = 1uL,
            epoch = epoch,
            cursor = cursor,
            checkpoint = checkpoint(initial = true, tag = "init-$epoch-$cursor"),
            marks = ConfidentialBytes("marks-init".toByteArray()),
        )
        store.compareAndSwapInitialRoom(ConfidentialInitialRoomCasRequest(scope, deviceReq, roomReq), authority)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun restartRecoveryWithSavedEpoch2Cursor5AdvancesCleanlyToEpoch3AndRetiresClaimSlot() {
        val authority1 = ConfidentialAuthorityToken()
        val store1 = openStore()
        seedInitialRoom(store1, authority1, epoch = 2uL, cursor = 5uL)

        // Retain a claim slot and bind operationId -> claimKey1 on disk before simulated restart.
        val claimStore1 = FileConfidentialClaimKeyStore(store1.vaultDir, authority1, checkNotMainThread = {})
        val claimBody = """{"deviceId":"$deviceId","epoch":2,"targetDeviceId":"$targetId"}""".toByteArray(Charsets.US_ASCII)
        claimStore1.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey1, claimBody) }
        claimStore1.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey1)))

        // Verify POSIX permissions on claim-slots dir and slots.json when supported.
        val slotsDir = File(store1.vaultDir, FileConfidentialClaimKeyStore.DIRECTORY_NAME)
        val slotsFile = File(slotsDir, FileConfidentialClaimKeyStore.FILE_NAME)
        assertTrue(slotsFile.isFile)
        try {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(slotsDir.toPath())))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(slotsFile.toPath())))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem.
        }

        // Simulate full restart: brand-new store, brand-new claim store, brand-new bridge, brand-new coordinator!
        val authority2 = ConfidentialAuthorityToken()
        val store2 = openStore()
        val claimStore2 = FileConfidentialClaimKeyStore(store2.vaultDir, authority2, checkNotMainThread = {})
        assertEquals(claimKey1, claimStore2.load(roomId, targetId, 2L)?.idempotencyKey)

        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                epoch: ULong,
                effectiveCursor: ULong,
            ): ConfidentialEngineRoomTransaction = ConfidentialEngineRoomTransaction(
                expectedRoomGeneration = current.generation,
                expectedMarksGeneration = current.marksGeneration,
                epoch = epoch,
                cursor = effectiveCursor,
                checkpoint = checkpoint(initial = false, tag = "ep-$epoch-cur-$effectiveCursor"),
                marks = ConfidentialBytes("marks-$epoch-$effectiveCursor".toByteArray()),
            )

            override fun terminalStopTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                stop: ConfidentialRoomStop,
            ): ConfidentialEngineTerminalStopTransaction = ConfidentialEngineTerminalStopTransaction(
                expectedRoomGeneration = current.generation,
                expectedMarksGeneration = current.marksGeneration,
                epoch = current.epoch,
                cursor = current.cursor,
                stop = stop,
                marks = ConfidentialBytes("terminal-marks".toByteArray()),
            )
        }
        val bridge2 = ConfidentialRelayVaultBridge(store2, claimStore2, authority2, provider, enabledGate)
        val seededCursor = bridge2.initialCursor(roomId)
        assertEquals(5L, seededCursor)

        val ct = ByteArray(16) { 0x42 }
        val ctSha = sha256Hex(ct)
        val commitBody = """{"ciphertext":"${Base64.getEncoder().encodeToString(ct)}","deviceId":"$deviceId","deviceIds":["$deviceId"],"epoch":2,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 1 })}"}""".toByteArray(Charsets.US_ASCII)
        val pending = ConfidentialPendingCommit(
            id = commitOpId,
            commitRequestBody = commitBody,
            claimTargets = listOf(ConfidentialClaimTarget(targetId, 2L, claimKey1)),
        )

        val relay = object : ConfidentialRelayApi {
            var currentEpoch = 2L
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) =
                ConfidentialRelayResult.Success(
                    ConfidentialRoomDiscovery(roomId, channelId, currentEpoch, "io.kodera.mls.v1", false, listOf(deviceId), 5L, "a".repeat(64), "2026-12-17T00:00:00Z", emptyList())
                )
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) =
                ConfidentialRelayResult.Success(
                    if (currentEpoch == 3L && after < 6L) {
                        ConfidentialEnvelopePage(
                            roomId, "io.kodera.mls.v1", 3L, false, false, 6L, listOf(ownRosterEntry),
                            listOf(ConfidentialRelayEnvelope(envId1, ConfidentialEnvelopeKind.COMMIT, 3L, 6L, deviceId, ct, listOf(ownRosterEntry))),
                        )
                    } else {
                        ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", currentEpoch, false, false, after, listOf(ownRosterEntry), emptyList())
                    }
                )
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialEpochCommitted> {
                currentEpoch = 3L
                return ConfidentialRelayResult.Success(ConfidentialEpochCommitted(3L, envId1, 6L, 6L, listOf(deviceId), ctSha))
            }
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) =
                ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Unknown(operation, 2L))
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }

        var confirmed = false
        val engine = object : ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>) =
                if (!confirmed) ConfidentialRestoreResult.State(2L, confirmedSequence = 5L, pendingCommit = pending)
                else ConfidentialRestoreResult.State(3L, confirmedSequence = 6L)
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = welcome.epoch
            override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) =
                ConfidentialIngestResult.EpochAdvanced(3L)
            override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long): Long {
                confirmed = true
                return 3L
            }
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>) = 2L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = throw UnsupportedOperationException()
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = throw UnsupportedOperationException()
            override fun halt(roomId: String, stop: ConfidentialRoomStop) = true
            override fun readStop(roomId: String): ConfidentialRoomStop? = null
        }

        val coordinator2 = ConfidentialRelayCoordinator(
            organisationId = orgId,
            roomId = roomId,
            channelId = channelId,
            deviceId = deviceId,
            signingKey = ownSigningKey,
            relay = relay,
            engine = engine,
            claimStore = claimStore2,
            persistence = bridge2,
            featureGate = enabledGate,
            initialCursor = seededCursor,
        )

        val snap = coordinator2.sync()
        assertEquals(ConfidentialRoomPhase.READY, snap.phase)
        assertEquals(3L, snap.epoch)
        assertEquals(6L, snap.durableCursor)

        // Verify persisted vault state across yet another fresh reopen!
        val reopened = openStore().loadSnapshot().rooms.single()
        assertEquals(3uL, reopened.epoch)
        assertEquals(6uL, reopened.cursor)
        assertNull("Claim slot must be durably retired on disk", FileConfidentialClaimKeyStore(store2.vaultDir, authority2, checkNotMainThread = {}).load(roomId, targetId, 2L))
    }

    @Test fun competingSameEpochSameCursorStaleGenerationIsRejectedViaCasAndReplayIsCleanNoOp() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()
        seedInitialRoom(store, authority, epoch = 2uL, cursor = 5uL)
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})

        var supplyStaleGeneration = false
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                epoch: ULong,
                effectiveCursor: ULong,
            ): ConfidentialEngineRoomTransaction {
                val expectedGen = if (supplyStaleGeneration) current.generation - 1uL else current.generation
                val expectedMarks = if (supplyStaleGeneration) current.marksGeneration - 1uL else current.marksGeneration
                return ConfidentialEngineRoomTransaction(
                    expectedRoomGeneration = expectedGen,
                    expectedMarksGeneration = expectedMarks,
                    epoch = epoch,
                    cursor = effectiveCursor,
                    checkpoint = checkpoint(initial = false, tag = "next-$epoch-$effectiveCursor"),
                    marks = ConfidentialBytes("marks-$epoch-$effectiveCursor".toByteArray()),
                )
            }
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate)

        // Same-epoch post-restart replay (cursor 3 < durable cursor 5) -> clean VerifiedReplay no-op carrying (2, 5).
        assertEquals(ConfidentialPersistenceAck.VerifiedReplay(2L, 5L), bridge.didAdvanceState(roomId, epoch = 2L, cursor = 3L))
        assertEquals(1uL, store.loadSnapshot().rooms.single().generation)

        // Epoch advance (2 -> 3) with lower cursor (0) still uses effectiveCursor = max(0, 5) = 5!
        assertEquals(ConfidentialPersistenceAck.Committed(3L, 5L), bridge.didAdvanceState(roomId, epoch = 3L, cursor = 0L))
        assertEquals(2uL, store.loadSnapshot().rooms.single().generation)

        // Competing same-epoch/same-cursor stale generation (expectedGen = 1 vs current 2) -> rejected via CAS!
        supplyStaleGeneration = true
        assertEquals(ConfidentialPersistenceAck.Unavailable, bridge.didAdvanceState(roomId, epoch = 3L, cursor = 5L))
        assertEquals(2uL, store.loadSnapshot().rooms.single().generation)
    }

    @Test fun terminalStopReturnsHonestFalseOnCasFailureAndTrueWhenDurablySealed() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()
        seedInitialRoom(store, authority, epoch = 2uL, cursor = 5uL)
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})

        var staleStopGen = true
        var includeDisallowedPin = false
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                stop: ConfidentialRoomStop,
            ): ConfidentialEngineTerminalStopTransaction {
                val digest = "cd".repeat(32)
                val pin = if (includeDisallowedPin) {
                    ConfidentialHistoryPin(
                        scope = current.scope,
                        expectedGeneration = current.generation,
                        generation = current.generation + 1uL,
                        checkpointSha256 = ConfidentialBytes(ConfidentialKrs1.encode(stop)).digest(),
                        cursor = current.cursor,
                        receipts = ConfidentialList(listOf(ConfidentialHistoryReceipt(current.cursor, "mls:${current.cursor}:$digest", digest))),
                        sealedHistory = ConfidentialBytes("KRY1-terminal".toByteArray()),
                    )
                } else null
                return ConfidentialEngineTerminalStopTransaction(
                    expectedRoomGeneration = if (staleStopGen) current.generation + 99uL else current.generation,
                    expectedMarksGeneration = current.marksGeneration,
                    epoch = current.epoch,
                    cursor = current.cursor,
                    stop = stop,
                    marks = ConfidentialBytes("fresh-terminal-marks".toByteArray()),
                    pendingSends = ConfidentialList(listOf(ConfidentialPendingSend("pending-1", ConfidentialBytes("ct".toByteArray())))),
                    historyPin = pin,
                )
            }
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate)

        // Honest false when CAS fails!
        assertFalse(bridge.write(roomId, ConfidentialRoomStop.RE_ADMISSION_REQUIRED))
        assertEquals(ConfidentialHaltReadResult.None, bridge.readHaltObligation(roomId))

        // Terminal stop transaction carrying a historyPin MUST be refused without stranding any pin in the vault!
        staleStopGen = false
        includeDisallowedPin = true
        assertFalse(bridge.write(roomId, ConfidentialRoomStop.RE_ADMISSION_REQUIRED))
        assertTrue("Terminal stop must NEVER strand an unretirable pin", store.pendingHistoryPins().isEmpty())
        assertEquals(ConfidentialHaltReadResult.None, bridge.readHaltObligation(roomId))

        // Returns true ONLY when durable KRS1 CAS succeeds and survives restart!
        includeDisallowedPin = false
        assertTrue(bridge.write(roomId, ConfidentialRoomStop.RE_ADMISSION_REQUIRED))
        val reopened = openStore()
        val savedRoom = reopened.loadSnapshot().rooms.single()
        assertArrayEquals(
            byteArrayOf(0x4b, 0x52, 0x53, 0x31, 0x01),
            savedRoom.checkpoint.copyBytes(),
        )
        assertEquals(listOf("pending-1"), savedRoom.pendingSends.map { it.id })

        val bridgeAfterRestart = ConfidentialRelayVaultBridge(
            reopened,
            FileConfidentialClaimKeyStore(reopened.vaultDir, authority, checkNotMainThread = {}),
            authority,
            provider,
            enabledGate,
        )
        assertEquals(
            ConfidentialHaltReadResult.Sealed(ConfidentialRoomStop.RE_ADMISSION_REQUIRED),
            bridgeAfterRestart.readHaltObligation(roomId),
        )
    }

    @Test fun authorityInvalidationMapsToDistinctAuthorityInvalidatedError() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()
        seedInitialRoom(store, authority, epoch = 1uL, cursor = 1uL)
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate)

        authority.invalidate()

        try {
            bridge.didAdvanceState(roomId, 1L, 2L)
            fail("Expected ConfidentialAuthorityInvalidatedException")
        } catch (_: ConfidentialAuthorityInvalidatedException) {
            // Expected.
        }
        try {
            claimStore.load(roomId, targetId, 1L)
            fail("Expected ConfidentialAuthorityInvalidatedException")
        } catch (_: ConfidentialAuthorityInvalidatedException) {
            // Expected.
        }

        // Coordinator maps invalidated authority to AUTHORITY_INVALIDATED (distinct from STORAGE).
        val relay = object : ConfidentialRelayApi {
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) =
                ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) = throw UnsupportedOperationException()
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) = throw UnsupportedOperationException()
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }
        val engine = object : ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>) = ConfidentialRestoreResult.Absent
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = 0L
            override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = ConfidentialIngestResult.Skipped
            override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = 0L
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>) = 0L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = throw UnsupportedOperationException()
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = throw UnsupportedOperationException()
            override fun halt(roomId: String, stop: ConfidentialRoomStop) = false
            override fun readStop(roomId: String): ConfidentialRoomStop? = null
        }
        val coordinator = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine, claimStore, bridge, enabledGate,
        )
        assertEquals(ConfidentialRoomFailure.AUTHORITY_INVALIDATED, coordinator.sync().failure)
    }

    @Test fun fileClaimKeyStoreEnforcesExpectedKeyMatchAndPrunesOldEpochs() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, maxSlots = 4, checkNotMainThread = {})
        val body = """{"deviceId":"$deviceId","epoch":1}""".toByteArray(Charsets.US_ASCII)

        claimStore.retainOrLoad(roomId, targetId, 1L) { ConfidentialRetainedClaim(claimKey1, body) }
        claimStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey2, body) }

        // Wrong expectedKey MUST NOT delete slot.
        assertFalse(claimStore.settle(roomId, targetId, 1L, claimKey2))
        assertNotNull(claimStore.load(roomId, targetId, 1L))

        // Exact expectedKey deletes slot.
        assertTrue(claimStore.settle(roomId, targetId, 1L, claimKey1))
        assertNull(claimStore.load(roomId, targetId, 1L))

        // Prune old epochs below 3 reclaims slot at epoch 2.
        assertEquals(1, claimStore.pruneEpochsBelow(roomId, 3L))
        assertNull(claimStore.load(roomId, targetId, 2L))

        // listOperationClaimIds persists across reopen and clears cleanly.
        claimStore.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey1)))
        val reopenedStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, maxSlots = 4, checkNotMainThread = {})
        assertEquals(listOf(commitOpId), reopenedStore.listOperationClaimIds(roomId))
        reopenedStore.clearOperationClaims(roomId, commitOpId)
        assertTrue(reopenedStore.listOperationClaimIds(roomId).isEmpty())
    }

    @Test fun rustFormatParkedCommitRestartSettlesExactBoundKeyWithoutTouchingReplacementClaim() {
        val authority = ConfidentialAuthorityToken()
        val store1 = openStore()
        seedInitialRoom(store1, authority, epoch = 2uL, cursor = 5uL)
        val claimStore1 = FileConfidentialClaimKeyStore(store1.vaultDir, authority, checkNotMainThread = {})
        val claimBody = """{"deviceId":"$deviceId","epoch":2,"targetDeviceId":"$targetId"}""".toByteArray(Charsets.US_ASCII)

        // Bind parked commit opId -> targetId@epoch2 with claimKey1 on disk before restart.
        claimStore1.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey1, claimBody) }
        claimStore1.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey1)))

        // Case A: Restart with Rust-compatible parked commit (empty in-memory claimTargets) -> refused settles claimKey1!
        val ct = ByteArray(16) { 0x33 }
        val commitBody = """{"ciphertext":"${Base64.getEncoder().encodeToString(ct)}","deviceId":"$deviceId","deviceIds":["$deviceId"],"epoch":2,"signature":"${Base64.getEncoder().encodeToString(ByteArray(64) { 1 })}"}""".toByteArray(Charsets.US_ASCII)
        val rustParked = ConfidentialParkedCommit(
            id = commitOpId,
            commitRequestBody = commitBody,
            targets = listOf(ConfidentialParkedTarget(targetId, ByteArray(32) { 0x55 })),
            claimTargets = emptyList(), // Rust RoomParkedCommit carries NO host expectedKey!
        )

        val store2 = openStore()
        val claimStore2 = FileConfidentialClaimKeyStore(store2.vaultDir, authority, checkNotMainThread = {})
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) =
                ConfidentialEngineRoomTransaction(current.generation, current.marksGeneration, epoch, effectiveCursor, checkpoint(false, "abort"), ConfidentialBytes("m".toByteArray()))
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge2 = ConfidentialRelayVaultBridge(store2, claimStore2, authority, provider, enabledGate)
        val relaySuperseded = object : ConfidentialRelayApi {
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) =
                ConfidentialRelayResult.Success(ConfidentialRoomDiscovery(roomId, channelId, 3L, "io.kodera.mls.v1", false, listOf(deviceId), 5L, "a".repeat(64), "2026-12-17T00:00:00Z", emptyList()))
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) =
                ConfidentialRelayResult.Success(ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 3L, false, false, after, listOf(ownRosterEntry), emptyList()))
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) =
                ConfidentialRelayResult.Success(ConfidentialOperationOutcome.Superseded(operationId, 3L, 2L, ConfidentialRecordedOperation.COMMIT_EPOCH))
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }
        val engine = object : ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>) = ConfidentialRestoreResult.Withheld(2L, rustParked)
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = 0L
            override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = ConfidentialIngestResult.Skipped
            override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = 3L
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>) = 2L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = throw UnsupportedOperationException()
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = throw UnsupportedOperationException()
            override fun halt(roomId: String, stop: ConfidentialRoomStop) = true
            override fun readStop(roomId: String): ConfidentialRoomStop? = null
        }

        val c2 = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relaySuperseded, engine,
            claimStore2, bridge2, enabledGate, initialCursor = 5L,
        )
        assertEquals(ConfidentialRoomFailure.CONFLICT, c2.sync().failure)
        assertNull("Bound claimKey1 MUST be settled on disk from Rust parked commit", claimStore2.load(roomId, targetId, 2L))
        assertTrue(claimStore2.loadOperationClaims(roomId, commitOpId).isEmpty())

        // Case B: If the slot now holds a REPLACEMENT claim (claimKey2), settling opId bound to claimKey1 MUST NOT delete claimKey2!
        claimStore2.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey2, claimBody) }
        claimStore2.bindOperationClaims(roomId, commitOpId, listOf(ConfidentialClaimTarget(targetId, 2L, claimKey1)))
        val c3 = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relaySuperseded, engine,
            claimStore2, bridge2, enabledGate, initialCursor = 5L,
        )
        assertEquals(ConfidentialRoomFailure.CONFLICT, c3.sync().failure)
        assertEquals("Replacement claimKey2 MUST remain untouched!", claimKey2, claimStore2.load(roomId, targetId, 2L)?.idempotencyKey)
    }

    @Test fun vaultBridgePinsVerifiesRetiresExactPinAndDiscardsUncommittedPinOnCasFailure() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()
        seedInitialRoom(store, authority, epoch = 1uL, cursor = 1uL)
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})

        val digest2 = "56".repeat(32)
        val digest3 = "78".repeat(32)
        var forceCasConflict = false
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                epoch: ULong,
                effectiveCursor: ULong,
            ): ConfidentialEngineRoomTransaction {
                val nextCp = checkpoint(false, "msg-$effectiveCursor")
                val digest = if (effectiveCursor == 2uL) digest2 else digest3
                val pin = ConfidentialHistoryPin(
                    scope = current.scope,
                    expectedGeneration = current.generation,
                    generation = current.generation + 1uL,
                    checkpointSha256 = nextCp.digest(),
                    cursor = effectiveCursor,
                    receipts = ConfidentialList(listOf(ConfidentialHistoryReceipt(effectiveCursor, "mls:$effectiveCursor:$digest", digest))),
                    sealedHistory = ConfidentialBytes("KRY1-msg-$effectiveCursor".toByteArray()),
                )
                return ConfidentialEngineRoomTransaction(
                    // When forceCasConflict is true, pinHistory succeeds at current.generation while CAS conflicts on marksGen!
                    expectedRoomGeneration = current.generation,
                    expectedMarksGeneration = if (forceCasConflict) current.marksGeneration + 99uL else current.marksGeneration,
                    epoch = epoch,
                    cursor = effectiveCursor,
                    checkpoint = nextCp,
                    marks = ConfidentialBytes("marks-msg-$effectiveCursor".toByteArray()),
                    historyPin = pin,
                )
            }
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate)

        // 1) CAS failure AFTER pinHistory MUST discard the uncommitted pin cleanly!
        forceCasConflict = true
        assertEquals(ConfidentialPersistenceAck.Unavailable, bridge.didAdvanceState(roomId, 1L, 2L))
        assertTrue("Uncommitted pin MUST be discarded after CAS failure", store.pendingHistoryPins().isEmpty())

        // 2) Commit two pins at seq=2 and seq=3.
        forceCasConflict = false
        assertEquals(ConfidentialPersistenceAck.Committed(1L, 2L, hasHistoryPin = true), bridge.didAdvanceState(roomId, 1L, 2L))
        assertEquals(ConfidentialPersistenceAck.Committed(1L, 3L, hasHistoryPin = true), bridge.didAdvanceState(roomId, 1L, 3L))
        assertEquals(2, store.pendingHistoryPins().size)

        // 3) Empty or wrong visible receipts MUST return false WITHOUT retiring the pin!
        assertFalse(bridge.didDeliverVisibleHistory(roomId, 2L, emptyList()))
        assertFalse(bridge.didDeliverVisibleHistory(roomId, 2L, listOf(ConfidentialDeliveryReceipt(2L, "wrong-id", digest2))))
        assertEquals(2, store.pendingHistoryPins().size)

        // 4) Retiring seq=3 with its real receipt retires ONLY seq=3 (NEVER bulk-retiring seq=2)!
        val receipt3 = ConfidentialDeliveryReceipt(3L, "mls:3:$digest3", digest3)
        assertTrue(bridge.didDeliverVisibleHistory(roomId, 3L, listOf(receipt3)))
        assertEquals(1, store.pendingHistoryPins().size)
        assertEquals(2uL, store.pendingHistoryPins().single().cursor)

        // 5) Retiring seq=2 with its real receipt retires the remaining pin.
        val receipt2 = ConfidentialDeliveryReceipt(2L, "mls:2:$digest2", digest2)
        assertTrue(bridge.didDeliverVisibleHistory(roomId, 2L, listOf(receipt2)))
        assertTrue(store.pendingHistoryPins().isEmpty())
    }

    @Test fun crashRestartReloadsCommittedHistoryPinAndReplaysBeforeFeedAdvancement() {
        val authority1 = ConfidentialAuthorityToken()
        val store1 = openStore()
        seedInitialRoom(store1, authority1, epoch = 1uL, cursor = 1uL)
        val claimStore1 = FileConfidentialClaimKeyStore(store1.vaultDir, authority1, checkNotMainThread = {})
        val digest2 = "ab".repeat(32)
        val provider1 = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(
                roomId: String,
                current: ConfidentialRoomRecord,
                epoch: ULong,
                effectiveCursor: ULong,
            ): ConfidentialEngineRoomTransaction {
                val nextCp = checkpoint(false, "msg-$effectiveCursor")
                val pin = ConfidentialHistoryPin(
                    scope = current.scope,
                    expectedGeneration = current.generation,
                    generation = current.generation + 1uL,
                    checkpointSha256 = nextCp.digest(),
                    cursor = effectiveCursor,
                    receipts = ConfidentialList(listOf(ConfidentialHistoryReceipt(effectiveCursor, "mls:$effectiveCursor:$digest2", digest2))),
                    sealedHistory = ConfidentialBytes("KRY1-crash-recovery".toByteArray()),
                )
                return ConfidentialEngineRoomTransaction(
                    expectedRoomGeneration = current.generation,
                    expectedMarksGeneration = current.marksGeneration,
                    epoch = epoch,
                    cursor = effectiveCursor,
                    checkpoint = nextCp,
                    marks = ConfidentialBytes("marks-crash".toByteArray()),
                    historyPin = pin,
                )
            }
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge1 = ConfidentialRelayVaultBridge(store1, claimStore1, authority1, provider1, enabledGate)
        // Commit room CAS + history pin at cursor=2, then simulate process crash BEFORE visible delivery!
        assertEquals(ConfidentialPersistenceAck.Committed(1L, 2L, hasHistoryPin = true), bridge1.didAdvanceState(roomId, 1L, 2L))
        assertEquals(1, store1.pendingHistoryPins().size)

        // Full restart with brand-new store, claim store, bridge, and coordinator!
        val authority2 = ConfidentialAuthorityToken()
        val store2 = openStore()
        val claimStore2 = FileConfidentialClaimKeyStore(store2.vaultDir, authority2, checkNotMainThread = {})
        val bridge2 = ConfidentialRelayVaultBridge(store2, claimStore2, authority2, provider1, enabledGate)
        assertEquals(2L, bridge2.initialCursor(roomId))
        val pending = bridge2.pendingVisibleDeliveries(roomId)
        assertEquals(1, pending.size)
        assertEquals(2L, pending.single().cursor)
        assertArrayEquals("KRY1-crash-recovery".toByteArray(), pending.single().sealedHistory)

        val relay = object : ConfidentialRelayApi {
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) =
                ConfidentialRelayResult.Success(ConfidentialRoomDiscovery(roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(deviceId), 2L, "a".repeat(64), "2026-12-17T00:00:00Z", emptyList()))
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) =
                ConfidentialRelayResult.Success(ConfidentialEnvelopePage(roomId, "io.kodera.mls.v1", 1L, false, false, after, listOf(ownRosterEntry), emptyList()))
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) = throw UnsupportedOperationException()
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }
        val acked = mutableListOf<Long>()
        val engine = object : ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>) = ConfidentialRestoreResult.State(1L, confirmedSequence = 2L)
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = 1L
            override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = ConfidentialIngestResult.Skipped
            override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = 1L
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>) = 1L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = throw UnsupportedOperationException()
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = throw UnsupportedOperationException()
            override fun acknowledgeDelivery(roomId: String, sequence: Long): ConfidentialDeliveryAckResult {
                acked.add(sequence)
                return ConfidentialDeliveryAckResult.ACKNOWLEDGED
            }
            override fun halt(roomId: String, stop: ConfidentialRoomStop) = true
            override fun readStop(roomId: String): ConfidentialRoomStop? = null
        }

        // 1) Without onReplayPendingDelivery, coordinator MUST fail closed (STORAGE) and leave pin intact!
        val cNoReplay = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            claimStore2, bridge2, enabledGate, initialCursor = bridge2.initialCursor(roomId),
        )
        assertEquals(ConfidentialRoomFailure.STORAGE, cNoReplay.sync().failure)
        assertEquals(1, store2.pendingHistoryPins().size)

        // 2) With real onReplayPendingDelivery returning visible receipts, pin is replayed, retired, and room reaches READY!
        val replayedPayloads = mutableListOf<ByteArray>()
        val cReplay = ConfidentialRelayCoordinator(
            orgId, roomId, channelId, deviceId, ownSigningKey, relay, engine,
            claimStore2, bridge2, enabledGate, initialCursor = bridge2.initialCursor(roomId),
            onReplayPendingDelivery = { delivery ->
                replayedPayloads.add(delivery.sealedHistory)
                delivery.receipts
            },
        )
        val snap = cReplay.sync()
        assertEquals(ConfidentialRoomPhase.READY, snap.phase)
        assertEquals(1, replayedPayloads.size)
        assertArrayEquals("KRY1-crash-recovery".toByteArray(), replayedPayloads.single())
        assertEquals(listOf(2L), acked)
        assertTrue("Replayed pin MUST be retired durably on disk", openStore().pendingHistoryPins().isEmpty())
    }

    @Test fun claimStoreEnforcesStrictPosixHonestFsyncPostMoveAuthorityAndInitialCursorPropagatesCorruption() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()

        // Absent room -> initialCursor returns 0L.
        val noopProvider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, noopProvider, enabledGate)
        assertEquals(0L, bridge.initialCursor(roomId))

        val body = """{"deviceId":"$deviceId","epoch":1}""".toByteArray(Charsets.US_ASCII)
        claimStore.retainOrLoad(roomId, targetId, 1L) { ConfidentialRetainedClaim(claimKey1, body) }

        // Verify .slots.lock and slots.json carry 0600 permissions on POSIX filesystems.
        val lockFile = File(File(store.vaultDir, FileConfidentialClaimKeyStore.DIRECTORY_NAME), ".slots.lock")
        assertTrue(lockFile.exists())
        try {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile.toPath())))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem.
        }

        // Honest fsync: IOException in directory sync MUST propagate as ConfidentialClaimStorageException!
        val failingSyncStore = FileConfidentialClaimKeyStore(
            vaultDir = store.vaultDir,
            authority = authority,
            maxSlots = 16,
            checkNotMainThread = {},
            afterMoveObserver = null,
            directorySync = { throw IOException("simulated fsync EIO") },
        )
        try {
            failingSyncStore.retainOrLoad(roomId, targetId, 99L) { ConfidentialRetainedClaim(claimKey2, body) }
            fail("Expected ConfidentialClaimStorageException on fsync IOException")
        } catch (_: ConfidentialClaimStorageException) {
            // Expected.
        }

        // Interruption exceptions (ClosedByInterruptException / InterruptedIOException) propagate as CancellationException!
        for ((index, interruptError) in listOf<IOException>(ClosedByInterruptException(), InterruptedIOException("interrupted")).withIndex()) {
            val interruptStore = FileConfidentialClaimKeyStore(
                vaultDir = store.vaultDir,
                authority = authority,
                maxSlots = 16,
                checkNotMainThread = {},
                afterMoveObserver = null,
                directorySync = { throw interruptError },
            )
            try {
                interruptStore.retainOrLoad(roomId, targetId, 98L - index) { ConfidentialRetainedClaim(claimKey2, body) }
                fail("Expected CancellationException for $interruptError")
            } catch (_: CancellationException) {
                assertTrue("Interrupt flag must be preserved", Thread.interrupted())
            }
        }

        // Post-move authority invalidation check MUST throw ConfidentialAuthorityInvalidatedException!
        val postMoveAuthority = ConfidentialAuthorityToken()
        val postMoveStore = FileConfidentialClaimKeyStore(
            vaultDir = store.vaultDir,
            authority = postMoveAuthority,
            maxSlots = 16,
            checkNotMainThread = {},
            afterMoveObserver = { postMoveAuthority.invalidate() },
            directorySync = FileConfidentialClaimKeyStore::syncDirectoryStrict,
        )
        try {
            postMoveStore.retainOrLoad(roomId, targetId, 2L) { ConfidentialRetainedClaim(claimKey2, body) }
            fail("Expected ConfidentialAuthorityInvalidatedException after post-move invalidation")
        } catch (_: ConfidentialAuthorityInvalidatedException) {
            // Expected.
        }

        // Corrupted vault manifest -> initialCursor MUST propagate ConfidentialVaultException instead of returning 0L!
        File(store.vaultDir, "manifest.json").writeText("{corrupt")
        try {
            bridge.initialCursor(roomId)
            fail("Expected ConfidentialVaultException on corrupted vault manifest")
        } catch (error: ConfidentialVaultException) {
            assertEquals(ConfidentialVaultError.RestoreRequired, error.error)
        }
    }

    @Test fun selfDeviceRevocationTearsDownAndWipesVaultCustodyAndTrustStoreOnDisk() {
        val authority = ConfidentialAuthorityToken()
        val store = openStore()

        val keys = LinkedHashMap<String, javax.crypto.SecretKey>()
        val backend = object : ConfidentialKeystoreBackend {
            override fun create(alias: String, strongBox: Boolean): javax.crypto.SecretKey =
                javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it }
            override fun existing(alias: String): javax.crypto.SecretKey? = keys[alias]
            override fun aliases(): List<String> = keys.keys.toList()
            override fun delete(alias: String) { keys.remove(alias) }
        }
        val custody = ConfidentialHostSecretCustody(
            store.vaultDir,
            "vault",
            backend,
            FileConfidentialWrapStore(File(store.vaultDir, ".custody")),
            { true },
            {},
        )
        custody.loadOrCreateHostSecret().close()
        assertTrue(keys.isNotEmpty())
        seedInitialRoom(store, authority, epoch = 1uL, cursor = 1uL)

        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val trustStore = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})
        val trustScope = ConfidentialTrustScope(orgId, memberId, deviceId)
        trustStore.pin(trustScope, targetId, Base64.getEncoder().encodeToString(ByteArray(32) { 0x66 }))
        val pinsFile = File(File(store.vaultDir, FileConfidentialTrustStore.DIRECTORY_NAME), FileConfidentialTrustStore.FILE_NAME)
        val manifestFile = File(store.vaultDir, "manifest.json")
        assertTrue(pinsFile.exists())
        assertTrue(manifestFile.exists())

        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate, trustStore, custody)

        val relay = object : ConfidentialRelayApi {
            override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) =
                ConfidentialRelayResult.Success(ConfidentialRevokedDevice(deviceId, revoked = true))
            override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) = throw UnsupportedOperationException()
            override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperation, signedBody: ByteArray) = throw UnsupportedOperationException()
            override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) = throw UnsupportedOperationException()
            override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun getKeyBackup(organisationId: String) = throw UnsupportedOperationException()
            override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
            override fun discardKeyBackup(organisationId: String) = throw UnsupportedOperationException()
        }
        val engine = object : ConfidentialRoomEngine {
            override fun restore(roomId: String, roster: List<ConfidentialRosterEntry>) = ConfidentialRestoreResult.Absent
            override fun create(roomId: String) = 0L
            override fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = 0L
            override fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>) = ConfidentialIngestResult.Skipped
            override fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>) = throw UnsupportedOperationException()
            override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = 0L
            override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>) = 0L
            override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = throw UnsupportedOperationException()
            override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = throw UnsupportedOperationException()
            override fun signRevokeDevice(targetDeviceId: String) = """{"deviceId":"$deviceId","targetDeviceId":"$targetDeviceId"}""".toByteArray()
            override fun halt(roomId: String, stop: ConfidentialRoomStop) = true
            override fun readStop(roomId: String) = null
        }

        val coordinator = ConfidentialRelayCoordinator(
            organisationId = orgId,
            roomId = roomId,
            channelId = channelId,
            deviceId = deviceId,
            signingKey = ownSigningKey,
            relay = relay,
            engine = engine,
            claimStore = claimStore,
            persistence = bridge,
            featureGate = enabledGate,
            membershipId = memberId,
            trustStore = trustStore,
            onSelfDeviceRevoked = bridge.createSelfDeviceRevokedHandler(),
        )

        assertTrue(coordinator.revokeDevice(deviceId))
        assertFalse("Authority must be invalidated after self-revocation", authority.isCurrent())
        assertFalse("Vault manifest must be wiped on disk", manifestFile.exists())
        assertFalse("Trust store pins file must be wiped on disk", pinsFile.exists())
        assertTrue("Host keystore custody must be wiped", keys.isEmpty())
        assertTrue("Vault directory must contain no surviving files", store.vaultDir.listFiles().orEmpty().isEmpty())

        // Misconfigured bridge without custody MUST fail loudly with IllegalStateException rather than silently succeeding!
        val authority2 = ConfidentialAuthorityToken()
        val store2 = AtomicConfidentialVaultStore(base, "vault-no-custody", {})
        val claimStore2 = FileConfidentialClaimKeyStore(store2.vaultDir, authority2, checkNotMainThread = {})
        val bridgeNoCustody = ConfidentialRelayVaultBridge(store2, claimStore2, authority2, provider, enabledGate, trustStore = null, custody = null)
        try {
            bridgeNoCustody.teardownOnSelfDeviceRevoked()
            fail("Expected IllegalStateException when custody is missing")
        } catch (_: IllegalStateException) {
            assertFalse("Authority must still be invalidated before failing", authority2.isCurrent())
        }
    }

    @Test fun teardownOnSelfDeviceRevokedRethrowsBeforeVaultWipeErrorAfterCompletingWipe() {
        val base = temporary.root.canonicalFile
        val authority = ConfidentialAuthorityToken()
        val store = AtomicConfidentialVaultStore(base, "vault-before-error", {})
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val trustStore = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})
        val keys = LinkedHashMap<String, javax.crypto.SecretKey>()
        val backend = object : ConfidentialKeystoreBackend {
            override fun create(alias: String, strongBox: Boolean): javax.crypto.SecretKey =
                javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it }
            override fun existing(alias: String): javax.crypto.SecretKey? = keys[alias]
            override fun aliases(): List<String> = keys.keys.toList()
            override fun delete(alias: String) { keys.remove(alias) }
        }
        val custody = ConfidentialHostSecretCustody(
            store.vaultDir,
            "vault-before-error",
            backend,
            FileConfidentialWrapStore(File(store.vaultDir, ".custody")),
            { true },
            {},
        )
        custody.loadOrCreateHostSecret().close()
        val scope = ConfidentialTrustScope(orgId, memberId, deviceId)
        trustStore.pin(scope, "01950000-0000-7000-8000-0000000000c2", Base64.getEncoder().encodeToString(ByteArray(32) { 0x22 }))
        val pinsFile = File(File(store.vaultDir, FileConfidentialTrustStore.DIRECTORY_NAME), FileConfidentialTrustStore.FILE_NAME)
        assertTrue(pinsFile.exists())

        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, enabledGate, trustStore, custody)
        val beforeFailure = IllegalStateException("engine close failed")
        try {
            bridge.teardownOnSelfDeviceRevoked(beforeVaultWipe = { throw beforeFailure })
            fail("Expected beforeVaultWipe failure to propagate loudly")
        } catch (thrown: IllegalStateException) {
            assertEquals("engine close failed", thrown.message)
        }
        assertFalse("Authority must be invalidated", authority.isCurrent())
        assertFalse("Trust store pins file must still be wiped even when beforeVaultWipe throws", pinsFile.exists())
        assertTrue("Host keystore custody must still be wiped", keys.isEmpty())
        assertTrue("Vault directory must contain no surviving files", store.vaultDir.listFiles().orEmpty().isEmpty())

        // When both beforeVaultWipe and missing custody fail, secondary error is attached via addSuppressed!
        val authority2 = ConfidentialAuthorityToken()
        val store2 = AtomicConfidentialVaultStore(base, "vault-both-errors", {})
        val claimStore2 = FileConfidentialClaimKeyStore(store2.vaultDir, authority2, checkNotMainThread = {})
        val bridgeNoCustody = ConfidentialRelayVaultBridge(store2, claimStore2, authority2, provider, enabledGate, null, null)
        try {
            bridgeNoCustody.teardownOnSelfDeviceRevoked(beforeVaultWipe = { throw IllegalArgumentException("hook failed") })
            fail("Expected primary error")
        } catch (thrown: IllegalArgumentException) {
            assertEquals("hook failed", thrown.message)
            assertEquals(1, thrown.suppressed.size)
            assertTrue(thrown.suppressed[0] is IllegalStateException)
        }
    }
}
