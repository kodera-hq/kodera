package io.kodera.android.confidential.vault

import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.StrongBoxUnavailableException
import io.kodera.android.auth.SessionStorage
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_DEVICE_CHECKPOINT_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_DEVICE_HTTP_RECORD_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KDR1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KMVE1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KRH1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KRI1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_PENDING_SENDS_COUNT
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_PENDING_SEND_ITEM_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_ROOM_MARKS_BYTES
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialVaultTests {
    @get:Rule val temporary = TemporaryFolder()
    private val base get() = temporary.root.canonicalFile
    private val scope = ConfidentialRoomScope("owner", "org", "member", "24".repeat(32), "device", "room")
    private fun bytes(text: String) = ConfidentialBytes(text.toByteArray(Charsets.UTF_8))
    private fun checkpoint(initial: Boolean, tag: String = "one") =
        ConfidentialBytes("KRH1".toByteArray() + ByteArray(8) + (if (initial) "KRI1" else "KDR1").toByteArray() + tag.toByteArray())
    private fun store(observer: (ConfidentialVaultWritePoint) -> Unit = {}) =
        AtomicConfidentialVaultStore(base, "vault", {}, observer)
    private fun device(host: ULong = 0u, native: ULong = 0u, nextNative: ULong = native + 1u) =
        ConfidentialDeviceCasRequest(host, host + 1u, native, nextNative, bytes("sealed-device-$nextNative"),
            bytes("bound-http-$host"), bytes("KMVE1-envelope"))
    private fun room(generation: ULong = 1u, tag: String = "one", pin: ConfidentialHistoryPin? = null) =
        ConfidentialRoomCasRequest(scope, generation - 1u, generation, generation - 1u, generation,
            4u, generation, checkpoint(generation == 1uL, tag), bytes("marks-$generation"),
            ConfidentialList(listOf(ConfidentialPendingSend("send", bytes("cipher-$generation")))), pin)
    private fun initial(store: AtomicConfidentialVaultStore, authority: ConfidentialAuthorityToken = ConfidentialAuthorityToken()): ConfidentialCasAck =
        (store.compareAndSwapInitialRoom(ConfidentialInitialRoomCasRequest(scope, device(), room(),
            ConfidentialWelcomeBinding(4u, 1u, "welcome", "32".repeat(32))), authority) as ConfidentialCasOutcome.Committed).acknowledgement
    private fun pin(req: ConfidentialRoomCasRequest, tag: String = "history") = ConfidentialHistoryPin(scope,
        req.expectedRoomGen, req.roomGen, req.checkpoint.digest(), req.cursor,
        ConfidentialList(listOf(ConfidentialHistoryReceipt(req.cursor, "mls:${req.cursor}:${"56".repeat(32)}", "56".repeat(32)))), bytes("KRY1-$tag"))
    private fun expect(error: ConfidentialVaultError, block: () -> Unit) {
        try { block(); fail("Expected $error") } catch (e: ConfidentialVaultException) { assertEquals(error, e.error) }
    }
    private class Backend : ConfidentialKeystoreBackend {
        val keys = LinkedHashMap<String, SecretKey>()
        val attempts = ArrayList<Boolean>()
        val deleted = ArrayList<String>()
        var strongBoxUnavailable = false
        var wrappedStrongBoxUnavailable = false
        var lookupFailure: GeneralSecurityException? = null
        var deletionFailure = false
        override fun create(alias: String, strongBox: Boolean): SecretKey {
            attempts.add(strongBox)
            if (strongBox && wrappedStrongBoxUnavailable) throw java.security.ProviderException(StrongBoxUnavailableException())
            if (strongBox && strongBoxUnavailable) throw StrongBoxUnavailableException()
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it }
        }
        override fun existing(alias: String): SecretKey? { lookupFailure?.let { throw it }; return keys[alias] }
        override fun aliases(): List<String> = keys.keys.toList()
        override fun delete(alias: String) {
            deleted.add(alias)
            if (deletionFailure) throw GeneralSecurityException()
            keys.remove(alias)
        }
    }
    private class Wraps(directory: File) : ConfidentialWrapStore {
        val files = FileConfidentialWrapStore(directory)
        var crashAfterPromotion = false
        var crashBeforeWrite: String? = null
        var failBeforeWrite: String? = null
        var failAfterWrap = false
        override fun read(name: String) = files.read(name)
        override fun names() = files.names()
        override fun delete(name: String) = files.delete(name)
        override fun write(name: String, bytes: ByteArray) {
            if (name == crashBeforeWrite) throw SimulatedCrash()
            if (name == failBeforeWrite) throw IOException()
            files.write(name, bytes)
            if (name.endsWith(".wrap") && failAfterWrap) throw IOException()
            if (name == "active" && crashAfterPromotion) { crashAfterPromotion = false; throw IOException() }
        }
    }
    private fun custody(store: AtomicConfidentialVaultStore, backend: Backend, wraps: ConfidentialWrapStore =
        FileConfidentialWrapStore(File(store.vaultDir, ".custody"))) =
        ConfidentialHostSecretCustody(store.vaultDir, "vault", backend, wraps, { true }, {})

    @Test fun pbkdf2MatchesAllWebUtf8Vectors() {
        val vectors = listOf(
            "plain ASCII" to "60bb1437f1bbbdcf874d04728ee2fa10b5ab7877be9f58885a8515bd390b3e93",
            "café 東京" to "1199d51929a6a74105bde50c6e0a383c27a4fcd6c7a9744ba1ea049af544e9d0",
            "correct 🔐 horse" to "5f1581152c91168680cebf32ef36aae725c116e59c9b24a9683fb522d2ac0503",
        )
        for ((passphrase, expectedDerivedHex) in vectors) {
            ConfidentialPbkdf2.derive(passphrase, ByteArray(16) { 0x33 }, 600_000).use { derived ->
                assertEquals(expectedDerivedHex, derived.copyBytes().joinToString("") { "%02x".format(it.toInt() and 255) })
            }
        }
    }
    @Test fun pbkdf2RejectsBoundsAndMalformedUnicode() {
        for (iterations in listOf(599_999, 2_000_001)) expect(ConfidentialVaultError.InvalidInput) {
            ConfidentialPbkdf2.derive("pass", ByteArray(16), iterations)
        }
        for (size in listOf(0, 15, 65)) expect(ConfidentialVaultError.InvalidInput) {
            ConfidentialPbkdf2.derive("pass", ByteArray(size), 600_000)
        }
        expect(ConfidentialVaultError.InvalidInput) { ConfidentialPbkdf2.derive("", ByteArray(16), 600_000) }
        expect(ConfidentialVaultError.InvalidInput) { ConfidentialPbkdf2.derive("x", ByteArray(16), 600_000, 64) }
        expect(ConfidentialVaultError.Capacity) { ConfidentialPbkdf2.derive("a".repeat(4097), ByteArray(16), 600_000) }
        expect(ConfidentialVaultError.Capacity) { ConfidentialPbkdf2.derive("東".repeat(1400), ByteArray(16), 600_000) }
        expect(ConfidentialVaultError.InvalidInput) { ConfidentialPbkdf2.derive("\uD800", ByteArray(16), 600_000) }
    }
    @Test fun secretIsRedactedDefensivelyCopiedAndErased() {
        val original = ByteArray(32) { 7 }
        val secret = ConfidentialSecretBytes(original)
        original.fill(1)
        assertEquals("[REDACTED]", secret.toString())
        val copy = secret.copyBytes(); copy.fill(2)
        assertEquals(7.toByte(), secret.copyBytes()[0])
        val field = secret.javaClass.getDeclaredField("bytes").apply { isAccessible = true }
        val owned = field.get(secret) as ByteArray
        secret.close(); secret.close()
        assertTrue(owned.all { it == 0.toByte() })
        try { secret.copyBytes(); fail() } catch (_: IllegalStateException) { /* closed */ }
    }
    @Test fun namespacesAndPathsAreIsolatedFromEverySessionStore() {
        val prefix = ConfidentialVaultNamespace.KEY_ALIAS_PREFIX
        val aliases = SessionStorage::class.java.declaredFields.filter { it.name.contains("KEY_ALIAS") }.map {
            it.isAccessible = true; it.get(null) as String
        } + "io.kodera.session."
        assertTrue(aliases.size >= 5)
        for (alias in aliases) assertFalse(alias.startsWith(prefix) || prefix.startsWith(alias))
        for (path in SessionStorage.BACKUP_EXCLUDED_STORES) {
            assertFalse(path.startsWith(ConfidentialVaultNamespace.DIRECTORY_NAME))
            assertFalse(ConfidentialVaultNamespace.DIRECTORY_NAME.startsWith(path))
        }
        assertEquals(File(base, "kodera-e2ee-vault/vault"), store().vaultDir)
        for (id in listOf("", "../escape", ".", "café", "a/b", "a".repeat(129)))
            expect(ConfidentialVaultError.InvalidInput) { AtomicConfidentialVaultStore(base, id, {}) }
        ConfidentialVaultNamespace.validateId("a".repeat(128))
    }
    @Test fun custodyFallsBackAndReopensTheSameRandomSecret() {
        val store = store(); val backend = Backend().apply { strongBoxUnavailable = true }
        val custody = custody(store, backend)
        val first = custody.loadOrCreateHostSecret().use { it.copyBytes() }
        assertEquals(listOf(true, false), backend.attempts)
        assertTrue(backend.keys.keys.single().startsWith("io.kodera.e2ee.vault.vault."))
        custody(store(), backend).loadOrCreateHostSecret().use { assertArrayEquals(first, it.copyBytes()) }
    }
    @Test fun custodyDistinguishesPermanentLossFromTransientUnavailability() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close()
        store.compareAndSwapDevice(device(), ConfidentialAuthorityToken())
        backend.lookupFailure = KeyPermanentlyInvalidatedException()
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        backend.lookupFailure = java.security.InvalidKeyException().apply { initCause(KeyPermanentlyInvalidatedException()) }
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        backend.lookupFailure = GeneralSecurityException()
        expect(ConfidentialVaultError.HostCipherUnavailable) { custody.loadOrCreateHostSecret() }
        backend.lookupFailure = null; backend.keys.clear()
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        assertEquals(1, backend.attempts.size)
    }
    @Test fun missingOrCorruptWrapNeverReplacesPersistedBlobs() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close()
        store.compareAndSwapDevice(device(), ConfidentialAuthorityToken())
        val wrap = File(store.vaultDir, ".custody").listFiles()!!.first { it.name.endsWith(".wrap") }
        wrap.writeBytes(ByteArray(60))
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        // Even a syntactically valid descriptor cannot make an unauthentic wrap decryptable.
        val active = File(store.vaultDir, ".custody/active")
        active.writeText(JSONObject(active.readText()).put("digest", sha256(wrap.readBytes())).toString())
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        active.delete()
        expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
        assertEquals(1, backend.attempts.size)
    }
    @Test fun rotationIsSingleFlightAndRollbackKeepsPreviousSecret() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        val original = custody.loadOrCreateHostSecret().use { it.copyBytes() }
        custody.stageRotatedHostSecret().use { stage ->
            expect(ConfidentialVaultError.HostStorageConflict) { custody.stageRotatedHostSecret() }
            expect(ConfidentialVaultError.HostStorageConflict) { custody.commitRotatedHostSecret(stage.stageId) { false } }
            expect(ConfidentialVaultError.HostStorageConflict) { custody.rollbackStagedHostSecret("wrong-stage") }
            custody.rollbackStagedHostSecret(stage.stageId)
        }
        custody.loadOrCreateHostSecret().use { assertArrayEquals(original, it.copyBytes()) }
        assertEquals(1, backend.keys.size)
        assertFalse(File(store.vaultDir, ".custody/rotation-state").exists())
    }
    @Test fun promotionCrashReplaysIdempotentlyAndCannotRollback() {
        val store = store(); val backend = Backend(); val wraps = Wraps(File(store.vaultDir, ".custody"))
        val custody = custody(store, backend, wraps)
        custody.loadOrCreateHostSecret().close()
        custody.stageRotatedHostSecret().use { stage ->
            val expected = stage.secret.copyBytes()
            wraps.crashAfterPromotion = true
            expect(ConfidentialVaultError.HostStorageUnavailable) { custody.commitRotatedHostSecret(stage.stageId) { true } }
            val reopened = custody(store(), backend, wraps)
            expect(ConfidentialVaultError.HostStorageConflict) { reopened.rollbackStagedHostSecret(stage.stageId) }
            reopened.commitRotatedHostSecret(stage.stageId) { true }
            reopened.loadOrCreateHostSecret().use { assertArrayEquals(expected, it.copyBytes()) }
            assertEquals(1, backend.keys.size)
            assertEquals(setOf("active", backend.keys.keys.single().substringAfterLast('.') + ".wrap"), wraps.names().toSet())
        }
    }
    @Test fun rotationRetirementFailureLeavesReplayableJournal() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close()
        custody.stageRotatedHostSecret().use { stage ->
            backend.deletionFailure = true
            expect(ConfidentialVaultError.HostCipherUnavailable) { custody.commitRotatedHostSecret(stage.stageId) { true } }
            expect(ConfidentialVaultError.HostStorageConflict) { custody.rollbackStagedHostSecret(stage.stageId) }
            backend.deletionFailure = false
            custody.commitRotatedHostSecret(stage.stageId) { true }
            assertEquals(1, backend.keys.size)
        }
    }
    @Test fun atomicDeviceAndInitialRoomCasKeepDistinctGenerationSpaces() {
        val store = store(); val authority = ConfidentialAuthorityToken()
        store.compareAndSwapDevice(device(nextNative = 0u), authority)
        store.compareAndSwapDevice(device(1u, 0u), authority)
        val initial = ConfidentialInitialRoomCasRequest(scope, device(2u, 1u, 2u), room())
        val ack = (store.compareAndSwapInitialRoom(initial, authority) as ConfidentialCasOutcome.Committed).acknowledgement
        assertEquals(3uL, ack.device!!.hostGen); assertEquals(2uL, ack.device.nativeGen)
        val snapshot = store().loadSnapshot()
        assertEquals(3uL, snapshot.device!!.hostGen); assertEquals(2uL, snapshot.device.nativeGen)
        assertEquals(1uL, snapshot.rooms.single().generation)
        assertEquals(initial.room.checkpoint, snapshot.rooms.single().checkpoint)
        assertEquals(ack.checkpointSha256, snapshot.rooms.single().checkpoint.digest())
        expect(ConfidentialVaultError.HostStorageConflict) { store.compareAndSwapInitialRoom(initial, authority) }
        expect(ConfidentialVaultError.HostStorageConflict) { store.compareAndSwapDevice(device(), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapDevice(device().copy(newNativeGen = 2u), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapDevice(device().copy(newHostGen = 2u), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapDevice(device().copy(expectedHostGen = ULong.MAX_VALUE, newHostGen = 0u), authority) }
    }
    @Test fun roomCasBindsMarksEpochCursorAndOutboxDigests() {
        val store = store(); val initialAck = initial(store); val authority = ConfidentialAuthorityToken()
        assertEquals("32".repeat(32), store.loadSnapshot().rooms.single().welcome!!.digest)
        val req = room(2u)
        val ack = (store.compareAndSwapRoom(req, authority) as ConfidentialCasOutcome.Committed).acknowledgement
        assertEquals(2uL, ack.roomGeneration); assertEquals(req.marks.digest(), ack.marksSha256)
        assertEquals(req.pendingSends.single().ciphertext.digest(), ack.pendingSends.single().digest)
        assertNotEquals(initialAck.checkpointSha256, ack.checkpointSha256)
        assertEquals(req.checkpoint, store().loadSnapshot().rooms.single().checkpoint)
        expect(ConfidentialVaultError.HostStorageConflict) { store.compareAndSwapRoom(req, authority) }
        expect(ConfidentialVaultError.HostStorageConflict) { store.compareAndSwapRoom(room(3u).copy(expectedMarksGen = 0u, marksGen = 1u), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(room(3u).copy(epoch = 1u), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(room(3u).copy(cursor = 0u), authority) }
    }
    @Test fun twoInstancesSerializeAndOnlyOneExpectedGenerationWins() {
        val first = store(); val second = store()
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val jobs = listOf(first, second).map { vault -> executor.submit<Boolean> {
                start.await()
                try { vault.compareAndSwapDevice(device(), ConfidentialAuthorityToken()); true }
                catch (e: ConfidentialVaultException) { assertEquals(ConfidentialVaultError.HostStorageConflict, e.error); false }
            } }
            start.countDown()
            assertEquals(1, jobs.count { it.get(20, TimeUnit.SECONDS) })
            assertEquals(1uL, store().loadSnapshot().device!!.hostGen)
        } finally { executor.shutdownNow() }
    }
    @Test fun authorityCanInvalidateWithoutWaitingForTheStorageLock() {
        val authority = ConfidentialAuthorityToken(); val atCommit = CountDownLatch(1); val invalidated = CountDownLatch(1)
        val store = store { point -> if (point == ConfidentialVaultWritePoint.BeforeManifestRename) {
            atCommit.countDown(); assertTrue(invalidated.await(10, TimeUnit.SECONDS))
        } }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val work = executor.submit { expect(ConfidentialVaultError.Cancelled) { store.compareAndSwapDevice(device(), authority) } }
            assertTrue(atCommit.await(10, TimeUnit.SECONDS)); authority.invalidate(); invalidated.countDown()
            work.get(20, TimeUnit.SECONDS)
            assertNull(store().loadSnapshot().device)
        } finally { invalidated.countDown(); executor.shutdownNow() }
    }
    @Test fun cancellationBeforeEveryCommitBoundaryHasZeroMutation() {
        for (point in listOf(ConfidentialVaultWritePoint.BlobsDurable, ConfidentialVaultWritePoint.BeforeManifestRename)) {
            val authority = ConfidentialAuthorityToken()
            val store = store { if (it == point) authority.invalidate() }
            val before = File(store.vaultDir, "manifest.json").readBytes()
            expect(ConfidentialVaultError.Cancelled) { store.compareAndSwapDevice(device(), authority) }
            assertArrayEquals(before, File(store.vaultDir, "manifest.json").readBytes())
            assertEquals(listOf("manifest.json"), store.vaultDir.list()!!.toList())
        }
        val authority = ConfidentialAuthorityToken().apply { invalidate() }
        expect(ConfidentialVaultError.Cancelled) { store().compareAndSwapDevice(device(), authority) }
    }
    @Test fun cancellationAfterRenameReportsCommittedDuringAbortAndSurvivesRestart() {
        val authority = ConfidentialAuthorityToken()
        val store = store { if (it == ConfidentialVaultWritePoint.AfterManifestRename) authority.invalidate() }
        expect(ConfidentialVaultError.CommittedDuringAbort) { store.compareAndSwapDevice(device(), authority) }
        assertEquals(1uL, store().loadSnapshot().device!!.hostGen)
    }
    @Test fun initialRoomCancellationCommitsBothRecordsOrNeither() {
        var point: ConfidentialVaultWritePoint? = ConfidentialVaultWritePoint.BeforeManifestRename
        var authority = ConfidentialAuthorityToken()
        val store = store { if (it == point) authority.invalidate() }
        val req = ConfidentialInitialRoomCasRequest(scope, device(), room())
        expect(ConfidentialVaultError.Cancelled) { store.compareAndSwapInitialRoom(req, authority) }
        assertNull(store().loadSnapshot().device); assertTrue(store.loadSnapshot().rooms.isEmpty())
        assertEquals(listOf("manifest.json"), store.vaultDir.list()!!.toList())
        authority = ConfidentialAuthorityToken(); point = ConfidentialVaultWritePoint.AfterManifestRename
        expect(ConfidentialVaultError.CommittedDuringAbort) { store.compareAndSwapInitialRoom(req, authority) }
        val restored = store().loadSnapshot()
        assertEquals(1uL, restored.device!!.nativeGen); assertEquals(1uL, restored.rooms.single().generation)
    }
    @Test fun roomCancellationRetainsReplayablePinOnBothSidesOfRename() {
        var point: ConfidentialVaultWritePoint? = null
        var authority = ConfidentialAuthorityToken()
        val store = store { if (it == point) authority.invalidate() }
        initial(store); val req = room(2u); val pin = pin(req)
        store.pinHistory(pin, authority)
        val original = store.loadSnapshot()
        point = ConfidentialVaultWritePoint.BeforeManifestRename
        expect(ConfidentialVaultError.Cancelled) { store.compareAndSwapRoom(req.copy(historyPin = pin), authority) }
        assertEquals(original, store().loadSnapshot())
        authority = ConfidentialAuthorityToken(); point = ConfidentialVaultWritePoint.AfterManifestRename
        expect(ConfidentialVaultError.CommittedDuringAbort) { store.compareAndSwapRoom(req.copy(historyPin = pin), authority) }
        val restored = store().loadSnapshot()
        assertEquals(2uL, restored.rooms.single().generation); assertEquals(listOf(pin), restored.historyPins)
        val ack = ConfidentialCasAck(2u, 2u, req.checkpoint.digest(), req.marks.digest(),
            ConfidentialList(req.pendingSends.map { ConfidentialPendingDigest(it.id, it.ciphertext.digest()) }))
        assertTrue(store().verifyHistoryPin(pin, ack, ConfidentialAuthorityToken()))
    }
    private class SimulatedCrash : Error()
    @Test fun crashOnFirstTransactionLeavesInitialManifestAndGarbageCollectsOrphans() {
        val store = store { if (it == ConfidentialVaultWritePoint.BlobsDurable) throw SimulatedCrash() }
        try { store.compareAndSwapDevice(device(), ConfidentialAuthorityToken()); fail() } catch (_: SimulatedCrash) { /* process death */ }
        assertTrue(File(store.vaultDir, "manifest.json").exists())
        assertTrue(store.vaultDir.list()!!.any { it.endsWith(".blob") })
        assertNull(store().loadSnapshot().device)
        assertEquals(listOf("manifest.json"), store.vaultDir.list()!!.toList())
    }
    @Test fun missingManifestWithBlobsRequiresRestore() {
        val store = store(); store.compareAndSwapDevice(device(), ConfidentialAuthorityToken())
        File(store.vaultDir, "manifest.json").delete()
        expect(ConfidentialVaultError.RestoreRequired) { store() }
    }
    @Test fun crashBeforeManifestRenameKeepsAllPreviousRecords() {
        var crash = false
        val store = store { if (crash && it == ConfidentialVaultWritePoint.BeforeManifestRename) throw SimulatedCrash() }
        initial(store); val before = store.loadSnapshot(); crash = true
        try { store.compareAndSwapRoom(room(2u), ConfidentialAuthorityToken()); fail() } catch (_: SimulatedCrash) { /* restart */ }
        assertEquals(before, store().loadSnapshot())
    }
    @Test fun twoPhaseHistoryPinReplaysAndNeedsVisibleDeliveryBeforeRetirement() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val req = room(2u); val pin = pin(req)
        store.pinHistory(pin, authority); store.pinHistory(pin, authority)
        assertEquals(listOf(pin), store().pendingHistoryPins())
        assertFalse(store.verifyHistoryPin(pin, ConfidentialCasAck(2u, 2u, req.checkpoint.digest(), req.marks.digest()), authority))
        val ack = (store.compareAndSwapRoom(req.copy(historyPin = pin), authority) as ConfidentialCasOutcome.Committed).acknowledgement
        assertTrue(store().verifyHistoryPin(pin, ack, authority))
        assertFalse(store.verifyHistoryPin(pin, ack.copy(marksSha256 = "00".repeat(32)), authority))
        expect(ConfidentialVaultError.HostStorageConflict) { store.discardUncommittedHistoryPin(pin, authority) }
        expect(ConfidentialVaultError.HostStorageConflict) { store.retireHistoryPin(pin, ack, pin.cursor, ConfidentialList(), authority) }
        // A later CAS must retain every blob needed by an earlier committed delivery obligation.
        store.compareAndSwapRoom(room(3u), authority)
        assertTrue(store().verifyHistoryPin(pin, ack, authority))
        store.retireHistoryPin(pin, ack, pin.cursor, pin.receipts, authority)
        assertTrue(store().pendingHistoryPins().isEmpty())
        assertFalse(File(store.vaultDir, pin.sealedHistory.digest() + ".blob").exists())
    }
    @Test fun supersededUncommittedPinsArePrunedAndExplicitDiscardIsSafe() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val req = room(2u); val selected = pin(req, "selected"); val superseded = pin(req, "superseded")
        store.pinHistory(selected, authority); store.pinHistory(superseded, authority)
        store.compareAndSwapRoom(req.copy(historyPin = selected), authority)
        assertEquals(listOf(selected), store().pendingHistoryPins())
        assertFalse(File(store.vaultDir, superseded.sealedHistory.digest() + ".blob").exists())
        val disposable = pin(room(3u), "discard")
        store.pinHistory(disposable, authority); store.discardUncommittedHistoryPin(disposable, authority)
        store.discardUncommittedHistoryPin(disposable, authority)
        assertEquals(listOf(selected), store.pendingHistoryPins())
    }
    @Test fun garbageCollectionProtectsUncommittedPinCheckpointAndAllLiveRecords() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val req = room(2u); val pin = pin(req)
        store.pinHistory(pin, authority)
        // A process can die after writing the pin's prospective checkpoint, before room CAS.
        val protected = File(store.vaultDir, pin.checkpointSha256 + ".blob")
        protected.writeBytes(req.checkpoint.copyBytes())
        val orphan = File(store.vaultDir, "12".repeat(32) + ".blob").apply { writeText("orphan") }
        assertEquals(1, store().pendingHistoryPins().size)
        assertTrue(protected.exists()); assertFalse(orphan.exists())
        store.discardUncommittedHistoryPin(pin, authority)
        assertFalse(protected.exists()); assertEquals(1uL, store().loadSnapshot().rooms.single().generation)
    }
    @Test fun historyPinCannotBindAnotherScopeCheckpointOrCursor() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken(); val req = room(2u)
        val pin = pin(req); store.pinHistory(pin, authority)
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(req.copy(historyPin = pin.copy(cursor = 99u)), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(req.copy(historyPin = pin.copy(checkpointSha256 = "00".repeat(32))), authority) }
        expect(ConfidentialVaultError.HostStorageConflict) { store.compareAndSwapRoom(req.copy(historyPin = pin.copy(sealedHistory = bytes("different"))), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.pinHistory(pin.copy(roomStop = bytes("KRS1")), authority) }
    }
    @Test fun preparseCapsRefuseWithoutAnyDiskMutation() {
        val store = store(); val authority = ConfidentialAuthorityToken()
        val before = File(store.vaultDir, "manifest.json").readBytes()
        val requests = listOf(
            device().copy(kmve1 = ConfidentialBytes(ByteArray(MAX_KMVE1_BYTES + 1))),
            device().copy(checkpoint = ConfidentialBytes(ByteArray(MAX_DEVICE_CHECKPOINT_BYTES + 1))),
            device().copy(httpRecord = ConfidentialBytes(ByteArray(MAX_DEVICE_HTTP_RECORD_BYTES + 1))),
        )
        requests.forEach { req -> expect(ConfidentialVaultError.Capacity) { store.compareAndSwapDevice(req, authority) } }
        assertArrayEquals(before, File(store.vaultDir, "manifest.json").readBytes())
        initial(store)
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(marks = ConfidentialBytes(ByteArray(MAX_ROOM_MARKS_BYTES + 1))), authority) }
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(checkpoint = ConfidentialBytes(ByteArray(MAX_KRH1_BYTES + 1))), authority) }
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(room(2u).copy(checkpoint = bytes("KRS1")), authority) }
        val item = ConfidentialPendingSend("large", ConfidentialBytes(ByteArray(MAX_PENDING_SEND_ITEM_BYTES + 1)))
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(pendingSends = ConfidentialList(listOf(item))), authority) }
        val count = (0..MAX_PENDING_SENDS_COUNT).map { ConfidentialPendingSend("send-$it", bytes("x")) }
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(pendingSends = ConfidentialList(count)), authority) }
        val body = ConfidentialBytes(ByteArray(MAX_PENDING_SEND_ITEM_BYTES))
        val total = (0..16).map { ConfidentialPendingSend("send-$it", body) }
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(pendingSends = ConfidentialList(total)), authority) }
        val duplicate = listOf(ConfidentialPendingSend("same", bytes("a")), ConfidentialPendingSend("same", bytes("b")))
        expect(ConfidentialVaultError.InvalidInput) { store.compareAndSwapRoom(room(2u).copy(pendingSends = ConfidentialList(duplicate)), authority) }
        assertEquals(1uL, store().loadSnapshot().rooms.single().generation)
    }
    @Test fun checkpointInnerBoundsApplyBeforeParsing() {
        val store = store(); val authority = ConfidentialAuthorityToken()
        val oversized = ByteArray(MAX_KRI1_BYTES + 1).apply { "KRI1".toByteArray().copyInto(this) }
        expect(ConfidentialVaultError.Capacity) {
            store.compareAndSwapInitialRoom(ConfidentialInitialRoomCasRequest(scope, device(), room().copy(checkpoint = ConfidentialBytes(oversized))), authority)
        }
        val wrapped = "KRH1".toByteArray() + ByteArray(8) + oversized
        expect(ConfidentialVaultError.Capacity) {
            store.compareAndSwapInitialRoom(ConfidentialInitialRoomCasRequest(scope, device(), room().copy(checkpoint = ConfidentialBytes(wrapped))), authority)
        }
        initial(store)
        val kdr = ByteArray(MAX_KDR1_BYTES + 1).apply { "KDR1".toByteArray().copyInto(this) }
        expect(ConfidentialVaultError.Capacity) { store.compareAndSwapRoom(room(2u).copy(checkpoint = ConfidentialBytes(kdr)), authority) }
    }
    @Test fun manifestValidationDoesNotEagerlyReadRoomBlobsButSnapshotsVerifyAllDigests() {
        val store = store(); initial(store)
        val target = File(store.vaultDir, room().checkpoint.digest() + ".blob")
        target.writeBytes(ByteArray(target.length().toInt()))
        // Device-only CAS inspects bounded metadata, without loading every sealed room.
        store.compareAndSwapDevice(device(1u, 1u), ConfidentialAuthorityToken())
        expect(ConfidentialVaultError.RestoreRequired) { store.loadSnapshot() }
    }
    @Test fun maliciousManifestLengthsDigestsGenerationsAndDepthAreRefused() {
        val store = store(); initial(store)
        val file = File(store.vaultDir, "manifest.json"); val original = file.readText()
        val digest = JSONObject(original)
        digest.getJSONArray("rooms").getJSONObject(0).getJSONObject("checkpoint").put("digest", "../bad")
        file.writeText(digest.toString())
        expect(ConfidentialVaultError.RestoreRequired) { store() }
        val size = JSONObject(original)
        size.getJSONObject("device").getJSONObject("checkpoint").put("size", Long.MAX_VALUE)
        file.writeText(size.toString())
        expect(ConfidentialVaultError.Capacity) { store() }
        val gen = JSONObject(original); gen.getJSONObject("device").put("host", "18446744073709551616")
        file.writeText(gen.toString())
        expect(ConfidentialVaultError.RestoreRequired) { store() }
        file.writeText("[".repeat(10000) + "]".repeat(10000))
        expect(ConfidentialVaultError.InvalidInput) { store() }
        file.writeBytes(ByteArray(4 * 1024 * 1024 + 1))
        expect(ConfidentialVaultError.Capacity) { store() }
    }
    @Test fun symlinksAreRefusedAtEveryVaultBoundary() {
        val store = store(); initial(store)
        val external = File(base, "external").apply { writeText("untouched") }
        val manifest = File(store.vaultDir, "manifest.json"); val saved = manifest.readBytes()
        manifest.delete(); Files.createSymbolicLink(manifest.toPath(), external.toPath())
        expect(ConfidentialVaultError.InvalidInput) { store() }
        Files.delete(manifest.toPath()); manifest.writeBytes(saved)
        val target = File(store.vaultDir, room().checkpoint.digest() + ".blob")
        target.delete(); Files.createSymbolicLink(target.toPath(), external.toPath())
        expect(ConfidentialVaultError.InvalidInput) { store.loadSnapshot() }
        Files.delete(target.toPath())
        val tombstone = File(store.vaultDir, "tombstone")
        Files.createSymbolicLink(tombstone.toPath(), external.toPath())
        expect(ConfidentialVaultError.InvalidInput) { store() }
        Files.delete(tombstone.toPath())
        val linkedBase = File(base, "linked")
        Files.createSymbolicLink(linkedBase.toPath(), store.vaultDir.toPath())
        expect(ConfidentialVaultError.InvalidInput) { AtomicConfidentialVaultStore(linkedBase, "other", {}) }
        val linkedVault = File(store.vaultDir.parentFile, "linked-vault")
        Files.createSymbolicLink(linkedVault.toPath(), store.vaultDir.toPath())
        expect(ConfidentialVaultError.InvalidInput) { AtomicConfidentialVaultStore(base, "linked-vault", {}) }
        assertEquals("untouched", external.readText())
    }
    @Test fun historyAndDiskIngressAreBoundedBeforePayloadAllocation() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val pin = pin(room(2u))
        expect(ConfidentialVaultError.Capacity) {
            store.pinHistory(pin.copy(sealedHistory = ConfidentialBytes(ByteArray(1_048_576 + 33))), authority)
        }
        expect(ConfidentialVaultError.Capacity) {
            store.pinHistory(pin.copy(receipts = ConfidentialList((0..200).map {
                ConfidentialHistoryReceipt(it.toULong(), "receipt-$it", "34".repeat(32))
            }), cursor = 200u), authority)
        }
        expect(ConfidentialVaultError.InvalidInput) {
            store.pinHistory(pin.copy(receipts = ConfidentialList(listOf(pin.receipts.single(), pin.receipts.single()))), authority)
        }
        assertTrue(store.pendingHistoryPins().isEmpty())
        val request = room(2u)
        store.compareAndSwapRoom(request, authority)
        val file = File(store.vaultDir, request.checkpoint.digest() + ".blob")
        java.io.RandomAccessFile(file, "rw").use { it.setLength(MAX_KRH1_BYTES.toLong() + 1) }
        expect(ConfidentialVaultError.Capacity) { store.loadSnapshot() }
    }
    @Test fun custodyLossCannotRecreateOverAPopulatedManifestEvenIfBlobsWereLost() {
        val store = store(); initial(store); val backend = Backend()
        store.vaultDir.listFiles()!!.filter { it.name.endsWith(".blob") }.forEach { it.delete() }
        expect(ConfidentialVaultError.RestoreRequired) { custody(store, backend).loadOrCreateHostSecret() }
        assertTrue(backend.keys.isEmpty())
    }
    @Test fun teardownDeletesEveryFileAndOnlyThisVaultsKeys() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close(); custody.stageRotatedHostSecret().close(); initial(store)
        backend.create("io.kodera.app.session", false)
        val authority = ConfidentialAuthorityToken()
        store.teardownAndWipe(authority, custody)
        assertFalse(authority.isCurrent()); assertEquals(emptyList<String>(), store.vaultDir.list()!!.toList())
        assertEquals(setOf("io.kodera.app.session"), backend.keys.keys)
        expect(ConfidentialVaultError.Quarantined) { store.loadSnapshot() }
    }
    @Test fun incompleteTeardownRemainsBlockedAcrossRestartAndRetriesEveryKey() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close(); custody.stageRotatedHostSecret().close(); initial(store)
        // Include corrupt debris: cleanup must not parse or stop at the first item.
        File(store.vaultDir, ".custody/corrupt.wrap").writeText("corrupt")
        backend.deletionFailure = true
        expect(ConfidentialVaultError.TeardownIncomplete) { store.teardownAndWipe(ConfidentialAuthorityToken(), custody) }
        assertEquals(2, backend.deleted.size)
        assertTrue(File(store.vaultDir, "tombstone").exists())
        expect(ConfidentialVaultError.TeardownIncomplete) { store() }
        expect(ConfidentialVaultError.TeardownIncomplete) { custody.loadOrCreateHostSecret() }
        backend.deletionFailure = false
        val resumed = AtomicConfidentialVaultStore.forTeardown(base, "vault", {})
        expect(ConfidentialVaultError.TeardownIncomplete) { resumed.loadSnapshot() }
        resumed.teardownAndWipe(ConfidentialAuthorityToken(), custody(resumed, backend))
        assertTrue(backend.keys.isEmpty()); assertTrue(store.vaultDir.list()!!.isEmpty())
    }
    @Test fun authorityAndRequestRecordsAreImmutableAndThreadGuardIsEnforced() {
        val raw = byteArrayOf(1); val record = ConfidentialBytes(raw); raw[0] = 2
        assertEquals(1.toByte(), record.copyBytes()[0])
        val items = arrayListOf(ConfidentialPendingSend("one", record)); val frozen = ConfidentialList(items); items.clear()
        assertEquals(1, frozen.size)
        val guard = { throw IllegalStateException("thread guard") }
        try { AtomicConfidentialVaultStore(base, "guarded", guard); fail() }
        catch (e: IllegalStateException) { assertEquals("thread guard", e.message) }
        assertFalse(File(base, "kodera-e2ee-vault/guarded").exists())
        try { AtomicConfidentialVaultStore(base, "main-thread"); fail() }
        catch (_: IllegalStateException) { /* Main looper refused before writes. */ }
    }

    private fun assertOnlyLiveCustody(store: AtomicConfidentialVaultStore, backend: Backend, expectedKeys: Int) {
        val directory = File(store.vaultDir, ".custody")
        val live = HashSet<String>()
        val active = File(directory, "active")
        if (active.exists()) live.add(JSONObject(active.readText()).getString("keyId"))
        val journal = File(directory, "rotation-state")
        if (journal.exists()) {
            val state = JSONObject(journal.readText())
            live.add(state.getJSONObject("previous").getString("keyId"))
            live.add(state.getJSONObject("staged").getString("keyId"))
        }
        assertEquals(expectedKeys, live.size)
        assertEquals(live.map { ConfidentialVaultNamespace.KEY_ALIAS_PREFIX + "vault." + it }.toSet(), backend.keys.keys)
        assertEquals(live.map { "$it.wrap" }.toSet(), directory.list()!!.filter { it.endsWith(".wrap") }.toSet())
        assertFalse(directory.list()!!.any { it.contains(".tmp.") })
    }
    @Test fun prestagedCrashOrphansAreReclaimedByLoadAndStage() {
        for (nextIsStage in listOf(false, true)) {
            val store = store(); val backend = Backend()
            val wraps = Wraps(File(store.vaultDir, ".custody"))
            val custody = custody(store, backend, wraps)
            val original = custody.loadOrCreateHostSecret().use { it.copyBytes() }
            wraps.crashBeforeWrite = "rotation-state"
            try { custody.stageRotatedHostSecret(); fail() } catch (_: SimulatedCrash) { /* process death */ }
            assertEquals(2, backend.keys.size)
            assertNull(custody.pendingRotationStageId())
            File(store.vaultDir, ".custody/rotation-state.tmp.crash").writeText("incomplete")
            val restarted = custody(store(), backend)
            if (nextIsStage) {
                restarted.stageRotatedHostSecret().close()
                assertOnlyLiveCustody(store, backend, 2)
                restarted.rollbackStagedHostSecret(restarted.pendingRotationStageId()!!)
            } else restarted.loadOrCreateHostSecret().close()
            restarted.loadOrCreateHostSecret().use { assertArrayEquals(original, it.copyBytes()) }
            assertOnlyLiveCustody(store, backend, 1)
            restarted.wipeCustody()
        }
    }
    @Test fun firstCreationCrashBeforeActiveReclaimsOrphanCustody() {
        val store = store(); val backend = Backend()
        val wraps = Wraps(File(store.vaultDir, ".custody")).apply { crashBeforeWrite = "active" }
        try { custody(store, backend, wraps).loadOrCreateHostSecret(); fail() }
        catch (_: SimulatedCrash) { /* No descriptor was ever committed. */ }
        val orphan = backend.keys.keys.single()
        custody(store(), backend).loadOrCreateHostSecret().close()
        assertFalse(orphan in backend.keys)
        assertOnlyLiveCustody(store, backend, 1)
    }
    @Test fun cooperativeCreationAndStagingFailuresReclaimImmediately() {
        val store = store(); val backend = Backend(); val wraps = Wraps(File(store.vaultDir, ".custody"))
        val custody = custody(store, backend, wraps)
        wraps.failAfterWrap = true
        expect(ConfidentialVaultError.HostStorageUnavailable) { custody.loadOrCreateHostSecret() }
        assertOnlyLiveCustody(store, backend, 0)
        wraps.failAfterWrap = false
        custody.loadOrCreateHostSecret().close()
        wraps.failBeforeWrite = "rotation-state"
        expect(ConfidentialVaultError.HostStorageUnavailable) { custody.stageRotatedHostSecret() }
        assertOnlyLiveCustody(store, backend, 1)
    }
    @Test fun rotationJournalDiscoveryAfterRestartSupportsCommitAndRollback() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        val original = custody.loadOrCreateHostSecret().use { it.copyBytes() }
        assertNull(custody.pendingRotationStageId())
        val expected = custody.stageRotatedHostSecret().use { it.secret.copyBytes() }
        val persistedId = JSONObject(File(store.vaultDir, ".custody/rotation-state").readText()).getString("stageId")
        val restarted = custody(store(), backend)
        assertEquals(persistedId, restarted.pendingRotationStageId())
        restarted.commitRotatedHostSecret(restarted.pendingRotationStageId()!!) { true }
        assertNull(custody(store(), backend).pendingRotationStageId())
        restarted.loadOrCreateHostSecret().use { assertArrayEquals(expected, it.copyBytes()); assertFalse(original.contentEquals(it.copyBytes())) }
        restarted.stageRotatedHostSecret().close()
        val rollback = custody(store(), backend)
        rollback.rollbackStagedHostSecret(rollback.pendingRotationStageId()!!)
        assertNull(rollback.pendingRotationStageId())
        rollback.loadOrCreateHostSecret().use { assertArrayEquals(expected, it.copyBytes()) }
        assertOnlyLiveCustody(store, backend, 1)
    }
    @Test fun nestedTransientKeystoreFailureIsRetryableForLoadAndRotation() {
        val constructor = android.security.KeyStoreException::class.java.getConstructor(Int::class.javaPrimitiveType, String::class.java)
        val transient = constructor.newInstance(-48, "temporary")
        assertTrue(transient.isTransientFailure)
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close()
        var nested: Throwable = transient
        repeat(40) { nested = GeneralSecurityException(nested) }
        backend.lookupFailure = java.security.UnrecoverableKeyException().apply { initCause(nested) }
        expect(ConfidentialVaultError.HostCipherUnavailable) { custody.loadOrCreateHostSecret() }
        expect(ConfidentialVaultError.HostCipherUnavailable) { custody.stageRotatedHostSecret() }
        backend.lookupFailure = java.security.UnrecoverableKeyException()
        expect(ConfidentialVaultError.RestoreRequired) { custody.stageRotatedHostSecret() }
        backend.lookupFailure = GeneralSecurityException()
        expect(ConfidentialVaultError.HostCipherUnavailable) { custody.stageRotatedHostSecret() }
        backend.lookupFailure = null
        assertOnlyLiveCustody(store, backend, 1)
    }
    @Test fun wrappedStrongBoxUnavailabilityFallsBack() {
        val store = store(); val backend = Backend().apply { wrappedStrongBoxUnavailable = true }
        custody(store, backend).loadOrCreateHostSecret().close()
        assertEquals(listOf(true, false), backend.attempts)
        assertOnlyLiveCustody(store, backend, 1)
    }
    private fun corruptJsonCases(original: ByteArray): List<ByteArray> = listOf(
        original.copyOf(original.size / 2),
        original.copyOf().apply { this[0] = 0 },
        "garbage".toByteArray(), "[]".toByteArray(), byteArrayOf(0xc3.toByte(), 0x28),
        "{}".toByteArray(), "{\"version\":1,}".toByteArray(),
        String(original, Charsets.UTF_8).replace("\"", "'").toByteArray(),
        JSONObject(String(original, Charsets.UTF_8)).apply { put(keys().next(), false) }.toString().toByteArray(),
    )
    @Test fun corruptManifestsRequireRestoreForStorageAndCustody() {
        val store = store(); initial(store)
        val manifest = File(store.vaultDir, "manifest.json")
        val original = manifest.readBytes()
        for (corrupt in corruptJsonCases(original)) {
            manifest.writeBytes(corrupt)
            expect(ConfidentialVaultError.RestoreRequired) { store() }
            expect(ConfidentialVaultError.RestoreRequired) { custody(store, Backend()).loadOrCreateHostSecret() }
        }
        manifest.writeBytes(original)
        store.vaultDir.listFiles()!!.filter { it.name.endsWith(".blob") }.forEach { it.delete() }
        val badSchema = JSONObject(String(original, Charsets.UTF_8)).apply { getJSONObject("device").remove("host") }
        manifest.writeText(badSchema.toString())
        expect(ConfidentialVaultError.RestoreRequired) { custody(store, Backend()).loadOrCreateHostSecret() }
        assertFalse(File(store.vaultDir, ".custody/active").exists())
    }
    @Test fun corruptCustodyDescriptorsRequireRestoreWithoutDeletingLiveMaterial() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close(); custody.stageRotatedHostSecret().close()
        for (name in listOf("active", "rotation-state")) {
            val file = File(store.vaultDir, ".custody/$name")
            val original = file.readBytes()
            for (corrupt in corruptJsonCases(original)) {
                file.writeBytes(corrupt)
                expect(ConfidentialVaultError.RestoreRequired) { custody.loadOrCreateHostSecret() }
                expect(ConfidentialVaultError.RestoreRequired) { custody.stageRotatedHostSecret() }
                if (name == "rotation-state") expect(ConfidentialVaultError.RestoreRequired) { custody.pendingRotationStageId() }
                assertEquals(2, backend.keys.size)
            }
            file.writeBytes(original)
        }
        assertOnlyLiveCustody(store, backend, 2)
    }
    @Test fun pendingHistoryPinRecordsRecoverHistoricalAcknowledgements() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val req = room(2u); val pin = pin(req)
        store.pinHistory(pin, authority)
        assertEquals(listOf(ConfidentialPendingHistoryPin(pin, null)), store().pendingHistoryPinRecords())
        val expected = (store.compareAndSwapRoom(req.copy(historyPin = pin), authority) as ConfidentialCasOutcome.Committed).acknowledgement
        store.compareAndSwapRoom(room(3u), authority)
        val restarted = store()
        val recovered = restarted.pendingHistoryPinRecords().single()
        assertEquals(pin, recovered.pin); assertEquals(expected, recovered.committedAck)
        restarted.retireHistoryPin(recovered.pin, recovered.committedAck!!, recovered.pin.cursor, recovered.pin.receipts, authority)
        assertTrue(store().pendingHistoryPinRecords().isEmpty())
    }
    @Test fun historyPinIdentityIgnoresJsonObjectOrderAndBindsStructuredFields() {
        val store = store(); initial(store); val authority = ConfidentialAuthorityToken()
        val original = pin(room(2u)).copy(roomStop = bytes("KRS1x"))
        store.pinHistory(original, authority)
        fun reorder(value: Any): Any = when (value) {
            is JSONObject -> JSONObject().apply { value.keys().asSequence().toList().reversed().forEach { put(it, reorder(value.get(it))) } }
            is org.json.JSONArray -> org.json.JSONArray().apply { for (i in 0 until value.length()) put(reorder(value.get(i))) }
            else -> value
        }
        val manifest = File(store.vaultDir, "manifest.json")
        manifest.writeText(reorder(JSONObject(manifest.readText())).toString())
        val restarted = store()
        restarted.pinHistory(original, authority)
        assertEquals(listOf(original), restarted.pendingHistoryPins())
        for (changed in listOf(original.copy(cursor = 3u), original.copy(sealedHistory = bytes("different")),
            original.copy(roomStop = null), original.copy(checkpointSha256 = "78".repeat(32)),
            original.copy(receipts = ConfidentialList(listOf(original.receipts.single().copy(receiptId = "other")))))) {
            assertFalse(restarted.verifyHistoryPin(changed, ConfidentialCasAck(2u, 2u, "00".repeat(32), "00".repeat(32)), authority))
            restarted.pinHistory(changed, authority)
        }
        assertEquals(6, restarted.pendingHistoryPins().size)
    }
    @Test fun historyPinStopRequiresMagicBeforeAnyWrite() {
        val store = store(); initial(store)
        val before = File(store.vaultDir, "manifest.json").readBytes()
        expect(ConfidentialVaultError.InvalidInput) {
            store.pinHistory(pin(room(2u)).copy(roomStop = bytes("WRONG")), ConfidentialAuthorityToken())
        }
        assertArrayEquals(before, File(store.vaultDir, "manifest.json").readBytes())
    }
    @Test fun oversizedExistingContentAddressedBlobRequiresRestore() {
        val store = store(); val req = device(); val manifest = File(store.vaultDir, "manifest.json").readBytes()
        File(store.vaultDir, req.checkpoint.digest() + ".blob").writeBytes(req.checkpoint.copyBytes() + byteArrayOf(0))
        expect(ConfidentialVaultError.RestoreRequired) { store.compareAndSwapDevice(req, ConfidentialAuthorityToken()) }
        assertArrayEquals(manifest, File(store.vaultDir, "manifest.json").readBytes())
    }
    @Test fun custodyWipeUnlinksHostileAndBrokenSymlinksWithoutFollowingThem() {
        val store = store(); val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close()
        val external = File(base, "external").apply { writeText("untouched") }
        val directory = File(store.vaultDir, ".custody")
        Files.createSymbolicLink(File(directory, "hostile.wrap").toPath(), external.toPath())
        Files.createSymbolicLink(File(directory, "broken.wrap").toPath(), File(base, "absent").toPath())
        custody.wipeCustody()
        assertTrue(directory.list()!!.isEmpty()); assertTrue(backend.keys.isEmpty())
        assertEquals("untouched", external.readText())
    }
    @Test fun teardownCrashBeforeTombstoneUnlinkIsRecoverable() {
        val store = store { if (it == ConfidentialVaultWritePoint.BeforeTombstoneUnlink) throw SimulatedCrash() }
        val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close(); initial(store)
        try { store.teardownAndWipe(ConfidentialAuthorityToken(), custody); fail() }
        catch (_: SimulatedCrash) { /* The deletion barrier completed; the tombstone remains. */ }
        assertEquals(listOf("tombstone"), store.vaultDir.list()!!.toList())
        expect(ConfidentialVaultError.TeardownIncomplete) { store() }
        val resumed = AtomicConfidentialVaultStore.forTeardown(base, "vault", {})
        resumed.teardownAndWipe(ConfidentialAuthorityToken(), custody(resumed, backend))
        assertTrue(resumed.vaultDir.list()!!.isEmpty())
    }
    @Test fun teardownResidualAfterTombstoneUnlinkRestoresPersistentRefusal() {
        val directory = File(base, "kodera-e2ee-vault/vault")
        val store = store { if (it == ConfidentialVaultWritePoint.AfterTombstoneUnlink) File(directory, "residual").writeText("debris") }
        val backend = Backend(); val custody = custody(store, backend)
        custody.loadOrCreateHostSecret().close(); initial(store)
        expect(ConfidentialVaultError.TeardownIncomplete) { store.teardownAndWipe(ConfidentialAuthorityToken(), custody) }
        assertTrue(File(directory, "tombstone").exists())
        expect(ConfidentialVaultError.TeardownIncomplete) { store() }
        val resumed = AtomicConfidentialVaultStore.forTeardown(base, "vault", {})
        resumed.teardownAndWipe(ConfidentialAuthorityToken(), custody(resumed, backend))
        assertTrue(directory.list()!!.isEmpty())
    }
    @Test fun contextCanonicalPathFailureHasTypedStorageRefusal() {
        val context = object : android.content.ContextWrapper(null) {
            override fun getNoBackupFilesDir(): File = object : File(base, "unavailable") {
                override fun getCanonicalFile(): File = throw IOException()
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                expect(ConfidentialVaultError.HostStorageUnavailable) { AtomicConfidentialVaultStore.fromContext(context, "vault") }
            }.get(5, TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }
    @Test fun concurrentDirectoryCreationAndImmutableListBackingAreSafe() {
        val directory = File(base, "racing/creation")
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val tasks = (1..8).map { executor.submit { start.await(); VaultDisk.safeDirectory(directory) } }
            start.countDown()
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
        assertTrue(directory.isDirectory)
        val source = arrayListOf("one", "two")
        val frozen = ConfidentialList(source)
        source.clear()
        assertEquals(listOf("one", "two"), frozen)
        assertEquals(listOf("one", "two").hashCode(), frozen.hashCode())
        try { (frozen.listIterator() as MutableListIterator<String>).remove(); fail() }
        catch (_: UnsupportedOperationException) { /* Iterators share the immutable backing. */ }
    }
}
