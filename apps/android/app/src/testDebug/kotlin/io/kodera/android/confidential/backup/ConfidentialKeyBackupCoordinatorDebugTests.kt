package io.kodera.android.confidential.backup

import io.kodera.android.client.confidential.ConfidentialKeyBackupArchive
import io.kodera.android.client.confidential.ConfidentialKeyBackupDiscarded
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.client.confidential.ConfidentialProblem
import io.kodera.android.client.confidential.ConfidentialProblemTypes
import io.kodera.android.client.confidential.ConfidentialRecordedOperation
import io.kodera.android.client.confidential.ConfidentialRelayApi
import io.kodera.android.client.confidential.ConfidentialRelayError
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRelayResult
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialBytes
import io.kodera.android.confidential.vault.ConfidentialDeviceCasRequest
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.confidential.vault.ConfidentialVaultWritePoint
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialKeyBackupCoordinatorDebugTests {

    @get:Rule val temporary = TemporaryFolder()
    private val base get() = temporary.root.canonicalFile

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val accountId = "01950000-0000-7000-8000-0000000000b1"
    private val deviceId = "01950000-0000-7000-8000-0000000000c1"
    private val membershipId = "01950000-0000-7000-8000-0000000000d1"
    private val publishScope = ConfidentialKeyBackupScope(orgId, accountId, deviceId, membershipId)
    private val freshDeviceRestoreScope = ConfidentialKeyBackupScope(orgId, accountId, deviceId = null, membershipId = null)
    private val enabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")

    private fun openStore(name: String = "vault-${UUID.randomUUID()}"): AtomicConfidentialVaultStore =
        AtomicConfidentialVaultStore(base, name, {})

    /** Independently constructs a Web-sealed KVKB1 recovery-key capsule at arbitrary epochs up to 2^53 - 1. */
    private fun sealWebRecoveryCapsule(plaintext: ByteArray, epoch: Long, recoveryKey: ByteArray): ByteArray {
        val salt = ByteArray(16) { it.toByte() }
        val iv = ByteArray(12) { (it + 16).toByte() }
        val aad = "[\"kodera-zk-key-backup\",1,\"$orgId\",\"$accountId\",$epoch,\"recovery-key\",0]".toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(recoveryKey)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(aad)
        val aesKey = mac.doFinal(byteArrayOf(1))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        val header = (aad.toString(Charsets.UTF_8).dropLast(1) +
            ",\"${Base64.getEncoder().encodeToString(salt)}\",\"${Base64.getEncoder().encodeToString(iv)}\"]")
            .toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(9 + header.size + ciphertext.size)
            .put("KVKB1".toByteArray(Charsets.US_ASCII))
            .putInt(header.size)
            .put(header)
            .put(ciphertext)
            .array()
    }

    private class FakeRelayApi : ConfidentialRelayApi {
        var getHandler: (String) -> ConfidentialRelayResult<ConfidentialKeyBackupArchive> = {
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.NOT_FOUND, 404))
            )
        }
        var publishHandler: (String, ByteArray, String) -> ConfidentialRelayResult<ConfidentialKeyBackupMetadata> = { _, _, _ ->
            throw UnsupportedOperationException("publishHandler not configured")
        }
        var discardHandler: (String) -> ConfidentialRelayResult<ConfidentialKeyBackupDiscarded> = {
            ConfidentialRelayResult.Success(ConfidentialKeyBackupDiscarded(nextBackupEpoch = 2L))
        }
        val publishCalls = mutableListOf<Triple<String, ByteArray, String>>()

        override fun getKeyBackup(organisationId: String) = getHandler(organisationId)
        override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String): ConfidentialRelayResult<ConfidentialKeyBackupMetadata> {
            publishCalls.add(Triple(organisationId, signedBody.copyOf(), idempotencyKey))
            return publishHandler(organisationId, signedBody, idempotencyKey)
        }
        override fun discardKeyBackup(organisationId: String) = discardHandler(organisationId)

        override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
        override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = throw UnsupportedOperationException()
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
    }

    private inner class FakeEngine(
        private val events: MutableList<String> = mutableListOf(),
        var exportedPlaintext: ByteArray = "vault-backup-plaintext-v1".toByteArray(),
        var onOpenInMemory: (() -> Unit)? = null,
        var restoredIdentityFactory: (ByteArray, ConfidentialKeyBackupScope) -> ConfidentialRestoredIdentity = { _, _ ->
            ConfidentialRestoredIdentity(
                organisationId = orgId,
                accountId = accountId,
                deviceId = deviceId,
                membershipId = membershipId,
                hostGeneration = 42uL,
                nativeGeneration = 17uL,
                deviceCheckpoint = ConfidentialBytes("restored-device-cp".toByteArray()),
                deviceHttpRecord = ConfidentialBytes("restored-http-rec".toByteArray()),
                kmve1 = ConfidentialBytes("KMVE1-restored".toByteArray()),
            )
        },
    ) : ConfidentialKeyBackupEngine {
        var openCalls = 0
        var lastSignedCapsule: ByteArray? = null

        override fun exportBackupPlaintext(scope: ConfidentialKeyBackupScope): ByteArray {
            events.add("export")
            return exportedPlaintext.copyOf()
        }

        override fun signPublishKeyBackup(scope: ConfidentialKeyBackupScope, backupEpoch: Long, capsule: ByteArray): ByteArray {
            events.add("sign:$backupEpoch")
            lastSignedCapsule = capsule.copyOf()
            return """{"backupEpoch":$backupEpoch,"deviceId":"${scope.deviceId}"}""".toByteArray()
        }

        override fun openRestoredIdentityInMemory(plaintext: ByteArray, scope: ConfidentialKeyBackupScope): ConfidentialRestoredIdentity {
            openCalls++
            events.add("openInMemory")
            onOpenInMemory?.invoke()
            return restoredIdentityFactory(plaintext, scope)
        }
    }

    private class FakeFence(
        private val events: MutableList<String> = mutableListOf(),
    ) : ConfidentialPriorIncarnationFence {
        val calls = mutableListOf<List<String>>()
        var handler: (String, String, String, String) -> ConfidentialPriorIncarnationFenceReceipt = { o, a, d, m ->
            ConfidentialPriorIncarnationFenceReceipt(
                fenced = true,
                organisationId = o,
                accountId = a,
                deviceId = d,
                membershipId = m,
            )
        }

        override fun establishPriorIncarnationFence(
            organisationId: String,
            accountId: String,
            deviceId: String,
            membershipId: String,
        ): ConfidentialPriorIncarnationFenceReceipt {
            events.add("fence:$deviceId:$membershipId")
            calls.add(listOf(organisationId, accountId, deviceId, membershipId))
            return handler(organisationId, accountId, deviceId, membershipId)
        }
    }

    @Test fun dec4FileRestoreAuthenticatesBeforeFencingPreservesGenerationsAcceptsWebMaxEpochAndDoesNotAdvanceRemoteEpoch() {
        val events = mutableListOf<String>()
        val store = openStore()
        val relay = FakeRelayApi()
        val engine = FakeEngine(events)
        val fence = FakeFence(events)
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = store,
            engine = engine,
            fence = fence,
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        val rawKey = ByteArray(32) { (it + 7).toByte() }
        val webCapsule = sealWebRecoveryCapsule("web-max-epoch-plaintext".toByteArray(), Kvkb1.MAX_EPOCH, rawKey)
        val secret = ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))

        val outcome = coordinator.restoreFromFile(freshDeviceRestoreScope, webCapsule, secret)
        assertTrue(secret.isZeroized)
        assertTrue(outcome is ConfidentialKeyBackupOutcome.Success)
        val completed = (outcome as ConfidentialKeyBackupOutcome.Success).value
        assertEquals("ConfidentialRestoreCompleted([REDACTED])", completed.toString())
        assertEquals(deviceId, completed.identity.deviceId)
        assertEquals(membershipId, completed.identity.membershipId)
        assertEquals(42uL, completed.identity.hostGeneration)
        assertEquals(17uL, completed.identity.nativeGeneration)
        assertEquals(Kvkb1.MAX_EPOCH, completed.backupEpoch)

        // DEC-4 order: openInMemory strictly BEFORE fence, with authenticated deviceId & membershipId.
        assertEquals(listOf("openInMemory", "fence:$deviceId:$membershipId"), events)
        assertEquals(listOf(listOf(orgId, accountId, deviceId, membershipId)), fence.calls)

        // Local file restore MUST NOT advance remote nextBackupEpoch!
        assertEquals(1L, coordinator.currentNextBackupEpoch())

        val persisted = store.loadSnapshot().device!!
        assertEquals(42uL, persisted.hostGen)
        assertEquals(17uL, persisted.nativeGen)
    }

    @Test fun dec4RelayRestoreAdvancesRemoteEpochAndRechecksAuthorityAndTombstoneRightBeforeFencing() {
        // 1. Relay restore advances remote nextBackupEpoch.
        val rawKey = ByteArray(32) { (it + 9).toByte() }
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey("relay-restore-payload".toByteArray(), Kvkb1Context(orgId, accountId, 7L), rawKey)
        val relay = FakeRelayApi().apply {
            getHandler = {
                ConfidentialRelayResult.Success(
                    ConfidentialKeyBackupArchive(
                        metadata = ConfidentialKeyBackupMetadata(
                            backupEpoch = 7L,
                            kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                            iterations = 0L,
                            capsuleSha256 = Kvkb1.capsuleSha256(capsule),
                            sourceDeviceId = deviceId,
                            publishedAt = "2026-12-17T18:00:00Z",
                        ),
                        capsule = capsule,
                    )
                )
            }
        }
        val store1 = openStore()
        val fence1 = FakeFence()
        val coord1 = ConfidentialKeyBackupCoordinator(relay, store1, FakeEngine(), fence1, ConfidentialAuthorityToken(), { false }, enabledGate)
        val ok = coord1.restoreFromRelay(freshDeviceRestoreScope, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey)))
        assertTrue(ok is ConfidentialKeyBackupOutcome.Success)
        assertEquals(8L, coord1.currentNextBackupEpoch())
        assertEquals(1, fence1.calls.size)

        // 2. Authority invalidated DURING openRestoredIdentityInMemory -> 0 fence calls, 0 vault writes!
        val store2 = openStore()
        val fence2 = FakeFence()
        val authority2 = ConfidentialAuthorityToken()
        val engine2 = FakeEngine(onOpenInMemory = { authority2.invalidate() })
        val coord2 = ConfidentialKeyBackupCoordinator(relay, store2, engine2, fence2, authority2, { false }, enabledGate)
        val cancelled = coord2.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey)))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.Cancelled), cancelled)
        assertTrue(fence2.calls.isEmpty())
        assertNull(store2.loadSnapshot().device)

        // 3. Tombstone appears DURING openRestoredIdentityInMemory -> 0 fence calls, 0 vault writes!
        val store3 = openStore()
        val fence3 = FakeFence()
        var tombstone = false
        val engine3 = FakeEngine(onOpenInMemory = { tombstone = true })
        val coord3 = ConfidentialKeyBackupCoordinator(relay, store3, engine3, fence3, ConfidentialAuthorityToken(), { tombstone }, enabledGate)
        val tombstoned = coord3.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey)))
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent), tombstoned)
        assertTrue(fence3.calls.isEmpty())
        assertNull(store3.loadSnapshot().device)
    }

    @Test fun wrongPassphraseOrRecoveryKeyCausesZeroFenceCallsAndZeroVaultWrites() {
        val events = mutableListOf<String>()
        val store = openStore()
        val engine = FakeEngine(events)
        val fence = FakeFence(events)
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = FakeRelayApi(),
            vaultStore = store,
            engine = engine,
            fence = fence,
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        val goodKey = ByteArray(32) { 0x11 }
        val wrongKey = ByteArray(32) { 0x22 }
        val recoveryCapsule = Kvkb1.sealKvkb1WithRecoveryKey("secret".toByteArray(), Kvkb1Context(orgId, accountId, 1L), goodKey)
        val passCapsule = Kvkb1.sealKvkb1WithPassphrase("secret".toByteArray(), Kvkb1Context(orgId, accountId, 2L), "Correct passphrase 123")

        val wrongRecoverySecret = ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(wrongKey))
        val res1 = coordinator.restoreFromFile(freshDeviceRestoreScope, recoveryCapsule, wrongRecoverySecret)
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.AuthenticationFailed), res1)
        assertTrue(wrongRecoverySecret.isZeroized)

        val wrongPassSecret = ConfidentialBackupSecret.Passphrase("Wrong passphrase 999")
        val res2 = coordinator.restoreFromFile(freshDeviceRestoreScope, passCapsule, wrongPassSecret)
        assertEquals(ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.AuthenticationFailed), res2)
        assertTrue(wrongPassSecret.isZeroized)

        assertEquals(0, engine.openCalls)
        assertTrue(fence.calls.isEmpty())
        assertNull(store.loadSnapshot().device)
    }

    @Test fun kdfKindMismatchReturnsDedicatedErrorBeforeKeyDerivationAndFencing() {
        val store = openStore()
        val fence = FakeFence()
        val engine = FakeEngine()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = FakeRelayApi(),
            vaultStore = store,
            engine = engine,
            fence = fence,
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        val recoveryCapsule = Kvkb1.sealKvkb1WithRecoveryKey("payload".toByteArray(), Kvkb1Context(orgId, accountId, 1L), ByteArray(32) { 0x33 })
        val passCapsule = Kvkb1.sealKvkb1WithPassphrase("payload".toByteArray(), Kvkb1Context(orgId, accountId, 2L), "Passphrase for mismatch test")

        val passSecret = ConfidentialBackupSecret.Passphrase("Any passphrase 12345")
        val r1 = coordinator.restoreFromFile(freshDeviceRestoreScope, recoveryCapsule, passSecret)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(
                ConfidentialKeyBackupError.KdfKindMismatch(
                    expected = ConfidentialKeyBackupMode.PASSPHRASE,
                    actual = ConfidentialKeyBackupMode.RECOVERY_KEY,
                )
            ),
            r1,
        )
        assertTrue(passSecret.isZeroized)

        val recSecret = ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(ByteArray(32) { 0x44 }))
        val r2 = coordinator.restoreFromFile(freshDeviceRestoreScope, passCapsule, recSecret)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(
                ConfidentialKeyBackupError.KdfKindMismatch(
                    expected = ConfidentialKeyBackupMode.RECOVERY_KEY,
                    actual = ConfidentialKeyBackupMode.PASSPHRASE,
                )
            ),
            r2,
        )
        assertTrue(recSecret.isZeroized)
        assertEquals(0, engine.openCalls)
        assertTrue(fence.calls.isEmpty())
        assertNull(store.loadSnapshot().device)
    }

    @Test fun invalidRestoredIdentityOrFenceReceiptOrTombstoneOrNonEmptyVaultAbortsCleanly() {
        val rawKey = ByteArray(32) { 0x77 }
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey("payload".toByteArray(), Kvkb1Context(orgId, accountId, 1L), rawKey)

        // 1. Blank deviceId -> ScopeMismatch, 0 fence calls, 0 vault writes.
        val store1 = openStore()
        val fence1 = FakeFence()
        val engineBlank = FakeEngine(restoredIdentityFactory = { _, _ ->
            ConfidentialRestoredIdentity(orgId, accountId, "", membershipId, 1uL, 1uL, ConfidentialBytes("a".toByteArray()), ConfidentialBytes("b".toByteArray()))
        })
        val coord1 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store1, engineBlank, fence1, ConfidentialAuthorityToken(), { false }, enabledGate)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ScopeMismatch),
            coord1.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertTrue(fence1.calls.isEmpty())
        assertNull(store1.loadSnapshot().device)

        // 2. Fence returns blank membershipId -> FenceVerificationFailed, 0 vault writes, AND restored identity buffers zeroized!
        val store2 = openStore()
        var createdIdentity: ConfidentialRestoredIdentity? = null
        val engine2 = FakeEngine(restoredIdentityFactory = { _, _ ->
            ConfidentialRestoredIdentity(
                orgId, accountId, deviceId, membershipId, 42uL, 17uL,
                ConfidentialBytes("restored-cp".toByteArray()),
                ConfidentialBytes("restored-http".toByteArray()),
                ConfidentialBytes("KMVE1".toByteArray()),
            ).also { createdIdentity = it }
        })
        val fenceBad = FakeFence().apply {
            handler = { o, a, d, _ ->
                ConfidentialPriorIncarnationFenceReceipt(fenced = true, organisationId = o, accountId = a, deviceId = d, membershipId = "")
            }
        }
        val coord2 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store2, engine2, fenceBad, ConfidentialAuthorityToken(), { false }, enabledGate)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.FenceVerificationFailed),
            coord2.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertEquals(1, fenceBad.calls.size)
        assertNull(store2.loadSnapshot().device)
        assertTrue(createdIdentity!!.isZeroized)

        // 3. Stale owner tombstone present upfront -> StaleOwnerTombstonePresent, 0 fence calls, 0 vault writes.
        val store3 = openStore()
        val fence3 = FakeFence()
        val coord3 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store3, FakeEngine(), fence3, ConfidentialAuthorityToken(), { true }, enabledGate)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent),
            coord3.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertTrue(fence3.calls.isEmpty())
        assertNull(store3.loadSnapshot().device)

        // 4. Non-empty vault -> VaultNotEmpty preflight fails BEFORE fence with ZERO fence calls!
        val store4 = openStore()
        val auth4 = ConfidentialAuthorityToken()
        val fence4 = FakeFence()
        store4.compareAndSwapDevice(
            ConfidentialDeviceCasRequest(0uL, 1uL, 0uL, 1uL, ConfidentialBytes("orig".toByteArray()), ConfidentialBytes("orig-http".toByteArray())),
            auth4,
        )
        val coord4 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store4, FakeEngine(), fence4, auth4, { false }, enabledGate)
        assertTrue(coord4.hasLocalDevice())
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.VaultNotEmpty),
            coord4.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertTrue("Non-empty vault MUST NOT invoke prior-incarnation fence!", fence4.calls.isEmpty())
        assertEquals(1uL, store4.loadSnapshot().device!!.hostGen)

        // 5. Empty restored device checkpoint fails blob pre-validation BEFORE fence with ZERO fence calls!
        val store5 = openStore()
        val fence5 = FakeFence()
        val engineEmptyBlob = FakeEngine(restoredIdentityFactory = { _, _ ->
            ConfidentialRestoredIdentity(orgId, accountId, deviceId, membershipId, 1uL, 1uL, ByteArray(0), "http".toByteArray())
        })
        val coord5 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store5, engineEmptyBlob, fence5, ConfidentialAuthorityToken(), { false }, enabledGate)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.InvalidBackup),
            coord5.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertTrue(fence5.calls.isEmpty())
    }

    @Test fun restorePreservesCommittedDuringAbortDistinctlyAndSingleFlightsConcurrentRestores() {
        val rawKey = ByteArray(32) { 0x66 }
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey("payload".toByteArray(), Kvkb1Context(orgId, accountId, 1L), rawKey)

        // 1. CommittedDuringAbort is preserved distinctly (NOT collapsed into Cancelled).
        val auth1 = ConfidentialAuthorityToken()
        val store1 = AtomicConfidentialVaultStore(
            baseDir = base,
            vaultId = "vault-abort-${UUID.randomUUID()}",
            checkNotMainThread = {},
            writeObserver = { point ->
                if (point == ConfidentialVaultWritePoint.AfterManifestRename) auth1.invalidate()
            },
        )
        val coord1 = ConfidentialKeyBackupCoordinator(FakeRelayApi(), store1, FakeEngine(), FakeFence(), auth1, { false }, enabledGate)
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.CommittedDuringAbort),
            coord1.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )

        // 2. Concurrent restore across TWO distinct coordinators sharing the SAME vault directory is single-flighted!
        val enteredFence = CountDownLatch(1)
        val releaseFence = CountDownLatch(1)
        val blockingFence = FakeFence().apply {
            handler = { o, a, d, m ->
                enteredFence.countDown()
                releaseFence.await(5, TimeUnit.SECONDS)
                ConfidentialPriorIncarnationFenceReceipt(true, o, a, d, m)
            }
        }
        val sharedVaultName = "vault-shared-${UUID.randomUUID()}"
        val sharedStoreA = openStore(sharedVaultName)
        val sharedStoreB = openStore(sharedVaultName)
        val coord2A = ConfidentialKeyBackupCoordinator(FakeRelayApi(), sharedStoreA, FakeEngine(), blockingFence, ConfidentialAuthorityToken(), { false }, enabledGate)
        val coord2B = ConfidentialKeyBackupCoordinator(FakeRelayApi(), sharedStoreB, FakeEngine(), blockingFence, ConfidentialAuthorityToken(), { false }, enabledGate)
        val pool = Executors.newSingleThreadExecutor()
        val first = pool.submit<ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted>> {
            coord2A.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey)))
        }
        assertTrue(enteredFence.await(3, TimeUnit.SECONDS))
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RestoreAlreadyInProgress),
            coord2A.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.RestoreAlreadyInProgress),
            coord2B.restoreFromFile(freshDeviceRestoreScope, capsule, ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))),
        )
        releaseFence.countDown()
        assertTrue(first.get(5, TimeUnit.SECONDS) is ConfidentialKeyBackupOutcome.Success)
        pool.shutdownNow()
        assertEquals(1, blockingFence.calls.size)
    }

    @Test fun coordinatorOpensOfficialWebPassphraseVectorFromKvkb1WebV1TsvByteCompatibly() {
        val repoRoot = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { it.parentFile }
            .first { File(it, "apps/android/domain/src/test/resources/kvkb1-web-v1.tsv").isFile }
        val passRow = File(repoRoot, "apps/android/domain/src/test/resources/kvkb1-web-v1.tsv")
            .readLines()
            .first { it.startsWith("passphrase\t") }
            .split('\t')
        fun decodeHex(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val passphrase = decodeHex(passRow[4]).toString(Charsets.UTF_8)
        val expectedPlaintext = decodeHex(passRow[5])
        val webCapsule = Base64.getDecoder().decode(passRow[6])

        var openedPlaintext: ByteArray? = null
        val engine = FakeEngine(restoredIdentityFactory = { plaintext, _ ->
            openedPlaintext = plaintext.copyOf()
            ConfidentialRestoredIdentity(
                orgId, accountId, deviceId, membershipId, 3uL, 2uL,
                "cp".toByteArray(), "http".toByteArray(),
            )
        })
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = FakeRelayApi(),
            vaultStore = openStore(),
            engine = engine,
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        val outcome = coordinator.restoreFromFile(
            freshDeviceRestoreScope,
            webCapsule,
            ConfidentialBackupSecret.Passphrase(passphrase),
        )
        assertTrue(outcome is ConfidentialKeyBackupOutcome.Success)
        assertArrayEquals(expectedPlaintext, openedPlaintext)
    }

    @Test fun publishPreservesResealBoxAcross503ThenAutoResealsOnceOn409AndVerifiesReceipt() {
        val relay = FakeRelayApi()
        val engine = FakeEngine()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = engine,
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.NoPendingBackup),
            coordinator.publishPendingBackup(),
        )

        val prepared = (coordinator.prepareRecoveryKeyBackup(publishScope) as ConfidentialKeyBackupOutcome.Success).value
        assertEquals("ConfidentialPreparedBackup([REDACTED])", prepared.toString())
        assertEquals(1L, prepared.backupEpoch)
        assertTrue(coordinator.hasResealSecret())

        // Attempt 1: 503 ServiceUnavailable -> preserves resealBox and pendingBackup.
        relay.publishHandler = { _, _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(503)) }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ServiceUnavailable),
            coordinator.publishPendingBackup(),
        )
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // Attempt 2: manual retry keeps same Idempotency-Key, hits 409 nextBackupEpoch=5 -> bounded auto-reseal at epoch 5 with NEW Idempotency-Key -> succeeds!
        var callIndex = 0
        relay.publishHandler = { _, _, _ ->
            callIndex++
            if (callIndex == 1) {
                ConfidentialRelayResult.Failure(
                    ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = 5L))
                )
            } else {
                val resealedSha = Kvkb1.capsuleSha256(engine.lastSignedCapsule!!)
                ConfidentialRelayResult.Success(
                    ConfidentialKeyBackupMetadata(
                        backupEpoch = 5L,
                        kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                        iterations = 0L,
                        capsuleSha256 = resealedSha,
                        sourceDeviceId = deviceId,
                        publishedAt = "2026-12-17T18:00:00Z",
                    )
                )
            }
        }

        val published = coordinator.publishPendingBackup()
        assertTrue(published is ConfidentialKeyBackupOutcome.Success)
        assertEquals(5L, (published as ConfidentialKeyBackupOutcome.Success).value.backupEpoch)
        assertEquals(6L, coordinator.currentNextBackupEpoch())
        assertFalse(coordinator.hasPendingBackup())
        assertFalse(coordinator.hasResealSecret())

        assertEquals(3, relay.publishCalls.size)
        assertEquals(prepared.idempotencyKey, relay.publishCalls[0].third)
        assertEquals(prepared.idempotencyKey, relay.publishCalls[1].third)
        assertNotEquals(prepared.idempotencyKey, relay.publishCalls[2].third)
    }

    @Test fun publishReceiptMismatchFailsClosedWithoutAdvancingEpochAnd401MapsSignedOut() {
        val relay = FakeRelayApi()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = FakeEngine(),
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )
        val prepared = (coordinator.prepareRecoveryKeyBackup(publishScope) as ConfidentialKeyBackupOutcome.Success).value

        relay.publishHandler = { _, _, _ ->
            ConfidentialRelayResult.Success(
                ConfidentialKeyBackupMetadata(
                    backupEpoch = prepared.backupEpoch,
                    kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                    iterations = 0L,
                    capsuleSha256 = "0".repeat(64),
                    sourceDeviceId = deviceId,
                    publishedAt = "2026-12-17T18:00:00Z",
                )
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ProtocolViolation),
            coordinator.publishPendingBackup(),
        )
        assertEquals(1L, coordinator.currentNextBackupEpoch())
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // HTTP 401 -> SignedOut AND wipes pendingBackup + resealBox.
        relay.publishHandler = { _, _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(401)) }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.SignedOut),
            coordinator.publishPendingBackup(),
        )
        assertFalse(coordinator.hasPendingBackup())
        assertFalse(coordinator.hasResealSecret())

        // HTTP 403 -> Forbidden AND wipes pendingBackup + resealBox.
        coordinator.prepareRecoveryKeyBackup(publishScope)
        relay.publishHandler = { _, _, _ -> ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(403)) }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.Forbidden),
            coordinator.publishPendingBackup(),
        )
        assertFalse(coordinator.hasPendingBackup())
        assertFalse(coordinator.hasResealSecret())

        // 409 with malformed/oversized X-Kodera-Next-Backup-Epoch (as parsed by ConfidentialRelayClient) -> ProtocolViolation, preserves pending state!
        coordinator.prepareRecoveryKeyBackup(publishScope)
        relay.publishHandler = { _, _, _ ->
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(
                    ConfidentialProblem(
                        type = ConfidentialProblemTypes.CONFLICT,
                        status = 409,
                        nextBackupEpoch = null,
                        nextBackupEpochMalformed = true,
                    )
                )
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ProtocolViolation),
            coordinator.publishPendingBackup(),
        )
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // deleteBackup returning 401/403 wipes pendingBackup + resealBox!
        for (status in listOf(401, 403)) {
            coordinator.prepareRecoveryKeyBackup(publishScope)
            assertTrue(coordinator.hasPendingBackup())
            assertTrue(coordinator.hasResealSecret())
            relay.discardHandler = { ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(status)) }
            val expected = if (status == 401) ConfidentialKeyBackupError.SignedOut else ConfidentialKeyBackupError.Forbidden
            assertEquals(ConfidentialKeyBackupOutcome.Failure(expected), coordinator.deleteBackup(publishScope))
            assertFalse(coordinator.hasPendingBackup())
            assertFalse(coordinator.hasResealSecret())
        }

        // 409 nextBackupEpoch > MAX_EPOCH -> ProtocolViolation, preserves pendingBackup + resealBox!
        coordinator.prepareRecoveryKeyBackup(publishScope)
        relay.publishHandler = { _, _, _ ->
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(
                    ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = Kvkb1.MAX_EPOCH + 1L)
                )
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ProtocolViolation),
            coordinator.publishPendingBackup(),
        )
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // 409 IDEMPOTENCY_CONFLICT with malformed/oversized nextBackupEpoch header -> ProtocolViolation (before early return)!
        relay.publishHandler = { _, _, _ ->
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(
                    ConfidentialProblem(
                        ConfidentialProblemTypes.IDEMPOTENCY_CONFLICT,
                        409,
                        nextBackupEpoch = null,
                        nextBackupEpochMalformed = true,
                    )
                )
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ProtocolViolation),
            coordinator.publishPendingBackup(),
        )
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // 409 nextBackupEpoch in (UInt32.max, MAX_EPOCH] -> terminal EpochOverflow, clears pendingBackup + resealBox & marks exhausted!
        relay.publishHandler = { _, _, _ ->
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(
                    ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = Kvkb1.MAX_MOBILE_SEAL_EPOCH + 1L)
                )
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.EpochOverflow),
            coordinator.publishPendingBackup(),
        )
        assertFalse(coordinator.hasPendingBackup())
        assertFalse(coordinator.hasResealSecret())
        assertTrue(coordinator.isRemoteEpochExhausted())
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.EpochOverflow),
            coordinator.prepareRecoveryKeyBackup(publishScope),
        )
    }

    @Test fun autoResealRechecksAuthorityAndTombstoneBeforeSecondPost() {
        val relay = FakeRelayApi()
        val authority = ConfidentialAuthorityToken()
        var tombstone = false
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = FakeEngine(),
            fence = FakeFence(),
            authority = authority,
            staleOwnerTombstonePresent = { tombstone },
            featureGate = enabledGate,
        )

        // Authority invalidated during first 409 -> stops before second POST.
        coordinator.prepareRecoveryKeyBackup(publishScope)
        relay.publishHandler = { _, _, _ ->
            authority.invalidate()
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = 3L))
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.Cancelled),
            coordinator.publishPendingBackup(),
        )
        assertEquals(1, relay.publishCalls.size)

        // Tombstone appears during first 409 -> stops before second POST.
        val relay2 = FakeRelayApi()
        val coord2 = ConfidentialKeyBackupCoordinator(
            relayApi = relay2,
            vaultStore = openStore(),
            engine = FakeEngine(),
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { tombstone },
            featureGate = enabledGate,
        )
        coord2.prepareRecoveryKeyBackup(publishScope)
        relay2.publishHandler = { _, _, _ ->
            tombstone = true
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = 3L))
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent),
            coord2.publishPendingBackup(),
        )
        assertEquals(1, relay2.publishCalls.size)
    }

    @Test fun fetchStatusConsumes404NextEpochHintAndDetectsRemoteEpochExhaustion() {
        val relay = FakeRelayApi()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = FakeEngine(),
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        // 404 with X-Kodera-Next-Backup-Epoch hint advances local nextBackupEpoch even when Absent.
        relay.getHandler = {
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.NOT_FOUND, 404, nextBackupEpoch = 9L))
            )
        }
        assertEquals(
            ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupStatus.Absent),
            coordinator.fetchStatus(publishScope),
        )
        assertEquals(9L, coordinator.currentNextBackupEpoch())

        // Remote backup at MAX_EPOCH (2^53 - 1) marks remoteEpochExhausted -> prepare fails with EpochOverflow.
        val rawKey = ByteArray(32) { 0x12 }
        val maxCapsule = sealWebRecoveryCapsule("payload".toByteArray(), Kvkb1.MAX_EPOCH, rawKey)
        relay.getHandler = {
            ConfidentialRelayResult.Success(
                ConfidentialKeyBackupArchive(
                    metadata = ConfidentialKeyBackupMetadata(
                        backupEpoch = Kvkb1.MAX_EPOCH,
                        kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                        iterations = 0L,
                        capsuleSha256 = Kvkb1.capsuleSha256(maxCapsule),
                        sourceDeviceId = deviceId,
                        publishedAt = "2026-12-17T18:00:00Z",
                    ),
                    capsule = maxCapsule,
                )
            )
        }
        assertTrue(coordinator.fetchStatus(publishScope) is ConfidentialKeyBackupOutcome.Success)
        assertTrue(coordinator.isRemoteEpochExhausted())
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.EpochOverflow),
            coordinator.prepareRecoveryKeyBackup(publishScope),
        )
    }

    @Test fun publishBoundedAutoResealStopsAfterOneRetryAndGuardsConcurrentReplaceRace() {
        val relay = FakeRelayApi()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = FakeEngine(),
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )

        coordinator.prepareRecoveryKeyBackup(publishScope)
        var epochHint = 2L
        relay.publishHandler = { _, _, _ ->
            val hint = epochHint++
            ConfidentialRelayResult.Failure(
                ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = hint))
            )
        }
        val conflict = coordinator.publishPendingBackup()
        assertTrue(conflict is ConfidentialKeyBackupOutcome.Failure && conflict.error is ConfidentialKeyBackupError.Conflict)
        assertEquals(2, relay.publishCalls.size)

        // Concurrent replace race: replace pendingBackup while publishPendingBackup is in-flight.
        val firstPrepared = (coordinator.prepareRecoveryKeyBackup(publishScope) as ConfidentialKeyBackupOutcome.Success).value
        val inFlightLatch = CountDownLatch(1)
        val resumeLatch = CountDownLatch(1)
        relay.publishHandler = { _, _, _ ->
            inFlightLatch.countDown()
            resumeLatch.await(5, TimeUnit.SECONDS)
            ConfidentialRelayResult.Success(
                ConfidentialKeyBackupMetadata(
                    backupEpoch = firstPrepared.backupEpoch,
                    kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                    iterations = 0L,
                    capsuleSha256 = firstPrepared.capsuleSha256,
                    sourceDeviceId = deviceId,
                    publishedAt = "2026-12-17T18:00:00Z",
                )
            )
        }

        val executor = Executors.newSingleThreadExecutor()
        val publishFuture = executor.submit<ConfidentialKeyBackupOutcome<ConfidentialKeyBackupMetadata>> {
            coordinator.publishPendingBackup()
        }
        assertTrue(inFlightLatch.await(3, TimeUnit.SECONDS))

        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.PublishAlreadyInProgress),
            coordinator.publishPendingBackup(),
        )

        val secondPrepared = (coordinator.prepareRecoveryKeyBackup(publishScope) as ConfidentialKeyBackupOutcome.Success).value
        assertNotEquals(firstPrepared.idempotencyKey, secondPrepared.idempotencyKey)

        resumeLatch.countDown()
        val firstOutcome = publishFuture.get(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        assertTrue(firstOutcome is ConfidentialKeyBackupOutcome.Success)

        // New pending backup and its bound resealBox MUST remain intact!
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())

        // Passing stale expectedIdempotencyKey refuses with NoPendingBackup and makes ZERO relay calls.
        val callsBeforeStale = relay.publishCalls.size
        assertEquals(
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.NoPendingBackup),
            coordinator.publishPendingBackup(expectedIdempotencyKey = firstPrepared.idempotencyKey),
        )
        assertEquals(callsBeforeStale, relay.publishCalls.size)
        assertTrue(coordinator.hasPendingBackup())
        assertTrue(coordinator.hasResealSecret())
    }

    @Test fun modelSyncsRotatedIdempotencyKeyAndExportBytesWhen409AutoResealHits503ThenManualRetrySucceeds() {
        val relay = FakeRelayApi()
        val engine = FakeEngine()
        val coordinator = ConfidentialKeyBackupCoordinator(
            relayApi = relay,
            vaultStore = openStore(),
            engine = engine,
            fence = FakeFence(),
            authority = ConfidentialAuthorityToken(),
            staleOwnerTombstonePresent = { false },
            featureGate = enabledGate,
        )
        val direct = Executor { it.run() }
        val model = KeyBackupModel(coordinator, publishScope, direct, direct)

        model.prepareRecoveryKeyBackup()
        val originalIdemKey = model.pendingIdempotencyKey!!
        val originalExport = model.pendingExportData!!
        assertEquals(1L, model.pendingBackupEpoch)

        // First publish: call 1 hits 409 (nextBackupEpoch=4) -> auto-reseals to epoch 4 -> call 2 hits 503!
        var step = 0
        relay.publishHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> ConfidentialRelayResult.Failure(
                    ConfidentialRelayError.Problem(ConfidentialProblem(ConfidentialProblemTypes.CONFLICT, 409, nextBackupEpoch = 4L))
                )
                2 -> ConfidentialRelayResult.Failure(ConfidentialRelayError.HttpStatus(503))
                else -> {
                    val rotatedSha = Kvkb1.capsuleSha256(engine.lastSignedCapsule!!)
                    ConfidentialRelayResult.Success(
                        ConfidentialKeyBackupMetadata(
                            backupEpoch = 4L,
                            kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                            iterations = 0L,
                            capsuleSha256 = rotatedSha,
                            sourceDeviceId = deviceId,
                            publishedAt = "2026-12-17T18:00:00Z",
                        )
                    )
                }
            }
        }

        model.publishPendingBackup()
        assertEquals(KeyBackupUiError.Unavailable, model.error)
        assertTrue(model.hasPendingBackup)
        assertEquals(4L, model.pendingBackupEpoch)
        val rotatedIdemKey = model.pendingIdempotencyKey!!
        val rotatedExport = model.pendingExportData!!
        assertNotEquals(originalIdemKey, rotatedIdemKey)
        assertFalse(originalExport.contentEquals(rotatedExport))

        // Manual retry now uses rotatedIdemKey (matching coordinator's rotated pendingBackup + resealBox) and succeeds!
        model.publishPendingBackup()
        assertNull(model.error)
        assertEquals(KeyBackupUiNotice.Published, model.notice)
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertNull(model.pendingIdempotencyKey)
        assertEquals(3, relay.publishCalls.size)
        assertEquals(originalIdemKey, relay.publishCalls[0].third)
        assertEquals(rotatedIdemKey, relay.publishCalls[1].third)
        assertEquals(rotatedIdemKey, relay.publishCalls[2].third)
    }
}
