package io.kodera.android.client

import com.google.gson.JsonObject
import io.kodera.android.domain.TrustPolicy
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * The build-time switch of the Matrix session exchange (SRV-ADR-0027). Enabled together with durable
 * sign-out replay, so an exchanged session always has a revocation owner.
 */
object MatrixSessionExchangeSwitch {
    @JvmStatic val isCompiledOn: Boolean = true
}

/** An exchange URL Core advertised that passed the check; the URL is rebuilt from the checked host. */
class MatrixSessionExchangeEndpoint private constructor(val host: String) {
    val url: String get() = "https://$host$PATH"
    /** The homeserver's client-API origin: the exchange is served on it, and so is `/_matrix/client`. */
    val homeserverOrigin: String get() = "https://$host"
    val signOutUrl: String get() = "$url/sign-out"

    override fun equals(other: Any?): Boolean = other is MatrixSessionExchangeEndpoint && other.host == host
    override fun hashCode(): Int = host.hashCode()
    override fun toString(): String = "MatrixSessionExchangeEndpoint($host)"

    companion object {
        const val PATH = "/_kodera/matrix/session"

        /**
         * Null unless [raw] is exactly `https://{host}/_kodera/matrix/session`, where the host is [serverName] or
         * a DNS name under it: no port (`:443` included), user information, query, fragment, percent-encoding,
         * backslash, whitespace or other path. Runs before any network call.
         */
        fun validate(raw: String?, serverName: String): MatrixSessionExchangeEndpoint? {
            if (raw.isNullOrBlank() || raw.length > 512 || !raw.startsWith("https://")) return null
            if (raw.any { it.code !in 0x21..0x7E || it in "@?#%\\" }) return null
            val rest = raw.removePrefix("https://")
            val slash = rest.indexOf('/')
            if (slash <= 0 || rest.substring(slash) != PATH) return null
            val host = rest.substring(0, slash)
            val server = serverName.lowercase()
            if (host != host.lowercase() || !isDnsName(host) || !isDnsName(server)) return null
            if (host != server && !host.endsWith(".$server")) return null
            return MatrixSessionExchangeEndpoint(host)
        }

        private fun isDnsName(value: String): Boolean = value.length in 1..253 && value.split('.').let { labels ->
            labels.size >= 2 && labels.all { label ->
                label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }
        }
    }
}

/** What one exchange came to. Only [Unavailable] may lead to the interactive fallback, and only behind its gates. */
sealed interface MatrixExchangeOutcome {
    class Issued(val session: PersistedMatrixSession) : MatrixExchangeOutcome {
        override fun toString(): String = "Issued(<redacted>)"
    }
    /** A `3xx`, `404`, `405`, a second `409`, four consecutive `502`/`503`/`504`, or an answer outside the contract. */
    data object Unavailable : MatrixExchangeOutcome
    /** `400`, `413`, `415` or `431`: the service answered and refused the request itself. Never a fallback. */
    data object RequestRejected : MatrixExchangeOutcome
    /** `401` twice, or no fresh ID token: never a fallback, and never counted toward Core's repeated-`401` rule. */
    data object IdentityUnavailable : MatrixExchangeOutcome
    /** `403 access-ended`: terminal for this homeserver. */
    data object AccessEnded : MatrixExchangeOutcome
    /**
     * `429` after its bounded retries (its `Retry-After` is still kept as the endpoint's deadline), or a run of
     * retried answers that spent every attempt without four consecutive `502`–`504`. Never a fallback.
     */
    data object RateLimited : MatrixExchangeOutcome
    /** A `Retry-After` longer than the foreground wait is pending for this endpoint: nothing was sent. */
    data class Deferred(val notBeforeMillis: Long) : MatrixExchangeOutcome
    /**
     * Only for a caller that waits itself: the endpoint's deadline is recorded and nothing more was sent.
     * Wait [millis], outside any lock, then call again; the retry counts carry over.
     */
    data class Wait(val millis: Long) : MatrixExchangeOutcome
    /** The network failed through the back-off, alone or mixed with `502`–`504`. Not a fallback. */
    data class Transport(val reason: TransportFailure) : MatrixExchangeOutcome
    /** The endpoint's recorded state could not be read or written: no ID token was sent, and no fallback opens. */
    data object StorageUnavailable : MatrixExchangeOutcome
}

/** The exchange's recorded state could not be read (or is malformed) or could not be written. */
class MatrixExchangeStorageException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * One endpoint's exchange state that outlives a call, a client and the process: the `Retry-After` deadline,
 * the counts that bound the retries, and a terminal `access-ended`. Times are wall-clock milliseconds;
 * [recordedAtMillis] keeps a clock set back from stretching a deadline past its own length.
 * [serverErrors] counts consecutive `502`–`504` only; [failures] counts the run of network failures and
 * `502`–`504` together.
 */
data class MatrixExchangeHold(
    val notBeforeMillis: Long = 0L,
    val recordedAtMillis: Long = 0L,
    val serverErrors: Int = 0,
    val transportErrors: Int = 0,
    val conflicts: Int = 0,
    val rateLimited: Int = 0,
    val unauthorized: Int = 0,
    val attempts: Int = 0,
    val accessEnded: Boolean = false,
    val failures: Int = 0,
) {
    /** The whole wait as it was recorded. */
    val lengthMillis: Long get() = (notBeforeMillis - recordedAtMillis).coerceAtLeast(0L)

    /** How long the endpoint must still wait at [nowMillis]; zero when nothing is pending. */
    fun remainingMillis(nowMillis: Long): Long {
        if (notBeforeMillis <= recordedAtMillis) return 0L
        val remaining = notBeforeMillis - nowMillis
        val bounded = if (nowMillis < recordedAtMillis) minOf(remaining, notBeforeMillis - recordedAtMillis) else remaining
        return bounded.coerceAtLeast(0L)
    }

    internal fun encode(): String = listOf(FORMAT, notBeforeMillis, recordedAtMillis, serverErrors, transportErrors,
        conflicts, rateLimited, unauthorized, attempts, if (accessEnded) 1 else 0, failures).joinToString(";")

    internal companion object {
        private const val FORMAT = "v2"

        fun decode(text: String): MatrixExchangeHold? {
            val parts = text.trim().split(';')
            if (parts.size != 11 || parts[0] != FORMAT) return null
            val longs = parts.drop(1).map { it.toLongOrNull() ?: return null }
            if (longs.drop(2).any { it !in 0..Int.MAX_VALUE.toLong() } || longs[8] !in 0..1) return null
            return MatrixExchangeHold(longs[0], longs[1], longs[2].toInt(), longs[3].toInt(), longs[4].toInt(),
                longs[5].toInt(), longs[6].toInt(), longs[7].toInt(), longs[8] == 1L, longs[9].toInt())
        }
    }
}

/**
 * One homeserver account's terminal state, kept per realm account (issuer, subject, server name): its access
 * ended, and the removal of its stored session has not been confirmed yet.
 */
data class MatrixExchangeAccountState(val accessEnded: Boolean = false, val removalPending: Boolean = false) {
    val isEnded: Boolean get() = accessEnded || removalPending

    internal fun encode(): String = "a1;${if (accessEnded) 1 else 0};${if (removalPending) 1 else 0}"

    internal companion object {
        fun decode(text: String): MatrixExchangeAccountState? {
            val parts = text.trim().split(';')
            if (parts.size != 3 || parts[0] != "a1" || parts[1] !in setOf("0", "1") || parts[2] !in setOf("0", "1")) return null
            return MatrixExchangeAccountState(parts[1] == "1", parts[2] == "1")
        }
    }
}

/**
 * One realm session of a member, as the exchange store orders it: writes made under a session that has
 * retired are refused, and a retirement's clean-up never removes what a later session wrote.
 */
class MatrixExchangeScope internal constructor(val issuer: String, val subject: String, internal val epoch: Long) {
    override fun toString(): String = "MatrixExchangeScope(epoch=$epoch)"
}

/** The clean-up of retired realm sessions; it removes only what they (or earlier processes) recorded. */
fun interface MatrixExchangeRetirement {
    /**
     * Removes the retired records. False when any of them could not be listed or removed: they still read as
     * absent in this process, but another process would read them again, so the caller keeps the clean-up owed.
     */
    fun forget(): Boolean
}

/**
 * Where each realm account keeps its exchange state: per endpoint its [MatrixExchangeHold], per homeserver
 * its [MatrixExchangeAccountState], and per organisation the tenant slug last resolved for it. Records are
 * keyed by issuer and subject, so two members of one issuer never share one. Shared by every exchange
 * client of the process; the app's is file-backed, so the state survives the process being recreated.
 *
 * Reads throw [MatrixExchangeStorageException] when a record cannot be read or is malformed. Writes throw it
 * when the record could not be made durable; the store still honours the value for the rest of the process.
 */
interface MatrixSessionExchangeDeadlines {
    /** A new realm session of [subject] at [issuer]; its writes are refused once a retirement covers it. */
    fun beginSession(issuer: String, subject: String): MatrixExchangeScope

    /**
     * Synchronously retires every session of [issuer] begun so far: from now on their writes are refused and
     * what they recorded reads as absent. The returned clean-up removes those records, never a later one's.
     */
    fun beginRetirement(issuer: String): MatrixExchangeRetirement

    /** The raw record, or null when none is kept. */
    fun load(scope: MatrixExchangeScope, record: String): String?

    /** Records (null: removes) [value]; false, with nothing written, once [scope] is retired. */
    fun store(scope: MatrixExchangeScope, record: String, value: String?): Boolean

    /** Kept for the process only. */
    class InMemory : EpochedMatrixExchangeStore() {
        private val records = HashMap<String, String>()
        override fun readRaw(name: String): String? = records[name]
        override fun writeRaw(name: String, value: String?) { if (value == null) records.remove(name) else records[name] = value }
        override fun names(prefix: String): Collection<String> = records.keys.filter { it.startsWith(prefix) }
    }
}

fun MatrixSessionExchangeDeadlines.read(scope: MatrixExchangeScope, endpointUrl: String): MatrixExchangeHold? =
    load(scope, "endpoint\n$endpointUrl")?.let { MatrixExchangeHold.decode(it) ?: throw MatrixExchangeStorageException("malformed hold") }

fun MatrixSessionExchangeDeadlines.write(scope: MatrixExchangeScope, endpointUrl: String, hold: MatrixExchangeHold?): Boolean =
    store(scope, "endpoint\n$endpointUrl", hold?.encode())

fun MatrixSessionExchangeDeadlines.readAccount(scope: MatrixExchangeScope, serverName: String): MatrixExchangeAccountState =
    load(scope, "account\n${serverName.lowercase()}")?.let {
        MatrixExchangeAccountState.decode(it) ?: throw MatrixExchangeStorageException("malformed account")
    } ?: MatrixExchangeAccountState()

fun MatrixSessionExchangeDeadlines.writeAccount(scope: MatrixExchangeScope, serverName: String, state: MatrixExchangeAccountState): Boolean =
    store(scope, "account\n${serverName.lowercase()}", state.takeIf { it.isEnded }?.encode())

fun MatrixSessionExchangeDeadlines.readTenant(scope: MatrixExchangeScope, organisationId: String): String? =
    load(scope, "tenant\n${organisationId.lowercase()}")?.let { raw ->
        raw.removePrefix("t1;").takeIf { raw.startsWith("t1;") && TENANT_SLUG.matches(it) }
            ?: throw MatrixExchangeStorageException("malformed tenant")
    }

fun MatrixSessionExchangeDeadlines.writeTenant(scope: MatrixExchangeScope, organisationId: String, slug: String): Boolean {
    require(TENANT_SLUG.matches(slug))
    return store(scope, "tenant\n${organisationId.lowercase()}", "t1;$slug")
}

private val TENANT_SLUG = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

/** How many refused access-token digests one homeserver account keeps, the newest last. */
const val MAX_REFUSED_TOKEN_DIGESTS = 16

/**
 * The SHA-256 digests (lowercase hex) of [serverName]'s access tokens Matrix refused, or whose single-use
 * refresh token was spent, oldest first; empty when none is kept. Throws [MatrixExchangeStorageException]
 * when the record cannot be read or is malformed.
 */
fun MatrixSessionExchangeDeadlines.readRefused(scope: MatrixExchangeScope, serverName: String): List<String> =
    load(scope, "refused\n${serverName.lowercase()}")?.let { raw ->
        val body = raw.trim().takeIf { it.startsWith("r1;") }?.removePrefix("r1;") ?: throw MatrixExchangeStorageException("malformed refused")
        val digests = if (body.isEmpty()) emptyList() else body.split(',')
        if (digests.size > MAX_REFUSED_TOKEN_DIGESTS || digests.any { !REFUSED_DIGEST.matches(it) }) {
            throw MatrixExchangeStorageException("malformed refused")
        }
        digests
    } ?: emptyList()

/** Keeps the last [MAX_REFUSED_TOKEN_DIGESTS] of [digests]; false, with nothing written, once [scope] is retired. */
fun MatrixSessionExchangeDeadlines.writeRefused(scope: MatrixExchangeScope, serverName: String, digests: List<String>): Boolean {
    val kept = digests.takeLast(MAX_REFUSED_TOKEN_DIGESTS)
    require(kept.all { REFUSED_DIGEST.matches(it) })
    return store(scope, "refused\n${serverName.lowercase()}", if (kept.isEmpty()) null else "r1;" + kept.joinToString(","))
}

private val REFUSED_DIGEST = Regex("[0-9a-f]{64}")

/**
 * The session ordering both stores share. Every record name starts with its issuer's digest; a record
 * written by this process remembers the epoch of the session that wrote it, and one read from an earlier
 * process counts as epoch 0.
 *
 * Two locks, always taken in this order: an I/O lock that serialises every read, write and listing of the
 * records, and a state lock that guards only the epochs in memory and is never held across any I/O. A
 * session's start and a retirement take the state lock alone, so a sign-out on the main thread never waits
 * for a write that is syncing a file. A write the retirement overtook is removed again once it returns.
 */
abstract class EpochedMatrixExchangeStore : MatrixSessionExchangeDeadlines {
    /** Guards [epochs], [retiredUpTo] and [writtenAt]; no I/O is ever done while it is held. */
    private val metaLock = Any()
    /** Serialises [readRaw], [writeRaw] and [names]; taken before [metaLock], never inside it. */
    private val ioLock = Any()
    private var epochs = 0L
    private val retiredUpTo = HashMap<String, Long>()
    private val writtenAt = HashMap<String, Long>()

    /** The record [name]'s value, or null when there is none. Throws [MatrixExchangeStorageException]. */
    protected abstract fun readRaw(name: String): String?
    /** Throws [MatrixExchangeStorageException] once the value is kept for the process but not made durable. */
    protected abstract fun writeRaw(name: String, value: String?)
    /** Throws [MatrixExchangeStorageException] when the records cannot be listed. */
    protected abstract fun names(prefix: String): Collection<String>

    override fun beginSession(issuer: String, subject: String): MatrixExchangeScope =
        synchronized(metaLock) { MatrixExchangeScope(issuer, subject, ++epochs) }

    override fun beginRetirement(issuer: String): MatrixExchangeRetirement {
        val upTo = synchronized(metaLock) {
            val key = digest(issuer)
            epochs.also { retiredUpTo[key] = maxOf(retiredUpTo[key] ?: 0L, it) }
        }
        return MatrixExchangeRetirement { forget(issuer, upTo) }
    }

    override fun load(scope: MatrixExchangeScope, record: String): String? = synchronized(ioLock) {
        val name = name(scope, record)
        val issuerKey = digest(scope.issuer)
        if (synchronized(metaLock) { isRetired(name, issuerKey) }) return null
        val value = readRaw(name)
        // A retirement that landed during the read: what it covers reads as absent.
        if (synchronized(metaLock) { isRetired(name, issuerKey) }) null else value
    }

    override fun store(scope: MatrixExchangeScope, record: String, value: String?): Boolean {
        val issuerKey = digest(scope.issuer)
        if (synchronized(metaLock) { isRetiredScope(scope, issuerKey) }) return false
        val name = name(scope, record)
        synchronized(ioLock) {
            synchronized(metaLock) {
                if (isRetiredScope(scope, issuerKey)) return false
                writtenAt[name] = scope.epoch
            }
            val failure = try { writeRaw(name, value); null } catch (error: MatrixExchangeStorageException) { error }
            if (synchronized(metaLock) { isRetiredScope(scope, issuerKey) }) {
                // Retired while the write was syncing: the record is removed again (it already reads as absent, and a
                // removal that fails is the retirement's clean-up to finish), and the write counts as refused.
                runCatching { writeRaw(name, null) }
                synchronized(metaLock) { if (writtenAt[name] == scope.epoch) writtenAt.remove(name) }
                return false
            }
            failure?.let { throw it }
            return true
        }
    }

    private fun forget(issuer: String, upTo: Long): Boolean = synchronized(ioLock) {
        val retired = try { names(digest(issuer) + "-").toList() } catch (_: MatrixExchangeStorageException) { return false }
        var complete = true
        for (name in retired) {
            if (synchronized(metaLock) { (writtenAt[name] ?: 0L) > upTo }) continue
            // A record that stays on disk still reads as absent in this process; the failure is reported.
            try {
                writeRaw(name, null)
                synchronized(metaLock) { writtenAt.remove(name) }
            } catch (_: MatrixExchangeStorageException) { complete = false }
        }
        // Nothing left to delete still leaves an earlier removal (this process's or an earlier one's) to make durable;
        // a removal that failed here already tried, and stays owed.
        if (complete && !settleRemovals()) complete = false
        complete
    }

    /**
     * Callers hold [ioLock]. Makes every removal already done durable; false while it cannot. A store whose removals
     * are durable as they happen has nothing to do.
     */
    protected open fun settleRemovals(): Boolean = true

    /** Callers hold [metaLock]. */
    private fun isRetiredScope(scope: MatrixExchangeScope, issuerKey: String): Boolean =
        scope.epoch <= (retiredUpTo[issuerKey] ?: 0L)

    /** Callers hold [metaLock]. */
    private fun isRetired(name: String, issuerKey: String): Boolean {
        val retired = retiredUpTo[issuerKey] ?: return false
        return (writtenAt[name] ?: 0L) <= retired
    }

    private fun name(scope: MatrixExchangeScope, record: String): String =
        digest(scope.issuer) + "-" + digest(scope.subject) + "-" + digest(record)

    protected companion object {
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }
    }
}

/**
 * One small file per record in [directory], named by digests (no identifier is written in a file name),
 * replaced atomically and synced: the file before it is moved into place, then [directory] after every
 * replacement or removal, and, when a write creates [directory], the parent of every directory it created.
 * A record that cannot be read, or is malformed, fails closed. A write that fails (its directory sync
 * included) is kept in memory, so the process still honours it, and the failure is reported to the caller.
 */
class FileMatrixSessionExchangeDeadlines(
    private val directory: File,
    /** Flushes a directory's entries to the storage device. Tests inject a failure. */
    private val syncDirectory: (Path) -> Unit = { dir -> FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } },
) : EpochedMatrixExchangeStore() {
    private val unsaved = HashMap<String, String?>()
    /**
     * Whether [directory] was synced by this instance since it was created and since its last removal. False at
     * start: a removal an earlier process made, whose sync failed before it stopped, leaves no trace but the
     * missing file, so the first removal or retirement here syncs the directory before it counts.
     */
    private var directorySynced = false

    /** Syncs [directory] where it exists; nothing to sync where it does not. */
    private fun syncDirectoryIfPresent() {
        if (directory.isDirectory) syncDirectory(directory.toPath())
        directorySynced = true
    }

    override fun settleRemovals(): Boolean {
        if (directorySynced) return true
        return try { syncDirectoryIfPresent(); true } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }

    override fun readRaw(name: String): String? {
        if (unsaved.containsKey(name)) return unsaved[name]
        return try {
            String(Files.readAllBytes(File(directory, name).toPath()), Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            // Absent only where the directory itself answers; one that cannot be searched fails closed.
            if (directoryAnswers()) null else throw MatrixExchangeStorageException("unreadable")
        } catch (error: IOException) {
            throw MatrixExchangeStorageException("unreadable", error)
        } catch (error: SecurityException) {
            throw MatrixExchangeStorageException("unreadable", error)
        }
    }

    /** The directory is confirmed absent (nothing was ever recorded), or is one this process can search and list. */
    private fun directoryAnswers(): Boolean = try {
        val path = directory.toPath()
        Files.notExists(path) || (Files.isDirectory(path) && Files.isReadable(path) && Files.isExecutable(path))
    } catch (_: SecurityException) { false }

    override fun writeRaw(name: String, value: String?) {
        val file = File(directory, name)
        try {
            if (value == null) {
                // A directory that lists but cannot be searched answers "absent" to `File.exists()`: the delete is
                // asked of the file system itself, and "nothing deleted" counts only where the directory answers.
                // A removal whose directory sync failed is gone from the listing but not yet durable: the sync stays
                // owed, and a retry that finds nothing left to delete still runs it before the removal counts.
                val removed = Files.deleteIfExists(file.toPath())
                if (removed) directorySynced = false
                if (!directorySynced) syncDirectoryIfPresent()
                if (!removed && !directoryAnswers()) throw IOException("not deleted")
            } else {
                ensureDirectory()
                val temporary = File(directory, "$name.tmp")
                FileOutputStream(temporary).use { out ->
                    out.write(value.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                try {
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    if (!temporary.renameTo(file)) throw IOException("not replaced")
                }
                syncDirectory(directory.toPath())
                // The same directory sync made every earlier removal durable too.
                directorySynced = true
            }
            unsaved.remove(name)
        } catch (error: IOException) {
            unsaved[name] = value
            throw MatrixExchangeStorageException("not saved", error)
        } catch (error: SecurityException) {
            unsaved[name] = value
            throw MatrixExchangeStorageException("not saved", error)
        }
    }

    /**
     * Creates [directory] with its missing parents, then syncs, outermost first, the parent of each directory
     * it created, so the new directory's link is durable before any record in it counts as written. A parent
     * whose sync failed stays owed until one succeeds, so a retry never skips it.
     */
    private fun ensureDirectory() {
        val missing = ArrayList<File>()
        var cursor: File? = directory.absoluteFile
        while (cursor != null && !cursor.isDirectory) {
            missing += cursor
            cursor = cursor.parentFile
        }
        for (created in missing.asReversed()) created.parentFile?.let { pendingParentSyncs += it }
        if (missing.isNotEmpty() && !directory.mkdirs() && !directory.isDirectory) throw IOException("no directory")
        for (parent in pendingParentSyncs.toList()) {
            syncDirectory(parent.toPath())
            pendingParentSyncs -= parent
        }
    }

    /** Parents that gained a directory whose link is not yet known to be durable. */
    private val pendingParentSyncs = LinkedHashSet<File>()

    override fun names(prefix: String): Collection<String> {
        // A directory that lists without being searchable gives names this process could never remove.
        if (!directoryAnswersAbsent() && !directoryAnswers()) throw MatrixExchangeStorageException("unlisted")
        val listed = try { directory.listFiles() } catch (error: SecurityException) {
            throw MatrixExchangeStorageException("unlisted", error)
        }
        if (listed == null && !directoryAnswersAbsent()) throw MatrixExchangeStorageException("unlisted")
        return ((listed?.map { it.name }?.filter { !it.endsWith(".tmp") } ?: emptyList()) + unsaved.keys)
            .filter { it.startsWith(prefix) }.toSet()
    }

    private fun directoryAnswersAbsent(): Boolean = try { Files.notExists(directory.toPath()) } catch (_: SecurityException) { false }
}

/**
 * The client side of `POST /_kodera/matrix/session` (SRV-ADR-0027). Each `(issuer, subject, endpoint)`'s
 * `Retry-After` deadline and retry counts live in [deadlines], so a wait is honoured across attempts,
 * polls, taps, clients and (with the app's file-backed store) process restarts.
 *
 * Every request goes out on its own OkHttp client: no proxy, no redirect, no cookie, no cache, no
 * authenticator, no connection retry, and a one-shot body OkHttp can never send twice. The body is exactly
 * `{"installation_id", "role": "app"}`, and the bearer is a fresh ID token taken once per request from
 * [exchange]'s `idToken`. The status is decided from the response line before any body is read; only a `200`
 * body is read, capped at 64 KiB.
 */
class MatrixSessionExchangeClient internal constructor(
    private val http: OkHttpClient,
    private val clockMillis: () -> Long,
    private val sleep: (Long, SessionFence) -> Unit,
    private val jitter: () -> Double,
    private val deadlines: MatrixSessionExchangeDeadlines,
) {
    constructor(deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(null), System::currentTimeMillis, ::fencedSleep, { RANDOM.nextDouble() }, deadlines)

    internal constructor(testInterceptor: Interceptor, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit,
        jitter: () -> Double, deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(testInterceptor), clockMillis, sleep, jitter, deadlines)

    /** Host tests: [httpStub] answers every request, as [MatrixRoomClient]'s does; time and jitter are the test's. */
    constructor(httpStub: MatrixHttpStub, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit, jitter: () -> Double,
        deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(MatrixRoomClient.stubToInterceptor(httpStub)), clockMillis, sleep, jitter, deadlines)

    /** The OkHttp policy, for tests. */
    internal val policy: OkHttpClient get() = http

    /** The scope of a caller that names none (tests, a one-off client): one per client. */
    private val defaultScope by lazy { deadlines.beginSession("", "") }

    /**
     * Exchanges a fresh ID token for an `app` session of [expectedUserId] on [endpoint]'s homeserver.
     *
     * Before every request, this call's or another's, the endpoint's recorded deadline is read: one recorded
     * for longer than [FOREGROUND_WAIT_CAP_MILLIS] returns [MatrixExchangeOutcome.Deferred] with nothing sent
     * until it is due. It is read again after the ID token is fetched, since another caller may have recorded
     * a wait or an end meanwhile. Every wait is recorded before it starts, so a wait cut short (the fence, the
     * process) still holds the next attempt. Unless [waitOutside], shorter waits are slept here, ended at once
     * by [fence]; with it, they return [MatrixExchangeOutcome.Wait] so the caller waits without holding its
     * locks. [fence] never cuts a request in flight.
     *
     * [scope] is the member's realm session and [sessionActive] whether it still holds: once it ended, no
     * answer (a late `403` included) records anything. A recorded state that cannot be read or written gives
     * [MatrixExchangeOutcome.StorageUnavailable] with nothing sent, except a `403`, which is always
     * [MatrixExchangeOutcome.AccessEnded].
     *
     * A `200` that arrives after [fence] was invalidated, or that fails the contract, is logged out with its own
     * token: at once, before this returns or throws, or, with [owedLogouts], handed there instead (also before
     * this returns or throws) for a caller that holds locks to run once it released them.
     *
     * [onAccessEnded] runs on a `403`, while the realm session holds, before anything about it is written: the
     * caller publishes the end in memory first, so no check made while the record is being written misses it.
     *
     * [beforeAttempt] returns true when this request created an admission. [forgetAdmission] removes that
     * record after a definite refusal. Admissions from earlier uncertain requests survive for retirement.
     *
     * @throws MatrixClientException [MatrixClientError.SIGNED_OUT] when [fence] was invalidated or the realm
     *   session ended.
     */
    fun exchange(
        endpoint: MatrixSessionExchangeEndpoint,
        serverName: String,
        expectedUserId: String,
        installationId: String,
        idToken: () -> String?,
        fence: SessionFence,
        scope: MatrixExchangeScope? = null,
        waitOutside: Boolean = false,
        sessionActive: () -> Boolean = { true },
        onAccessEnded: (() -> Unit)? = null,
        owedLogouts: MutableList<() -> Unit>? = null,
        beforeAttempt: () -> Boolean = { false },
        forgetAdmission: () -> Unit = {},
        cancelInFlight: Boolean = false,
    ): MatrixExchangeOutcome {
        fence.checkActive()
        /** An issued token that cannot be kept: logged out now, or owed to the caller. */
        fun discard(homeserverOrigin: String, accessToken: String) {
            if (owedLogouts != null) owedLogouts += { logout(homeserverOrigin, accessToken) } else logout(homeserverOrigin, accessToken)
        }
        if (!INSTALLATION_ID.matches(installationId)) return MatrixExchangeOutcome.Unavailable
        val realm = scope ?: defaultScope
        val url = endpoint.url
        val body = JsonObject().apply {
            addProperty("installation_id", installationId)
            addProperty("role", "app")
        }.toString().toByteArray(Charsets.UTF_8)
        var lastReason = TransportFailure.OTHER

        fun put(hold: MatrixExchangeHold?) {
            if (!sessionActive() || !deadlines.write(realm, url, hold)) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        fun clear() = put(null)
        /**
         * Records [next] with a deadline [waitMillis] away, unless the attempts are spent. Spent, the counts start
         * over, but a wait the service asked for still holds the next attempt (SRV-ADR-0027): it is kept.
         */
        fun retry(next: MatrixExchangeHold, waitMillis: Long, spent: MatrixExchangeOutcome): MatrixExchangeOutcome? {
            if (next.attempts >= MAX_ATTEMPTS) {
                if (waitMillis > 0) {
                    val now = clockMillis()
                    put(MatrixExchangeHold(notBeforeMillis = deadline(now, waitMillis), recordedAtMillis = now))
                } else clear()
                return spent
            }
            val now = clockMillis()
            put(if (waitMillis <= 0) next else next.copy(notBeforeMillis = deadline(now, waitMillis), recordedAtMillis = now))
            return null
        }
        /** What [hold] asks before a request: null to send now, [SLEPT] to read it again, or an outcome. */
        fun pending(hold: MatrixExchangeHold): MatrixExchangeOutcome? {
            if (hold.accessEnded) return MatrixExchangeOutcome.AccessEnded
            val now = clockMillis()
            var current = hold
            if (now < hold.recordedAtMillis && hold.notBeforeMillis > hold.recordedAtMillis) {
                // The clock was set back: the wait restarts once from now, so a later wake never waits it again.
                current = hold.copy(recordedAtMillis = now, notBeforeMillis = deadline(now, hold.lengthMillis))
                put(current)
            }
            val remaining = current.remainingMillis(now)
            if (remaining <= 0) return null
            // A long wait stays a deadline until it is due, however little of it is left: never slept.
            if (current.lengthMillis > FOREGROUND_WAIT_CAP_MILLIS) return MatrixExchangeOutcome.Deferred(current.notBeforeMillis)
            if (waitOutside) return MatrixExchangeOutcome.Wait(remaining)
            sleep(remaining, fence)
            return SLEPT
        }

        try {
            while (true) {
                fence.checkActive()
                pending(deadlines.read(realm, url) ?: MatrixExchangeHold())?.let { if (it === SLEPT) continue else return it }
                val token = idToken()?.takeIf { it.length in 1..8192 && it.all { c -> c.code in 0x21..0x7E } }
                    ?: return MatrixExchangeOutcome.IdentityUnavailable
                fence.checkActive()
                // Fetching the ID token takes time: another caller's wait or end recorded meanwhile still holds.
                val latest = deadlines.read(realm, url) ?: MatrixExchangeHold()
                pending(latest)?.let { if (it === SLEPT) continue else return it }
                val counted = latest.copy(notBeforeMillis = 0L, recordedAtMillis = 0L, attempts = latest.attempts + 1)
                fence.checkActive()
                // An existing admission tracks an earlier uncertain send, including across waits or restarts.
                val newAdmission = beforeAttempt()
                val answer = send(endpoint, token, body, fence, cancelInFlight)
                if (newAdmission && answer is Answer.Status &&
                    answer.code in listOf(400, 401, 403, 404, 405, 409, 413, 415, 431)) forgetAdmission()
                val outcome: MatrixExchangeOutcome? = when (answer) {
                    is Answer.Session -> {
                        // The session is issued: whatever the store says, it reaches [issued], which logs it out
                        // when it cannot be kept. A state that cannot be cleared on disk is cleared for the process.
                        // The store refuses the clear once [realm] retired, whatever [sessionActive] says.
                        val stillCurrent = try { deadlines.write(realm, url, null) } catch (_: MatrixExchangeStorageException) { true }
                        val outcome = issued(answer.body, endpoint, serverName, expectedUserId, fence, ::discard)
                        if (outcome is MatrixExchangeOutcome.Issued && (!stillCurrent || !sessionActive())) {
                            // The realm session ended while the request was in flight: no live token is left behind.
                            discard(outcome.session.homeserverOrigin, outcome.session.accessToken)
                            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        }
                        return outcome
                    }
                    is Answer.Failed -> {
                        lastReason = answer.reason
                        val next = counted.copy(transportErrors = counted.transportErrors + 1, serverErrors = 0,
                            failures = counted.failures + 1)
                        if (next.failures > MAX_SERVER_RETRIES || next.transportErrors > MAX_SERVER_RETRIES) {
                            clear(); MatrixExchangeOutcome.Transport(answer.reason)
                        } else retry(next, withJitter(backoffMillis(next.failures, null)), MatrixExchangeOutcome.Transport(answer.reason))
                    }
                    is Answer.Status -> when (answer.code) {
                        401 -> {
                            val next = counted.copy(unauthorized = counted.unauthorized + 1, serverErrors = 0, transportErrors = 0, failures = 0)
                            if (next.unauthorized > 1) { clear(); MatrixExchangeOutcome.IdentityUnavailable }
                            else retry(next, 0L, MatrixExchangeOutcome.IdentityUnavailable)
                        }
                        403 -> {
                            // Terminal whatever the storage says: kept for the process even when the disk refuses it.
                            // The account's end is written first, with its removal pending: a process stopped
                            // before the caller ends the account still never restores or sends its session, even
                            // once Core stops advertising this URL. A retired realm session records neither.
                            if (sessionActive()) {
                                onAccessEnded?.invoke()
                                try {
                                    deadlines.writeAccount(realm, serverName, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
                                } catch (_: MatrixExchangeStorageException) { }
                            }
                            try { put(MatrixExchangeHold(accessEnded = true)) } catch (_: MatrixExchangeStorageException) { }
                            MatrixExchangeOutcome.AccessEnded
                        }
                        409 -> {
                            val next = counted.copy(conflicts = counted.conflicts + 1, serverErrors = 0, transportErrors = 0, failures = 0)
                            if (next.conflicts > 1) { clear(); MatrixExchangeOutcome.Unavailable }
                            // A first `409` that spends the last attempt is transient: only a second one is the fallback's.
                            else retry(next, seconds(answer.retryAfterSeconds ?: CONFLICT_DEFAULT_SECONDS),
                                if (counted.transportErrors > 0) MatrixExchangeOutcome.Transport(lastReason) else MatrixExchangeOutcome.RateLimited)
                        }
                        429 -> {
                            val next = counted.copy(rateLimited = counted.rateLimited + 1, serverErrors = 0, transportErrors = 0, failures = 0)
                            val wait = seconds(answer.retryAfterSeconds ?: SERVER_DEFAULT_SECONDS)
                            if (next.rateLimited > MAX_RATE_LIMIT_RETRIES || next.attempts >= MAX_ATTEMPTS) {
                                // The budget is spent, but the service's wait still holds the next attempt.
                                val now = clockMillis()
                                put(MatrixExchangeHold(notBeforeMillis = deadline(now, wait), recordedAtMillis = now))
                                MatrixExchangeOutcome.RateLimited
                            } else retry(next, wait, MatrixExchangeOutcome.RateLimited)
                        }
                        502, 503, 504 -> {
                            val next = counted.copy(serverErrors = counted.serverErrors + 1, failures = counted.failures + 1)
                            // Only four consecutive server answers lead on to the fallback; a run with a network
                            // failure in it ends as a network failure.
                            val mixed = MatrixExchangeOutcome.Transport(lastReason)
                            // The run is over, but a wait the service asked for still holds the next attempt.
                            fun spent(outcome: MatrixExchangeOutcome): MatrixExchangeOutcome {
                                val wait = answer.retryAfterSeconds?.let { seconds(it) } ?: 0L
                                if (wait > 0) {
                                    val now = clockMillis()
                                    put(MatrixExchangeHold(notBeforeMillis = deadline(now, wait), recordedAtMillis = now))
                                } else clear()
                                return outcome
                            }
                            if (next.serverErrors > MAX_SERVER_RETRIES) spent(MatrixExchangeOutcome.Unavailable)
                            else if (next.failures > MAX_SERVER_RETRIES) spent(mixed)
                            // Attempts spent before four consecutive server answers: a transient end, never the
                            // fallback's [MatrixExchangeOutcome.Unavailable].
                            else retry(next, withJitter(backoffMillis(next.failures, answer.retryAfterSeconds)),
                                if (next.transportErrors == 0) MatrixExchangeOutcome.RateLimited else mixed)
                        }
                        // The contract's request errors: the service is there and refused this request.
                        400, 413, 415, 431 -> { clear(); MatrixExchangeOutcome.RequestRejected }
                        // 3xx (never followed), 404, 405, and every other answer outside the contract.
                        else -> { clear(); MatrixExchangeOutcome.Unavailable }
                    }
                }
                if (outcome != null) return outcome
            }
        } catch (_: MatrixExchangeStorageException) {
            return MatrixExchangeOutcome.StorageUnavailable
        }
    }

    /** Waits [millis] as this client waits, ended at once by [fence]. For a caller of `waitOutside`. */
    fun pause(millis: Long, fence: SessionFence) {
        if (millis > 0) sleep(millis, fence)
        fence.checkActive()
    }

    /** The store this client records in, for the account and tenant records of the same realm sessions. */
    val store: MatrixSessionExchangeDeadlines get() = deadlines

    /** Best effort `/logout` of a session the exchange issued, with its own token, on the exchange's client. */
    fun logout(session: PersistedMatrixSession) = logout(session.homeserverOrigin, session.accessToken)

    private fun logout(homeserverOrigin: String, accessToken: String) {
        if (accessToken.isEmpty() || accessToken.length > 4096 || accessToken.any { it.code !in 0x21..0x7E }) return
        val request = try {
            Request.Builder().url("$homeserverOrigin/_matrix/client/v3/logout")
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json").header("Cache-Control", "no-store")
                .post(oneShotBody("{}".toByteArray(Charsets.UTF_8)))
                .build()
        } catch (_: IllegalArgumentException) { return }
        try { http.newCall(request).execute().close() } catch (_: IOException) { }
    }

    class SignOutAnswer(val code: Int, val retryAfterSeconds: Long?)

    /** The caller has already checked endpoint and subject binding. Never follows redirects. */
    fun signOut(url: String, installationId: String, idToken: String, fence: SessionFence = SessionFence()): SignOutAnswer {
        if (idToken.length !in 1..8192 || idToken.any { it.code !in 0x21..0x7e })
            throw MatrixClientException(MatrixClientError.TRY_LATER)
        val body = JsonObject().apply { addProperty("installation_id", installationId) }.toString().toByteArray()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $idToken")
            .header("Cache-Control", "no-store").post(oneShotBody(body)).build()
        return fencedRequest(request, fence) { SignOutAnswer(it.code, retryAfterSeconds(it, clockMillis())) }
    }

    /** Sends the session's own token directly, even past its refresh lapse. */
    fun completeLogout(origin: String, accessToken: String, fence: SessionFence = SessionFence()): Boolean {
        require(validToken(accessToken))
        val request = Request.Builder().url("$origin/_matrix/client/v3/logout")
            .header("Authorization", "Bearer $accessToken").header("Cache-Control", "no-store")
            .post(oneShotBody("{}".toByteArray())).build()
        return fencedRequest(request, fence) { response ->
            if (response.code == 200) true
            else if (response.code != 401) false
            else {
                val root = readBounded(response)?.let { runCatching { StrictJson.parse(it).objectValue() }.getOrNull() }
                root?.get("errcode") == JsonValue.StringValue("M_UNKNOWN_TOKEN") &&
                    (root["soft_logout"] == null || root["soft_logout"] == JsonValue.BooleanValue(false))
            }
        }
    }

    /** Re-set a supplied registration with this device's credential before it can be reported ready. */
    fun setPusher(session: PersistedMatrixSession, registration: MatrixPusherRegistration, fence: SessionFence = SessionFence()) {
        val request = Request.Builder().url("${session.homeserverOrigin}/_matrix/client/v3/pushers/set")
            .header("Authorization", "Bearer ${session.accessToken}").header("Cache-Control", "no-store")
            .post(oneShotBody(registration.json())).build()
        try {
            fencedRequest(request, fence) {
                if (it.code == 401) throw MatrixClientException(MatrixClientError.UNAUTHORIZED)
                if (it.code != 200) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            }
        } catch (_: IOException) { throw MatrixClientException(MatrixClientError.NETWORK) }
    }

    /**
     * Unregisters an HTTP pusher via `POST /_matrix/client/v3/pushers/set` with `kind: null`.
     * Returns `true` when the homeserver accepted removal (HTTP 200) or confirmed the token is
     * already revoked (`401 M_UNKNOWN_TOKEN` without `soft_logout`). Returns `false` on transient errors.
     */
    fun deletePusher(
        session: PersistedMatrixSession,
        pushkey: String,
        appId: String = NativePushValidation.DEFAULT_APP_ID,
        fence: SessionFence = SessionFence(),
    ): Boolean = deletePusher(session.homeserverOrigin, session.accessToken, pushkey, appId, fence)

    fun deletePusher(
        homeserverOrigin: String,
        accessToken: String,
        pushkey: String,
        appId: String = NativePushValidation.DEFAULT_APP_ID,
        fence: SessionFence = SessionFence(),
    ): Boolean {
        if (!validToken(accessToken) ||
            NativePushValidation.validateMatrixAppId(appId) == null ||
            NativePushValidation.validateMatrixPushkey(pushkey) == null
        ) {
            return false
        }
        val body = MatrixPusherRegistration.deleteJson(pushkey = pushkey, appId = appId)
        val request = Request.Builder().url("$homeserverOrigin/_matrix/client/v3/pushers/set")
            .header("Authorization", "Bearer $accessToken").header("Cache-Control", "no-store")
            .post(oneShotBody(body)).build()
        return try {
            fencedRequest(request, fence) { response ->
                when (response.code) {
                    200, 403, 404, 410 -> true
                    401 -> {
                        val root = readBounded(response)?.let { runCatching { StrictJson.parse(it).objectValue() }.getOrNull() }
                        root?.get("errcode") == JsonValue.StringValue("M_UNKNOWN_TOKEN") &&
                            (root["soft_logout"] == null || root["soft_logout"] == JsonValue.BooleanValue(false))
                    }
                    else -> false
                }
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun issued(body: ByteArray?, endpoint: MatrixSessionExchangeEndpoint, serverName: String,
        expectedUserId: String, fence: SessionFence, discard: (String, String) -> Unit): MatrixExchangeOutcome {
        val root = body?.let { runCatching { StrictJson.parse(it, BODY_LIMIT).objectValue() }.getOrNull() }
            ?: return MatrixExchangeOutcome.Unavailable
        val access = (root["access_token"] as? JsonValue.StringValue)?.value
        fun refuse(): MatrixExchangeOutcome {
            access?.let { discard(endpoint.homeserverOrigin, it) }
            return MatrixExchangeOutcome.Unavailable
        }
        if (root.keys != RESPONSE_KEYS) return refuse()
        val userId = (root["user_id"] as? JsonValue.StringValue)?.value
        val deviceId = (root["device_id"] as? JsonValue.StringValue)?.value
        val refresh = (root["refresh_token"] as? JsonValue.StringValue)?.value
        val expires = runCatching { root.getValue("expires_in_ms").integerValue() }.getOrNull()
        if (userId == null || userId != expectedUserId || !userId.endsWith(":${serverName.lowercase()}") ||
            deviceId == null || !DEVICE_ID.matches(deviceId) || access == null || !validToken(access) ||
            refresh == null || !validToken(refresh) || expires == null || expires < 1) return refuse()
        val session = try {
            PersistedMatrixSession(endpoint.homeserverOrigin, serverName.lowercase(), userId, deviceId, access, refresh)
        } catch (_: MatrixClientException) { return refuse() }
        // Issued after the member left: logged out before the cancellation surfaces.
        if (fence.isInvalidated) {
            discard(session.homeserverOrigin, session.accessToken)
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        return MatrixExchangeOutcome.Issued(session)
    }

    private fun withJitter(millis: Long): Long = millis + (millis * MAX_JITTER * jitter().coerceIn(0.0, 1.0)).toLong()

    private sealed interface Answer {
        class Session(val body: ByteArray?) : Answer
        class Status(val code: Int, val retryAfterSeconds: Long?) : Answer
        class Failed(val reason: TransportFailure) : Answer
    }

    private fun <T> fencedRequest(request: Request, fence: SessionFence, block: (Response) -> T): T {
        fence.checkActive()
        val call = http.newCall(request)
        val registration = fence.registerCancellation { call.cancel() }
        try { fence.checkActive(); return call.execute().use(block) }
        finally { fence.unregisterCancellation(registration) }
    }

    private fun send(endpoint: MatrixSessionExchangeEndpoint, idToken: String, body: ByteArray, fence: SessionFence,
        cancelInFlight: Boolean): Answer {
        val request = try {
            Request.Builder().url(endpoint.url)
                .header("Authorization", "Bearer $idToken")
                .header("Accept", "application/json, application/problem+json")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-store")
                .post(oneShotBody(body))
                .build()
        } catch (_: IllegalArgumentException) { return Answer.Status(0, null) }
        // Foreground issuance drains its answer for logout; maintenance cancellation instead leaves
        // an encrypted unknown-outcome admission for durable device revocation.
        return try {
            val receive: (Response) -> Answer = { response ->
                val redirected = response.code in 300..399 || response.priorResponse != null ||
                    response.request.url.toString() != endpoint.url
                // The status decides first; an error body is never read, whatever its size.
                if (redirected) Answer.Status(response.code.coerceIn(300, 399), null)
                else if (response.code == 200) Answer.Session(readBounded(response))
                else Answer.Status(response.code, retryAfterSeconds(response, clockMillis()))
            }
            if (cancelInFlight) fencedRequest(request, fence, receive) else {
                val call = http.newCall(request)
                fence.checkActive()
                call.execute().use(receive)
            }
        } catch (error: IOException) {
            fence.checkActive()
            Answer.Failed(reason(error))
        }
    }

    internal companion object {
        /** [MatrixSessionExchangeClient.exchange]'s marker for "slept: read the deadline again". */
        private val SLEPT: MatrixExchangeOutcome = MatrixExchangeOutcome.Wait(-1L)
        /** Where the network interceptor keeps a `503`'s `Retry-After`, out of reach of OkHttp's own parser. */
        internal const val RAW_RETRY_AFTER = "X-Kodera-Raw-Retry-After"
        /** A wait longer than this is not slept in the foreground: the endpoint's deadline is kept instead. */
        const val FOREGROUND_WAIT_CAP_MILLIS = 360_000L
        const val BODY_LIMIT = 64 * 1024
        const val MAX_SERVER_RETRIES = 3
        const val MAX_RATE_LIMIT_RETRIES = 3
        /** Every request of one sequence, whatever its answers: the last bound on a mix of retried answers. */
        const val MAX_ATTEMPTS = 12
        const val CONFLICT_DEFAULT_SECONDS = 30L
        const val SERVER_DEFAULT_SECONDS = 15L
        private const val MAX_BACKOFF_SECONDS = 60L
        /** Only an overflow guard: the contract sets `minimum: 1` and no maximum, so any real value is kept. */
        private const val MAX_RETRY_AFTER_SECONDS = Long.MAX_VALUE / 4_000L
        private const val MAX_JITTER = 0.2
        private val JSON = "application/json".toMediaType()
        private val RANDOM = SecureRandom()
        private val INSTALLATION_ID = Regex("[A-Za-z0-9_-]{22,43}")
        private val DEVICE_ID = Regex("KDR[A-Z2-7]{26}")
        private val RESPONSE_KEYS = setOf("user_id", "device_id", "access_token", "refresh_token", "expires_in_ms")

        /** The n-th consecutive retry: `max(R, min(60, 15 × 2^(n−1)))` seconds, `R` being `Retry-After` (15 without one). */
        fun backoffMillis(retry: Int, retryAfterSeconds: Long?): Long {
            val exponential = minOf(MAX_BACKOFF_SECONDS, SERVER_DEFAULT_SECONDS shl (retry - 1).coerceIn(0, 8))
            return seconds(maxOf(retryAfterSeconds ?: SERVER_DEFAULT_SECONDS, exponential))
        }

        private fun seconds(value: Long): Long = value.coerceIn(0L, MAX_RETRY_AFTER_SECONDS) * 1000L

        private fun deadline(now: Long, waitMillis: Long): Long =
            if (waitMillis > Long.MAX_VALUE - now) Long.MAX_VALUE else now + waitMillis

        /**
         * A JSON body OkHttp marks one-shot: its follow-up logic (a `503` with `Retry-After: 0`, a `408`) never
         * resends it, so each ID token goes out at most once and every retry is this client's, with a fresh one.
         */
        internal fun oneShotBody(bytes: ByteArray): RequestBody = object : RequestBody() {
            override fun contentType() = JSON
            override fun contentLength(): Long = bytes.size.toLong()
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }

        private fun validToken(value: String): Boolean =
            value.toByteArray(Charsets.UTF_8).size in 1..4096 && value.all { it.code in 0x21..0x7E }

        /**
         * Delta-seconds of any length (at least 1, held to the overflow guard), or an HTTP date still ahead;
         * anything else counts as absent.
         */
        internal fun retryAfterSeconds(response: Response, nowMillis: Long): Long? {
            val raw = (response.header(RAW_RETRY_AFTER) ?: response.header("Retry-After"))?.trim() ?: return null
            if (raw.isNotEmpty() && raw.all { it in '0'..'9' }) {
                val value = raw.trimStart('0')
                if (value.isEmpty()) return null
                return if (value.length > 18) MAX_RETRY_AFTER_SECONDS
                    else value.toLong().coerceAtMost(MAX_RETRY_AFTER_SECONDS)
            }
            val date = response.headers.getDate(RAW_RETRY_AFTER) ?: response.headers.getDate("Retry-After") ?: return null
            val ahead = date.time - nowMillis
            return if (ahead <= 0) null else ((ahead + 999) / 1000).coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
        }

        /** Declared length first, then the stream: null past [BODY_LIMIT]. */
        private fun readBounded(response: Response): ByteArray? = MatrixRoomClient.readBounded(response, BODY_LIMIT)

        private fun reason(error: IOException): TransportFailure = when (error) {
            is SSLException -> TransportFailure.TLS
            is InterruptedIOException -> TransportFailure.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> TransportFailure.OFFLINE
            else -> TransportFailure.OTHER
        }

        fun buildHttpClient(testInterceptor: Interceptor?): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .apply { if (testInterceptor != null) addInterceptor(testInterceptor) }
            // OkHttp's follow-up logic reads a `503`'s `Retry-After` as an `Int` and throws past it: the header
            // is moved aside before it gets there, and read from there by [retryAfterSeconds].
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val raw = response.header("Retry-After")
                if (response.code != 503 || raw == null) response
                else response.newBuilder().removeHeader("Retry-After").header(RAW_RETRY_AFTER, raw).build()
            }
            .build()

        /** Waits [millis], woken early by [fence]'s invalidation. */
        fun fencedSleep(millis: Long, fence: SessionFence) {
            val woken = CountDownLatch(1)
            val registration = fence.registerCancellation { woken.countDown() }
            try { woken.await(millis, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            } finally { fence.unregisterCancellation(registration) }
        }
    }
}

/** Provider registration supplied by the app's push owner; absent until a provider is provisioned. */
class MatrixPusherRegistration(
    val pushkey: String,
    val appId: String,
    val gatewayUrl: String,
    val organisationId: String? = null,
    val deviceDisplayName: String = "Android",
    val lang: String = "en",
    val profileTag: String? = null,
    val append: Boolean = false,
) {
    init {
        require(NativePushValidation.validateMatrixPushkey(pushkey) != null) { "invalid pushkey" }
        require(NativePushValidation.validateMatrixAppId(appId) != null) { "invalid appId" }
        require(gatewayUrl.startsWith("https://") && TrustPolicy.isVisibleASCII(gatewayUrl) && gatewayUrl.length <= 2048) {
            "invalid gatewayUrl"
        }
        require(organisationId == null || TrustPolicy.canonicalNonNilUUID(organisationId)) { "invalid organisationId" }
        require(deviceDisplayName.isNotBlank() && deviceDisplayName.length <= 128 &&
            deviceDisplayName.none { it.code < 0x20 || it.code == 0x7F }) { "invalid deviceDisplayName" }
        require(lang.isNotBlank() && lang.length <= 32 && lang.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) {
            "invalid lang"
        }
        require(profileTag == null || (profileTag.length in 1..32 && profileTag.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
        })) { "invalid profileTag" }
    }

    fun withOrganisationId(nextOrganisationId: String?): MatrixPusherRegistration = MatrixPusherRegistration(
        pushkey = pushkey,
        appId = appId,
        gatewayUrl = gatewayUrl,
        organisationId = nextOrganisationId,
        deviceDisplayName = deviceDisplayName,
        lang = lang,
        profileTag = profileTag,
        append = append,
    )

    internal fun json(): ByteArray = JsonObject().apply {
        addProperty("pushkey", pushkey)
        addProperty("app_id", appId)
        addProperty("kind", "http")
        addProperty("app_display_name", "Kodera")
        addProperty("device_display_name", deviceDisplayName)
        addProperty("lang", lang)
        addProperty("append", append)
        if (profileTag != null) addProperty("profile_tag", profileTag)
        add("data", JsonObject().apply {
            addProperty("url", gatewayUrl)
            addProperty("format", "event_id_only")
            if (organisationId != null) addProperty("organisation_id", organisationId)
        })
    }.toString().toByteArray(Charsets.UTF_8)

    internal fun deleteJson(): ByteArray = deleteJson(pushkey = pushkey, appId = appId)

    override fun equals(other: Any?): Boolean =
        other is MatrixPusherRegistration &&
            pushkey == other.pushkey &&
            appId == other.appId &&
            gatewayUrl == other.gatewayUrl &&
            organisationId == other.organisationId &&
            deviceDisplayName == other.deviceDisplayName &&
            lang == other.lang &&
            profileTag == other.profileTag &&
            append == other.append

    override fun hashCode(): Int {
        var result = pushkey.hashCode()
        result = 31 * result + appId.hashCode()
        result = 31 * result + gatewayUrl.hashCode()
        result = 31 * result + (organisationId?.hashCode() ?: 0)
        return result
    }

    override fun toString() = "MatrixPusherRegistration(<redacted>)"

    companion object {
        const val GATEWAY_PATH: String = "/_matrix/push/v1/notify"

        /** Builds a pusher registration targeting Core's Matrix Push Gateway (`<coreOrigin>/_matrix/push/v1/notify`). */
        fun forCoreGateway(
            coreOrigin: String,
            pushkey: String,
            appId: String = NativePushValidation.DEFAULT_APP_ID,
            organisationId: String? = null,
            deviceDisplayName: String = "Android",
            lang: String = "en",
            profileTag: String? = null,
        ): MatrixPusherRegistration {
            val normalizedOrigin = coreOrigin.trimEnd('/')
            return MatrixPusherRegistration(
                pushkey = pushkey,
                appId = appId,
                gatewayUrl = "$normalizedOrigin$GATEWAY_PATH",
                organisationId = organisationId,
                deviceDisplayName = deviceDisplayName,
                lang = lang,
                profileTag = profileTag,
            )
        }

        internal fun deleteJson(pushkey: String, appId: String): ByteArray = JsonObject().apply {
            addProperty("pushkey", pushkey)
            addProperty("app_id", appId)
            add("kind", com.google.gson.JsonNull.INSTANCE)
        }.toString().toByteArray(Charsets.UTF_8)
    }
}
