package io.kodera.android.confidential.vault

import android.content.Context
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.EXACT_KRS1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_DEVICE_CHECKPOINT_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_DEVICE_HTTP_RECORD_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KDR1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KMVE1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KRH1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_KRI1_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_PENDING_SENDS_COUNT
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_PENDING_SENDS_TOTAL_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_PENDING_SEND_ITEM_BYTES
import io.kodera.android.confidential.vault.ConfidentialVaultBounds.MAX_ROOM_MARKS_BYTES

/** Fault-injection boundaries also distinguish cancellation on either side of the commit point. */
enum class ConfidentialVaultWritePoint {
    BlobsDurable, BeforeManifestRename, AfterManifestRename, BeforeTombstoneUnlink, AfterTombstoneUnlink,
}

/** Shared custody/storage lock; invalidation never acquires it. No network or native calls run here. */
internal class VaultDisk(val directory: File, private val threadGuard: () -> Unit) {
    private val lock = locks.computeIfAbsent(directory.parentFile!!.absoluteFile.normalize().path) { ReentrantLock() }
    fun <T> exclusive(block: () -> T): T {
        threadGuard()
        return lock.withLock {
            try {
                safeDirectory(directory)
                // A stable namespace lock also fences teardown against waiting processes.
                val lockFile = File(directory.parentFile, ".vault.lock").also(::rejectLink)
                FileChannel.open(lockFile.toPath(), java.nio.file.StandardOpenOption.CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                    channel.lock().use { block() }
                }
            } catch (e: ConfidentialVaultException) { throw e }
            catch (_: IOException) { refuse(ConfidentialVaultError.HostStorageUnavailable) }
            catch (_: SecurityException) { refuse(ConfidentialVaultError.HostStorageUnavailable) }
            catch (_: org.json.JSONException) { refuse(ConfidentialVaultError.RestoreRequired) }
        }
    }
    fun requireUsable() {
        val tombstone = File(directory, "tombstone").also(::rejectLink)
        if (tombstone.exists()) refuse(ConfidentialVaultError.TeardownIncomplete)
    }
    companion object {
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
        fun checkNotMainThread() {
            check(Looper.myLooper() == null || Looper.myLooper() != Looper.getMainLooper()) { "Vault work requires a background thread" }
        }
        fun rejectLink(file: File) {
            if (Files.isSymbolicLink(file.toPath())) refuse(ConfidentialVaultError.InvalidInput)
        }
        fun safeDirectory(directory: File) {
            // Validate every app-container component, including absent intermediate directories.
            var parent: File? = directory.absoluteFile
            while (parent != null) { rejectLink(parent); parent = parent.parentFile }
            if (!directory.isDirectory) {
                val missing = ArrayList<File>()
                var component: File? = directory.absoluteFile
                while (component != null && !component.exists()) { missing.add(component); component = component.parentFile }
                if (!directory.mkdirs() && !directory.isDirectory) refuse(ConfidentialVaultError.HostStorageUnavailable)
                // Persist newly created path components, including the first vault directory.
                missing.asReversed().forEach { it.parentFile?.let(::syncDirectory) }
            }
        }
        fun read(file: File, maximum: Int): ByteArray {
            rejectLink(file)
            FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                capacity(size in 0..maximum.toLong())
                val buffer = ByteBuffer.allocate(size.toInt())
                while (buffer.hasRemaining()) if (channel.read(buffer) < 0) refuse(ConfidentialVaultError.RestoreRequired)
                if (channel.read(ByteBuffer.allocate(1)) != -1) refuse(ConfidentialVaultError.RestoreRequired)
                return buffer.array()
            }
        }
        fun writeTemp(target: File, bytes: ByteArray): File {
            rejectLink(target)
            val temp = File(target.parentFile, target.name + ".tmp." + UUID.randomUUID())
            try {
                FileChannel.open(temp.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                return temp
            } catch (e: Exception) { Files.deleteIfExists(temp.toPath()); throw e }
        }
        fun promote(temp: File, target: File) {
            rejectLink(temp); rejectLink(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        fun atomic(target: File, bytes: ByteArray) {
            val temp = writeTemp(target, bytes)
            try { promote(temp, target); syncDirectory(target.parentFile!!) }
            finally { Files.deleteIfExists(temp.toPath()) }
        }
        /** Directory fsync is best effort on filesystems/providers that do not support it. */
        fun syncDirectory(directory: File) {
            rejectLink(directory)
            try {
                try { FileChannel.open(directory.toPath(), READ, NOFOLLOW_LINKS).use { it.force(true) } }
                catch (_: UnsupportedOperationException) {
                    rejectLink(directory)
                    FileChannel.open(directory.toPath(), READ).use { it.force(true) }
                }
            }
            catch (_: IOException) { /* File contents and rename have already been synced. */ }
            catch (_: UnsupportedOperationException) { /* Directory channels are not universal. */ }
        }
        fun delete(file: File) { rejectLink(file); Files.deleteIfExists(file.toPath()) }
        /** Platform JSONTokener accepts non-JSON syntax; persisted metadata must use strict JSON. */
        private class JsonSyntax(private val text: String) {
            private var offset = 0
            private fun whitespace() { while (offset < text.length && text[offset] in " \t\r\n") offset++ }
            private fun take(c: Char): Boolean {
                whitespace()
                return (offset < text.length && text[offset] == c).also { if (it) offset++ }
            }
            private fun string() {
                valid(take('"'))
                while (offset < text.length) {
                    val c = text[offset++]
                    if (c == '"') return
                    valid(c >= ' ')
                    if (c == '\\') {
                        valid(offset < text.length)
                        when (text[offset++]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            'u' -> repeat(4) {
                                valid(offset < text.length && text[offset++] in "0123456789abcdefABCDEF")
                            }
                            else -> valid(false)
                        }
                    }
                }
                valid(false)
            }
            private fun value() {
                whitespace(); valid(offset < text.length)
                when (text[offset]) {
                    '{' -> {
                        offset++
                        if (take('}')) return
                        do { string(); valid(take(':')); value() } while (take(','))
                        valid(take('}'))
                    }
                    '[' -> {
                        offset++
                        if (take(']')) return
                        do { value() } while (take(','))
                        valid(take(']'))
                    }
                    '"' -> string()
                    else -> {
                        val start = offset
                        while (offset < text.length && text[offset] !in " \t\r\n,]}:") offset++
                        val token = text.substring(start, offset)
                        valid(token in listOf("true", "false", "null") || JSON_NUMBER.matches(token))
                    }
                }
            }
            fun check() { value(); whitespace(); valid(offset == text.length) }
            companion object {
                private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
            }
        }
        fun json(bytes: ByteArray): JSONObject {
            // Reject deep hostile JSON before entering the platform's recursive decoder.
            var depth = 0
            var quoted = false
            var escaped = false
            for (byte in bytes) {
                val c = byte.toInt().toChar()
                if (quoted) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                } else when (c) {
                    '"' -> quoted = true
                    '{', '[' -> { depth++; valid(depth <= 16) }
                    '}', ']' -> { depth--; if (depth < 0) refuse(ConfidentialVaultError.RestoreRequired) }
                }
            }
            if (depth != 0 || quoted) refuse(ConfidentialVaultError.RestoreRequired)
            val text = bytes.toString(Charsets.UTF_8)
            if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) refuse(ConfidentialVaultError.RestoreRequired)
            persistedSchema { JsonSyntax(text).check() }
            val parser = org.json.JSONTokener(text)
            val result = persistedSchema { parser.nextValue() }
            if (result !is JSONObject || parser.nextClean() != '\u0000') refuse(ConfidentialVaultError.RestoreRequired)
            return result
        }
    }
}

/** Immutable content-addressed blobs, with one atomic manifest as the only commit point.
 * No independent rollback anchor is claimed. Rust authenticates opaque record contents on restore.
 */
class AtomicConfidentialVaultStore(
    baseDir: File,
    val vaultId: String,
    private val checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread,
    private val writeObserver: (ConfidentialVaultWritePoint) -> Unit = {},
    private val teardownOnly: Boolean = false,
) {
    val vaultDir: File
    private val disk: VaultDisk
    private val manifestFile: File
    @Volatile private var closed = false
    init {
        ConfidentialVaultNamespace.validateId(vaultId)
        VaultDisk.rejectLink(baseDir)
        val root = File(baseDir, ConfidentialVaultNamespace.DIRECTORY_NAME)
        VaultDisk.rejectLink(root)
        vaultDir = File(root, vaultId)
        disk = VaultDisk(vaultDir, checkNotMainThread)
        manifestFile = File(vaultDir, "manifest.json")
        disk.exclusive {
            if (teardownOnly) return@exclusive
            disk.requireUsable()
            VaultDisk.rejectLink(manifestFile)
            if (!manifestFile.exists()) {
                if (files().any { it.name.endsWith(".blob") }) refuse(ConfidentialVaultError.RestoreRequired)
                VaultDisk.atomic(manifestFile, emptyManifest().toString().toByteArray(Charsets.UTF_8))
            }
            val manifest = readManifest()
            gc(manifest)
        }
    }
    companion object {
        private val activeRestoreLeases = ConcurrentHashMap.newKeySet<String>()
        private fun fields(json: JSONObject, vararg names: String) {
            valid(json.keys().asSequence().toSet() == names.toSet())
        }
        private fun number(json: JSONObject, key: String): ULong {
            val text = json.get(key)
            valid(text is String && Regex("^(0|[1-9][0-9]{0,19})$").matches(text))
            return (text as String).toULongOrNull() ?: refuse(ConfidentialVaultError.InvalidInput)
        }
        private fun scope(json: JSONObject): ConfidentialRoomScope {
            fields(json, "owner", "org", "membership", "publicKey", "device", "room")
            return ConfidentialRoomScope(json.vaultString("owner"), json.vaultString("org"), json.vaultString("membership"),
                json.vaultString("publicKey"), json.vaultString("device"), json.vaultString("room")).also { it.validate() }
        }
        private fun checkRef(json: JSONObject, cap: Int, exact: Boolean = false) {
            fields(json, "digest", "size")
            validateDigest(json.vaultString("digest"))
            val size = json.get("size")
            valid(size is Int || size is Long)
            capacity(json.getLong("size") in 0..cap.toLong())
            if (exact) valid(json.getLong("size") == cap.toLong())
        }
        private fun validateSendsJson(array: JSONArray) {
            capacity(array.length() <= MAX_PENDING_SENDS_COUNT)
            val ids = HashSet<String>()
            var total = 0L
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                fields(item, "id", "body")
                val id = item.vaultString("id").also(ConfidentialVaultNamespace::validateId)
                valid(ids.add(id))
                checkRef(item.getJSONObject("body"), MAX_PENDING_SEND_ITEM_BYTES)
                total += item.getJSONObject("body").getLong("size")
                capacity(total <= MAX_PENDING_SENDS_TOTAL_BYTES)
            }
        }
        private fun welcome(json: JSONObject?): ConfidentialWelcomeBinding? = json?.let {
            fields(it, "epoch", "sequence", "id", "digest")
            ConfidentialVaultNamespace.validateId(it.vaultString("id")); validateDigest(it.vaultString("digest"))
            ConfidentialWelcomeBinding(number(it, "epoch"), number(it, "sequence"), it.vaultString("id"), it.vaultString("digest"))
        }
        private fun validateRoom(room: JSONObject) {
            fields(room, "scope", "generation", "marksGeneration", "epoch", "cursor", "checkpoint", "marks", "sends", "welcome")
            scope(room.getJSONObject("scope"))
            valid(number(room, "generation") > 0u && number(room, "marksGeneration") > 0u)
            number(room, "epoch"); number(room, "cursor")
            checkRef(room.getJSONObject("checkpoint"), MAX_KRH1_BYTES)
            checkRef(room.getJSONObject("marks"), MAX_ROOM_MARKS_BYTES)
            validateSendsJson(room.getJSONArray("sends"))
            valid(room.isNull("welcome") || room.get("welcome") is JSONObject)
            welcome(room.optJSONObject("welcome"))
        }
        private fun validateManifest(manifest: JSONObject) {
            fields(manifest, "version", "device", "rooms", "pins"); valid(manifest.get("version") == 1)
            manifest.optJSONObject("device")?.let { device ->
                fields(device, "host", "native", "checkpoint", "http", "kmve")
                valid(number(device, "host") > 0u && number(device, "host") >= number(device, "native"))
                checkRef(device.getJSONObject("checkpoint"), MAX_DEVICE_CHECKPOINT_BYTES)
                checkRef(device.getJSONObject("http"), MAX_DEVICE_HTTP_RECORD_BYTES)
                device.optJSONObject("kmve")?.let { checkRef(it, MAX_KMVE1_BYTES) }
                valid(device.isNull("kmve") || device.get("kmve") is JSONObject)
            }
            valid(manifest.isNull("device") || manifest.get("device") is JSONObject)
            val rooms = manifest.getJSONArray("rooms"); val pins = manifest.getJSONArray("pins")
            capacity(rooms.length() <= MAX_ROOMS && pins.length() <= MAX_PINS)
            val ids = HashSet<String>()
            for (i in 0 until rooms.length()) {
                val room = rooms.getJSONObject(i); validateRoom(room)
                valid(ids.add(scope(room.getJSONObject("scope")).roomId))
            }
            val pinIds = HashSet<String>()
            for (i in 0 until pins.length()) {
                val entry = pins.getJSONObject(i); fields(entry, "id", "pin", "committedRoom")
                validateDigest(entry.vaultString("id")); valid(pinIds.add(entry.vaultString("id")))
                val pin = entry.getJSONObject("pin")
                fields(pin, "scope", "expected", "generation", "cursor", "checkpointDigest", "receipts", "history", "stop")
                scope(pin.getJSONObject("scope")); nextGeneration(number(pin, "expected"), number(pin, "generation"))
                number(pin, "cursor"); validateDigest(pin.vaultString("checkpointDigest"))
                checkRef(pin.getJSONObject("history"), MAX_HISTORY_BYTES)
                valid(pin.isNull("stop") || pin.get("stop") is JSONObject)
                pin.optJSONObject("stop")?.let { checkRef(it, EXACT_KRS1_BYTES, true) }
                val receipts = pin.getJSONArray("receipts"); capacity(receipts.length() <= 200)
                val receiptIds = HashSet<String>(); val sequences = HashSet<ULong>()
                for (j in 0 until receipts.length()) {
                    val receipt = receipts.getJSONObject(j); fields(receipt, "sequence", "id", "digest")
                    validateReceipt(receipt.vaultString("id"), number(receipt, "sequence"), receipt.vaultString("digest"))
                    valid(number(receipt, "sequence") <= number(pin, "cursor") && receiptIds.add(receipt.vaultString("id")) &&
                        sequences.add(number(receipt, "sequence")))
                }
                valid(entry.vaultString("id") == pinIdentity(pin))
                valid(entry.isNull("committedRoom") || entry.get("committedRoom") is JSONObject)
                entry.optJSONObject("committedRoom")?.let { room ->
                    validateRoom(room)
                    valid(scope(room.getJSONObject("scope")) == scope(pin.getJSONObject("scope")) &&
                        number(room, "generation") == number(pin, "generation") && number(room, "cursor") == number(pin, "cursor") &&
                        room.getJSONObject("checkpoint").vaultString("digest") == pin.vaultString("checkpointDigest"))
                }
            }
        }
        private fun pinIdentity(pin: JSONObject): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                // Every field has a big-endian u32 byte length, including list framing and absence.
                fun field(value: String) {
                    val encoded = value.toByteArray(Charsets.UTF_8)
                    out.writeInt(encoded.size); out.write(encoded)
                }
                val scope = scope(pin.getJSONObject("scope"))
                listOf(scope.ownerId, scope.orgId, scope.membershipId, scope.devicePublicKey,
                    scope.deviceId, scope.roomId).forEach(::field)
                field(number(pin, "expected").toString()); field(number(pin, "generation").toString())
                field(pin.vaultString("checkpointDigest")); field(number(pin, "cursor").toString())
                val receipts = pin.getJSONArray("receipts")
                field(receipts.length().toString())
                for (i in 0 until receipts.length()) {
                    val receipt = receipts.getJSONObject(i)
                    field(number(receipt, "sequence").toString())
                    field(receipt.vaultString("id")); field(receipt.vaultString("digest"))
                }
                field(pin.getJSONObject("history").vaultString("digest"))
                field(pin.optJSONObject("stop")?.vaultString("digest") ?: "")
            }
            return sha256(bytes.toByteArray())
        }
        internal fun readPersistedManifest(file: File): JSONObject {
            val json = VaultDisk.json(VaultDisk.read(file, MANIFEST_MAX_BYTES))
            return persistedSchema { json.also(::validateManifest) }
        }
        private const val MANIFEST_MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_ROOMS = 1024
        private const val MAX_PINS = 1024
        private const val MAX_HISTORY_BYTES = 1_048_576 + 32
        fun fromContext(context: Context, vaultId: String): AtomicConfidentialVaultStore {
            VaultDisk.checkNotMainThread()
            val base = try { context.noBackupFilesDir.canonicalFile }
            catch (_: IOException) { refuse(ConfidentialVaultError.HostStorageUnavailable) }
            return AtomicConfidentialVaultStore(base, vaultId)
        }
        /** Opens only the destruction path; a persistent tombstone never permits reads or CAS. */
        fun forTeardown(baseDir: File, vaultId: String,
            checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread): AtomicConfidentialVaultStore =
            AtomicConfidentialVaultStore(baseDir, vaultId, checkNotMainThread, teardownOnly = true)
    }
    private fun emptyManifest() = JSONObject().put("version", 1).put("device", JSONObject.NULL)
        .put("rooms", JSONArray()).put("pins", JSONArray())
    private fun files(): List<File> = vaultDir.listFiles()?.toList() ?: refuse(ConfidentialVaultError.HostStorageUnavailable)
    private fun <T> access(block: (JSONObject) -> T): T = disk.exclusive {
        if (closed) refuse(ConfidentialVaultError.Quarantined)
        if (teardownOnly) refuse(ConfidentialVaultError.TeardownIncomplete)
        disk.requireUsable()
        block(readManifest())
    }

    private fun putNumber(json: JSONObject, key: String, value: ULong): JSONObject = json.put(key, value.toString())
    private fun scopeJson(scope: ConfidentialRoomScope): JSONObject = JSONObject()
        .put("owner", scope.ownerId).put("org", scope.orgId).put("membership", scope.membershipId)
        .put("publicKey", scope.devicePublicKey).put("device", scope.deviceId).put("room", scope.roomId)

    private fun ref(bytes: ConfidentialBytes): JSONObject = JSONObject().put("digest", bytes.digest()).put("size", bytes.size)

    private fun blob(ref: JSONObject, cap: Int, initialCheckpoint: Boolean? = null): ConfidentialBytes {
        checkRef(ref, cap)
        val file = File(vaultDir, ref.vaultString("digest") + ".blob").also(VaultDisk::rejectLink)
        if (!file.exists()) refuse(ConfidentialVaultError.RestoreRequired)
        if (initialCheckpoint != null) {
            VaultDisk.rejectLink(file)
            FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
                capacity(channel.size() in 0..cap.toLong())
                val header = ByteBuffer.allocate(minOf(16, channel.size().toInt()))
                while (header.hasRemaining()) if (channel.read(header) < 0) refuse(ConfidentialVaultError.RestoreRequired)
                try {
                    checkpointLength(channel.size().toInt(), initialCheckpoint) { magic, offset ->
                        header.capacity() >= offset + magic.length && magic.indices.all { header[it + offset] == magic[it].code.toByte() }
                    }
                } catch (e: ConfidentialVaultException) {
                    if (e.error == ConfidentialVaultError.InvalidInput) refuse(ConfidentialVaultError.RestoreRequired)
                    throw e
                }
            }
        }
        val bytes = VaultDisk.read(file, cap)
        if (bytes.size.toLong() != ref.getLong("size") || sha256(bytes) != ref.vaultString("digest"))
            refuse(ConfidentialVaultError.RestoreRequired)
        return ConfidentialBytes(bytes)
    }
    private fun writeBlob(bytes: ConfidentialBytes) {
        val file = File(vaultDir, bytes.digest() + ".blob")
        VaultDisk.rejectLink(file)
        if (file.exists()) {
            // A digest-named corrupt file must never be treated as an already durable write.
            val existing = try { VaultDisk.read(file, bytes.size) } catch (e: ConfidentialVaultException) {
                if (e.error == ConfidentialVaultError.Capacity) refuse(ConfidentialVaultError.RestoreRequired)
                throw e
            }
            if (sha256(existing) != bytes.digest()) refuse(ConfidentialVaultError.RestoreRequired)
        } else VaultDisk.atomic(file, bytes.copyBytes())
    }
    private fun checkSends(items: ConfidentialList<ConfidentialPendingSend>) {
        capacity(items.size <= MAX_PENDING_SENDS_COUNT)
        var total = 0L
        val ids = HashSet<String>()
        for (item in items) {
            ConfidentialVaultNamespace.validateId(item.id); valid(ids.add(item.id))
            capacity(item.ciphertext.size <= MAX_PENDING_SEND_ITEM_BYTES)
            total += item.ciphertext.size
            capacity(total <= MAX_PENDING_SENDS_TOTAL_BYTES)
        }
    }
    private fun sendsJson(items: ConfidentialList<ConfidentialPendingSend>) = JSONArray().apply {
        items.forEach { put(JSONObject().put("id", it.id).put("body", ref(it.ciphertext))) }
    }

    private fun checkDeviceBlobs(checkpoint: ConfidentialBytes, httpRecord: ConfidentialBytes, kmve1: ConfidentialBytes?) {
        capacity(checkpoint.size <= MAX_DEVICE_CHECKPOINT_BYTES && httpRecord.size <= MAX_DEVICE_HTTP_RECORD_BYTES)
        kmve1?.let { capacity(it.size <= MAX_KMVE1_BYTES) }
    }
    private fun checkDevice(req: ConfidentialDeviceCasRequest) {
        checkDeviceBlobs(req.checkpoint, req.httpRecord, req.kmve1)
        nextGeneration(req.expectedHostGen, req.newHostGen)
        valid(req.newNativeGen == req.expectedDeviceNativeGen ||
            (req.expectedDeviceNativeGen != ULong.MAX_VALUE && req.newNativeGen == req.expectedDeviceNativeGen + 1u))
        valid(req.newHostGen >= req.newNativeGen)
    }
    private fun checkRestoreDevice(req: ConfidentialDeviceRestoreRequest) {
        checkDeviceBlobs(req.checkpoint, req.httpRecord, req.kmve1)
        valid(req.checkpoint.size > 0 && req.httpRecord.size > 0)
        valid(req.nativeGen >= 1uL)
        valid(req.hostGen >= req.nativeGen)
    }
    private fun checkpointCap(bytes: ConfidentialBytes, initial: Boolean = false) {
        checkpointLength(bytes.size, initial) { magic, offset -> bytes.startsWith(magic, offset) }
    }
    private fun checkpointLength(size: Int, initial: Boolean, starts: (String, Int) -> Boolean) {
        capacity(size <= MAX_KRH1_BYTES)
        valid(size >= 4)
        when {
            starts("KRS1", 0) -> valid(!initial && size == EXACT_KRS1_BYTES)
            starts("KRI1", 0) -> { capacity(size <= MAX_KRI1_BYTES); valid(initial) }
            starts("KDR1", 0) -> { capacity(size <= MAX_KDR1_BYTES); valid(!initial) }
            starts("KRH1", 0) -> {
                valid(size >= 16 && starts(if (initial) "KRI1" else "KDR1", 12))
                capacity(size - 12 <= if (initial) MAX_KRI1_BYTES else MAX_KDR1_BYTES)
            }
            else -> refuse(ConfidentialVaultError.InvalidInput)
        }
    }
    private fun checkRoom(req: ConfidentialRoomCasRequest, initial: Boolean) {
        req.scope.validate()
        checkpointCap(req.checkpoint, initial)
        capacity(req.marks.size <= MAX_ROOM_MARKS_BYTES)
        nextGeneration(req.expectedRoomGen, req.roomGen)
        nextGeneration(req.expectedMarksGen, req.marksGen)
        if (initial) valid(req.expectedRoomGen == 0uL && req.roomGen == 1uL)
        checkSends(req.pendingSends)
        req.historyPin?.let { checkPin(it); valid(it.scope == req.scope && it.expectedGeneration == req.expectedRoomGen &&
            it.generation == req.roomGen && it.checkpointSha256 == req.checkpoint.digest() && it.cursor == req.cursor) }
    }
    private fun deviceJson(req: ConfidentialDeviceCasRequest, previous: JSONObject?): JSONObject =
        putNumber(putNumber(JSONObject(), "host", req.newHostGen), "native", req.newNativeGen)
            .put("checkpoint", ref(req.checkpoint)).put("http", ref(req.httpRecord))
            .put("kmve", req.kmve1?.let(::ref) ?: previous?.opt("kmve") ?: JSONObject.NULL)
    private fun checkDeviceExpected(manifest: JSONObject, req: ConfidentialDeviceCasRequest) {
        val old = manifest.optJSONObject("device")
        conflict(req.expectedHostGen == (old?.let { number(it, "host") } ?: 0uL) &&
            req.expectedDeviceNativeGen == (old?.let { number(it, "native") } ?: 0uL))
    }
    private fun welcomeJson(welcome: ConfidentialWelcomeBinding?): Any = welcome?.let {
        putNumber(putNumber(JSONObject(), "epoch", it.epoch), "sequence", it.sequence)
            .put("id", it.envelopeId).put("digest", it.digest)
    } ?: JSONObject.NULL

    private fun roomJson(req: ConfidentialRoomCasRequest, binding: ConfidentialWelcomeBinding?): JSONObject =
        putNumber(putNumber(putNumber(putNumber(JSONObject().put("scope", scopeJson(req.scope)), "generation", req.roomGen),
            "marksGeneration", req.marksGen), "epoch", req.epoch), "cursor", req.cursor)
            .put("checkpoint", ref(req.checkpoint)).put("marks", ref(req.marks))
            .put("sends", sendsJson(req.pendingSends)).put("welcome", welcomeJson(binding))
    private fun roomAt(manifest: JSONObject, roomId: String): JSONObject? {
        val rooms = manifest.getJSONArray("rooms")
        return (0 until rooms.length()).map { rooms.getJSONObject(it) }
            .firstOrNull { it.getJSONObject("scope").vaultString("room") == roomId }
    }
    private fun checkRoomExpected(manifest: JSONObject, req: ConfidentialRoomCasRequest, initial: Boolean) {
        val previous = roomAt(manifest, req.scope.roomId)
        if (initial) conflict(previous == null) else conflict(previous != null)
        conflict(req.expectedRoomGen == (previous?.let { number(it, "generation") } ?: 0uL) &&
            req.expectedMarksGen == (previous?.let { number(it, "marksGeneration") } ?: 0uL))
        previous?.let {
            conflict(scope(it.getJSONObject("scope")) == req.scope)
            valid(req.epoch >= number(it, "epoch") && req.cursor >= number(it, "cursor"))
        }
    }
    private fun setRoom(manifest: JSONObject, room: JSONObject) {
        val rooms = manifest.getJSONArray("rooms")
        val id = scope(room.getJSONObject("scope")).roomId
        for (i in 0 until rooms.length()) if (scope(rooms.getJSONObject(i).getJSONObject("scope")).roomId == id) {
            rooms.put(i, room); return
        }
        capacity(rooms.length() < MAX_ROOMS); rooms.put(room)
    }
    private fun deviceAck(device: JSONObject) = ConfidentialDeviceAck(number(device, "host"), number(device, "native"),
        device.getJSONObject("checkpoint").vaultString("digest"), device.getJSONObject("http").vaultString("digest"))
    private fun ack(room: JSONObject, device: JSONObject? = null): ConfidentialCasAck {
        val sends = room.getJSONArray("sends")
        return ConfidentialCasAck(number(room, "generation"), number(room, "marksGeneration"),
            room.getJSONObject("checkpoint").vaultString("digest"), room.getJSONObject("marks").vaultString("digest"),
            ConfidentialList((0 until sends.length()).map { sends.getJSONObject(it).let { item ->
                ConfidentialPendingDigest(item.vaultString("id"), item.getJSONObject("body").vaultString("digest")) } }),
            device?.let(::deviceAck))
    }
    private fun commit(manifest: JSONObject, blobs: List<ConfidentialBytes>, authority: ConfidentialAuthorityToken) {
        authority.requireCurrent()
        validateManifest(manifest)
        val encoded = manifest.toString().toByteArray(Charsets.UTF_8)
        capacity(encoded.size <= MANIFEST_MAX_BYTES)
        val existing = files().map { it.name }.toSet()
        var renamed = false
        var temp: File? = null
        try {
            blobs.forEach(::writeBlob)
            writeObserver(ConfidentialVaultWritePoint.BlobsDurable)
            temp = VaultDisk.writeTemp(manifestFile, encoded)
            writeObserver(ConfidentialVaultWritePoint.BeforeManifestRename)
            authority.requireCurrent()
            VaultDisk.promote(temp, manifestFile)
            renamed = true
            VaultDisk.syncDirectory(vaultDir)
            writeObserver(ConfidentialVaultWritePoint.AfterManifestRename)
            if (!authority.isCurrent()) refuse(ConfidentialVaultError.CommittedDuringAbort)
        } catch (e: Exception) {
            if (renamed) {
                if (e is ConfidentialVaultException && e.error == ConfidentialVaultError.CommittedDuringAbort) throw e
                refuse(ConfidentialVaultError.CommittedDuringAbort)
            }
            // Cooperative abort is a zero-mutation refusal; crashes leave safe startup orphans.
            if (e is ConfidentialVaultException && e.error == ConfidentialVaultError.Cancelled) {
                files().filter { it.name !in existing && (it.name.endsWith(".blob") || it.name.contains(".tmp.")) }
                    .forEach(VaultDisk::delete)
                VaultDisk.syncDirectory(vaultDir)
            }
            throw e
        } finally { temp?.let { Files.deleteIfExists(it.toPath()) } }
        // GC is cleanup, never part of whether a committed transaction is acknowledged.
        try { gc(manifest) } catch (_: Exception) { /* Retry at startup; never misreport a durable commit. */ }
        if (!authority.isCurrent()) refuse(ConfidentialVaultError.CommittedDuringAbort)
    }
    fun compareAndSwapDevice(req: ConfidentialDeviceCasRequest, authority: ConfidentialAuthorityToken): ConfidentialDeviceAck {
        checkNotMainThread(); checkDevice(req); authority.requireCurrent()
        return access { manifest ->
            authority.requireCurrent(); checkDeviceExpected(manifest, req)
            val device = deviceJson(req, manifest.optJSONObject("device"))
            manifest.put("device", device)
            commit(manifest, listOfNotNull(req.checkpoint, req.httpRecord, req.kmve1), authority)
            deviceAck(device)
        }
    }
    private val restoreLeaseKey: String get() = vaultDir.absoluteFile.normalize().path

    /** Acquires an exclusive process-wide restore lease for this vault; returns false if another restore is active. */
    fun tryAcquireRestoreLease(): Boolean = activeRestoreLeases.add(restoreLeaseKey)

    /** Releases the process-wide restore lease for this vault. */
    fun releaseRestoreLease() {
        activeRestoreLeases.remove(restoreLeaseKey)
    }

    /** Read-only check that the vault contains no device, rooms, or pins (for DEC-4 restore preflight). */
    fun isEmpty(): Boolean = access { manifest ->
        manifest.isNull("device") &&
            manifest.getJSONArray("rooms").length() == 0 &&
            manifest.getJSONArray("pins").length() == 0
    }

    /** Validates restore-device blob bounds and generations without mutating disk. */
    fun validateRestoreDeviceRequest(req: ConfidentialDeviceRestoreRequest) {
        checkRestoreDevice(req)
    }

    /**
     * Atomically restores a previously authenticated device record into an empty vault, preserving
     * [ConfidentialDeviceRestoreRequest.hostGen] and [ConfidentialDeviceRestoreRequest.nativeGen] verbatim.
     */
    fun restoreDevice(req: ConfidentialDeviceRestoreRequest, authority: ConfidentialAuthorityToken): ConfidentialDeviceAck {
        checkNotMainThread(); checkRestoreDevice(req); authority.requireCurrent()
        return access { manifest ->
            authority.requireCurrent()
            conflict(
                manifest.isNull("device") &&
                    manifest.getJSONArray("rooms").length() == 0 &&
                    manifest.getJSONArray("pins").length() == 0
            )
            val device = putNumber(putNumber(JSONObject(), "host", req.hostGen), "native", req.nativeGen)
                .put("checkpoint", ref(req.checkpoint))
                .put("http", ref(req.httpRecord))
                .put("kmve", req.kmve1?.let(::ref) ?: JSONObject.NULL)
            manifest.put("device", device)
            commit(manifest, listOfNotNull(req.checkpoint, req.httpRecord, req.kmve1), authority)
            deviceAck(device)
        }
    }
    fun compareAndSwapInitialRoom(req: ConfidentialInitialRoomCasRequest, authority: ConfidentialAuthorityToken): ConfidentialCasOutcome {
        checkNotMainThread(); checkDevice(req.device); checkRoom(req.room, true)
        valid(req.scope == req.room.scope && req.room.historyPin == null)
        req.welcome?.let { ConfidentialVaultNamespace.validateId(it.envelopeId); validateDigest(it.digest)
            valid(it.epoch == req.room.epoch && it.sequence <= req.room.cursor) }
        authority.requireCurrent()
        return access { manifest ->
            authority.requireCurrent(); checkDeviceExpected(manifest, req.device); checkRoomExpected(manifest, req.room, true)
            val device = deviceJson(req.device, manifest.optJSONObject("device"))
            val room = roomJson(req.room, req.welcome)
            manifest.put("device", device); setRoom(manifest, room)
            commit(manifest, listOfNotNull(req.device.checkpoint, req.device.httpRecord, req.device.kmve1, req.room.checkpoint, req.room.marks) + req.room.pendingSends.map { it.ciphertext }, authority)
            ConfidentialCasOutcome.Committed(ack(room, device))
        }
    }
    fun compareAndSwapRoom(req: ConfidentialRoomCasRequest, authority: ConfidentialAuthorityToken): ConfidentialCasOutcome {
        checkNotMainThread(); checkRoom(req, false); authority.requireCurrent()
        return access { manifest ->
            authority.requireCurrent(); checkRoomExpected(manifest, req, false)
            val previous = roomAt(manifest, req.scope.roomId)!!
            val room = roomJson(req, welcome(previous.optJSONObject("welcome")))
            req.historyPin?.let { pin ->
                val entry = pinEntry(manifest, pin) ?: refuse(ConfidentialVaultError.HostStorageConflict)
                conflict(entry.isNull("committedRoom"))
                // Recheck the durable history bytes immediately before adopting the obligation.
                readPin(entry.getJSONObject("pin"))
                entry.put("committedRoom", room)
            }
            val pins = manifest.getJSONArray("pins")
            val retained = JSONArray()
            for (i in 0 until pins.length()) {
                val entry = pins.getJSONObject(i)
                val pin = entry.getJSONObject("pin")
                val superseded = scope(pin.getJSONObject("scope")) == req.scope &&
                    entry.isNull("committedRoom") && number(pin, "expected") <= req.expectedRoomGen
                if (!superseded) retained.put(entry)
            }
            manifest.put("pins", retained); setRoom(manifest, room)
            commit(manifest, listOf(req.checkpoint, req.marks) + req.pendingSends.map { it.ciphertext }, authority)
            ConfidentialCasOutcome.Committed(ack(room))
        }
    }

    private fun checkPin(pin: ConfidentialHistoryPin) {
        pin.scope.validate(); nextGeneration(pin.expectedGeneration, pin.generation); validateDigest(pin.checkpointSha256)
        capacity(pin.sealedHistory.size <= MAX_HISTORY_BYTES && pin.receipts.size <= 200)
        pin.roomStop?.let { valid(it.size == EXACT_KRS1_BYTES && it.startsWith("KRS1")) }
        val ids = HashSet<String>()
        val sequences = HashSet<ULong>()
        pin.receipts.forEach { validateReceipt(it.receiptId, it.sequence, it.digest)
            valid(it.sequence <= pin.cursor && ids.add(it.receiptId) && sequences.add(it.sequence)) }
    }
    private fun pinJson(pin: ConfidentialHistoryPin): JSONObject =
        putNumber(putNumber(putNumber(JSONObject().put("scope", scopeJson(pin.scope)), "expected", pin.expectedGeneration),
            "generation", pin.generation), "cursor", pin.cursor).put("checkpointDigest", pin.checkpointSha256)
            .put("receipts", JSONArray().apply { pin.receipts.forEach { receipt ->
                put(putNumber(JSONObject(), "sequence", receipt.sequence).put("id", receipt.receiptId).put("digest", receipt.digest)) } })
            .put("history", ref(pin.sealedHistory)).put("stop", pin.roomStop?.let(::ref) ?: JSONObject.NULL)

    private fun pinEntry(manifest: JSONObject, pin: ConfidentialHistoryPin): JSONObject? {
        val identity = pinIdentity(pinJson(pin))
        val pins = manifest.getJSONArray("pins")
        return (0 until pins.length()).map { pins.getJSONObject(it) }.firstOrNull { it.vaultString("id") == identity }
    }
    fun pinHistory(pin: ConfidentialHistoryPin, authority: ConfidentialAuthorityToken) {
        checkNotMainThread(); checkPin(pin); authority.requireCurrent()
        access { manifest ->
            authority.requireCurrent()
            val existing = pinEntry(manifest, pin)
            if (existing != null) { readPin(existing.getJSONObject("pin")); return@access }
            val room = roomAt(manifest, pin.scope.roomId) ?: refuse(ConfidentialVaultError.HostStorageConflict)
            conflict(scope(room.getJSONObject("scope")) == pin.scope && number(room, "generation") == pin.expectedGeneration)
            val pins = manifest.getJSONArray("pins"); capacity(pins.length() < MAX_PINS)
            val encoded = pinJson(pin)
            pins.put(JSONObject().put("id", pinIdentity(encoded)).put("pin", encoded).put("committedRoom", JSONObject.NULL))
            commit(manifest, listOfNotNull(pin.sealedHistory, pin.roomStop), authority)
        }
    }
    private fun verifyPin(manifest: JSONObject, pin: ConfidentialHistoryPin, acknowledgement: ConfidentialCasAck): Boolean {
        val entry = pinEntry(manifest, pin) ?: return false
        val committed = entry.optJSONObject("committedRoom") ?: return false
        if (ack(committed) != acknowledgement.copy(device = null) || acknowledgement.device != null) return false
        if (number(committed, "generation") != pin.generation || number(committed, "cursor") != pin.cursor ||
            committed.getJSONObject("checkpoint").vaultString("digest") != pin.checkpointSha256) return false
        readPin(entry.getJSONObject("pin")); readRoom(committed)
        return true
    }
    fun verifyHistoryPin(pin: ConfidentialHistoryPin, ack: ConfidentialCasAck, authority: ConfidentialAuthorityToken): Boolean {
        checkNotMainThread(); checkPin(pin); authority.requireCurrent()
        return access { manifest -> val verified = verifyPin(manifest, pin, ack); authority.requireCurrent(); verified }
    }
    /** Visible page persistence is a separate host obligation, evidenced by exact receipt bindings. */
    fun retireHistoryPin(pin: ConfidentialHistoryPin, ack: ConfidentialCasAck, visibleCursor: ULong,
        visibleReceipts: ConfidentialList<ConfidentialHistoryReceipt>, authority: ConfidentialAuthorityToken) {
        checkNotMainThread(); checkPin(pin); authority.requireCurrent()
        access { manifest ->
            conflict(verifyPin(manifest, pin, ack))
            conflict(visibleCursor >= pin.cursor && pin.receipts.all { it in visibleReceipts })
            removePin(manifest, pin); commit(manifest, emptyList(), authority)
        }
    }
    fun discardUncommittedHistoryPin(pin: ConfidentialHistoryPin, authority: ConfidentialAuthorityToken) {
        checkNotMainThread(); checkPin(pin); authority.requireCurrent()
        access { manifest ->
            val entry = pinEntry(manifest, pin) ?: return@access
            conflict(entry.isNull("committedRoom")); removePin(manifest, pin); commit(manifest, emptyList(), authority)
        }
    }
    private fun removePin(manifest: JSONObject, pin: ConfidentialHistoryPin) {
        val pins = manifest.getJSONArray("pins"); val id = pinIdentity(pinJson(pin))
        manifest.put("pins", JSONArray().apply { for (i in 0 until pins.length())
            if (pins.getJSONObject(i).vaultString("id") != id) put(pins.getJSONObject(i)) })
    }
    fun pendingHistoryPins(): ConfidentialList<ConfidentialHistoryPin> =
        ConfidentialList(pendingHistoryPinRecords().map { it.pin })
    fun pendingHistoryPinRecords(): List<ConfidentialPendingHistoryPin> = access { manifest ->
        val pins = manifest.getJSONArray("pins")
        ConfidentialList((0 until pins.length()).map { index ->
            val entry = pins.getJSONObject(index)
            val committed = entry.optJSONObject("committedRoom")
            committed?.let(::readRoom)
            ConfidentialPendingHistoryPin(readPin(entry.getJSONObject("pin")), committed?.let { ack(it) })
        })
    }
    fun loadSnapshot(): ConfidentialVaultSnapshot = access { manifest ->
        val rooms = manifest.getJSONArray("rooms"); val pins = manifest.getJSONArray("pins")
        // Verify even historical checkpoints retained by committed pins before returning anything.
        for (i in 0 until pins.length()) pins.getJSONObject(i).optJSONObject("committedRoom")?.let(::readRoom)
        ConfidentialVaultSnapshot(manifest.optJSONObject("device")?.let { device ->
            ConfidentialDeviceRecord(number(device, "host"), number(device, "native"),
                blob(device.getJSONObject("checkpoint"), MAX_DEVICE_CHECKPOINT_BYTES),
                blob(device.getJSONObject("http"), MAX_DEVICE_HTTP_RECORD_BYTES),
                device.optJSONObject("kmve")?.let { blob(it, MAX_KMVE1_BYTES) }) },
            ConfidentialList((0 until rooms.length()).map { readRoom(rooms.getJSONObject(it)) }),
            ConfidentialList((0 until pins.length()).map { readPin(pins.getJSONObject(it).getJSONObject("pin")) }))
    }
    private fun readRoom(room: JSONObject): ConfidentialRoomRecord {
        val sends = room.getJSONArray("sends")
        val checkpoint = blob(room.getJSONObject("checkpoint"), MAX_KRH1_BYTES, number(room, "generation") == 1uL)
        checkpointCap(checkpoint, number(room, "generation") == 1uL)
        return ConfidentialRoomRecord(scope(room.getJSONObject("scope")), number(room, "generation"),
            number(room, "marksGeneration"), number(room, "epoch"), number(room, "cursor"), checkpoint,
            blob(room.getJSONObject("marks"), MAX_ROOM_MARKS_BYTES),
            ConfidentialList((0 until sends.length()).map { sends.getJSONObject(it).let { item ->
                ConfidentialPendingSend(item.vaultString("id"), blob(item.getJSONObject("body"), MAX_PENDING_SEND_ITEM_BYTES)) } }),
            welcome(room.optJSONObject("welcome")))
    }
    private fun readPin(pin: JSONObject): ConfidentialHistoryPin {
        val receipts = pin.getJSONArray("receipts")
        return ConfidentialHistoryPin(scope(pin.getJSONObject("scope")), number(pin, "expected"), number(pin, "generation"),
            pin.vaultString("checkpointDigest"), number(pin, "cursor"),
            ConfidentialList((0 until receipts.length()).map { receipts.getJSONObject(it).let { receipt ->
                ConfidentialHistoryReceipt(number(receipt, "sequence"), receipt.vaultString("id"), receipt.vaultString("digest")) } }),
            blob(pin.getJSONObject("history"), MAX_HISTORY_BYTES), pin.optJSONObject("stop")?.let { blob(it, EXACT_KRS1_BYTES) })
            .also { persistedSchema { checkPin(it) } }
    }

    private fun readManifest(): JSONObject {
        if (!manifestFile.exists()) refuse(ConfidentialVaultError.RestoreRequired)
        return readPersistedManifest(manifestFile)
    }
    private fun gc(manifest: JSONObject) {
        val referenced = HashSet<String>()
        fun collect(value: Any) {
            when (value) {
                is JSONObject -> {
                    if (value.has("digest") && value.has("size")) referenced.add(value.vaultString("digest") + ".blob")
                    if (value.has("checkpointDigest")) referenced.add(value.vaultString("checkpointDigest") + ".blob")
                    value.keys().forEach { collect(value.get(it)) }
                }
                is JSONArray -> for (i in 0 until value.length()) collect(value.get(i))
            }
        }
        collect(manifest)
        for (file in files()) {
            VaultDisk.rejectLink(file)
            if ((file.name.endsWith(".blob") && file.name !in referenced) || file.name.contains(".tmp.")) VaultDisk.delete(file)
        }
        VaultDisk.syncDirectory(vaultDir)
    }
    /** Caller closes native handles before entering; the storage lock drains in-flight callbacks. */
    fun teardownAndWipe(authority: ConfidentialAuthorityToken, custody: ConfidentialHostSecretCustody) {
        authority.invalidate()
        valid(custody.vaultId == vaultId && custody.vaultDir.absoluteFile.normalize() == vaultDir.absoluteFile.normalize())
        disk.exclusive {
            closed = true
            val tombstone = File(vaultDir, "tombstone")
            VaultDisk.rejectLink(tombstone)
            VaultDisk.atomic(tombstone, byteArrayOf(1))
            var failed = false
            try { custody.wipeLocked() } catch (_: Exception) { failed = true }
            fun remove(file: File) {
                // A malicious link is unlinked, never traversed, including broken links.
                if (Files.isSymbolicLink(file.toPath())) { Files.delete(file.toPath()); return }
                if (file.isDirectory) {
                    val children = file.listFiles() ?: throw IOException()
                    children.forEach { child -> try { remove(child) } catch (_: Exception) { failed = true } }
                }
                Files.deleteIfExists(file.toPath())
            }
            for (file in files()) if (file.name != "tombstone") {
                try { remove(file) } catch (_: Exception) { failed = true }
            }
            if (files().any { it.name != "tombstone" }) failed = true
            if (failed) refuse(ConfidentialVaultError.TeardownIncomplete)
            // The stable namespace lock lives outside this vault and is never unlinked.
            VaultDisk.syncDirectory(vaultDir)
            writeObserver(ConfidentialVaultWritePoint.BeforeTombstoneUnlink)
            VaultDisk.delete(tombstone)
            VaultDisk.syncDirectory(vaultDir)
            writeObserver(ConfidentialVaultWritePoint.AfterTombstoneUnlink)
            if (files().isNotEmpty()) {
                VaultDisk.atomic(tombstone, byteArrayOf(1))
                refuse(ConfidentialVaultError.TeardownIncomplete)
            }
        }
    }
}
