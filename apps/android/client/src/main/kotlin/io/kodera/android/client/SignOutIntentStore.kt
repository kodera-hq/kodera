package io.kodera.android.client

import com.google.gson.Gson
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** Only the credentials needed to finish this particular device's outstanding revocation. */
class SignOutIntent(
    val issuer: String,
    val subject: String,
    val homeserverOrigin: String,
    val serverName: String,
    val exchangeSignOutUrl: String? = null,
    val installationId: String? = null,
    val accessToken: String? = null,
    val matrixLogout: Boolean = exchangeSignOutUrl == null,
    val unavailableCount: Int = 0,
    val notBeforeMs: Long = 0,
) {
    override fun toString() = "SignOutIntent(<redacted>)"
    fun fallback() = SignOutIntent(issuer, subject, homeserverOrigin, serverName, accessToken = accessToken, matrixLogout = true)
    fun delayed(until: Long, count: Int) = SignOutIntent(issuer, subject, homeserverOrigin, serverName,
        exchangeSignOutUrl, installationId, accessToken, matrixLogout, count, until)
}

/** An authenticated realm owner; refreshing it must return a token of the named subject only. */
class SignOutGrant(val issuer: String, val subject: String, val freshIdToken: () -> String?) {
    override fun toString() = "SignOutGrant(<redacted>)"
}

class SignOutPendingException : Exception("sign-out pending")

/**
 * Independent of the session vault's keys and lifetime. One AEAD file per intent; appending another
 * account or installation never replaces an unfinished entry. All instances share the process gate,
 * including replay and the start of an exchange. Unreadable records fail closed, never disappear.
 */
class SignOutIntentStore(
    private val directory: File,
    private val keys: SessionKeys,
    private val client: MatrixSessionExchangeClient,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
    private val sync: (File) -> Unit = RustSessionVault::fsync,
) {
    private fun issuerState(issuer: String): IssuerState =
        RESERVATIONS.computeIfAbsent(directory.absolutePath + "\n" + issuer) { IssuerState() }

    /** Publishes retirement without making the main thread wait for a disk operation. */
    fun reserveIssuer(issuer: String): () -> Unit {
        val state = issuerState(issuer)
        synchronized(state) { state.generation++; state.reservations++ }
        var released = false
        return { synchronized(state) { if (!released) { released = true; state.reservations-- } } }
    }

    fun seal(intent: SignOutIntent) = synchronized(GATE) {
        validate(intent)
        val file = File(directory, name(intent))
        if (Files.exists(file.toPath())) { read(file); storage { syncParents(); sync(directory) }; return@synchronized }
        write(file, intent)
    }

    fun pending(issuer: String? = null): List<SignOutIntent> = synchronized(GATE) {
        entries().map { read(it) }.filter { issuer == null || it.issuer == issuer }
    }

    /** Returns true only for the attempt that created this durable admission. */
    fun admit(intent: SignOutIntent): Boolean = synchronized(GATE) {
        validate(intent)
        val file = File(directory, name(intent).removeSuffix(".sealed") + ".admission")
        // A later failure must never delete the record of an earlier request.
        if (!Files.notExists(file.toPath())) {
            read(file)
            storage { syncParents(); sync(directory) }
            return@synchronized false
        }
        try { write(file, intent) } catch (error: TokenStoreException) {
            // This attempt has yet to send, and no older admission was present.
            runCatching { remove(file) }
            throw error
        }
        true
    }

    fun admissions(issuer: String? = null): List<SignOutIntent> = synchronized(GATE) {
        entries(".admission").map(::read).filter { issuer == null || it.issuer == issuer }
    }

    fun forgetAdmission(intent: SignOutIntent) = synchronized(GATE) {
        val file = File(directory, name(intent).removeSuffix(".sealed") + ".admission")
        if (file.exists()) remove(file)
    }

    /** The caller persists each attempted send through the supplied guard, outside the replay and deadline reads. */
    fun <T> beforeExchange(issuer: String, grant: SignOutGrant?, fence: SessionFence = SessionFence(),
        block: (admit: (SignOutIntent, SessionFence) -> Boolean) -> T): T {
        val state = issuerState(issuer)
        val generation = synchronized(state) {
            if (state.reservations != 0) throw SignOutPendingException()
            state.generation
        }
        if (!replay(issuer, grant, fence = fence)) throw SignOutPendingException()
        fun checkReservation() {
            if (pending(issuer).isNotEmpty()) throw SignOutPendingException()
            synchronized(state) {
                if (state.reservations != 0 || state.generation != generation) throw SignOutPendingException()
            }
        }
        synchronized(GATE) { checkReservation() }
        return block { intent, attemptFence ->
            require(intent.issuer == issuer)
            synchronized(GATE) {
                attemptFence.checkActive()
                // If retirement starts after this check, its snapshot still waits for the admitted write.
                checkReservation()
                admit(intent)
            }
        }
    }

    /** Claims serialize each intent, without holding the disk gate during network calls or sleeps. */
    fun replay(issuer: String? = null, grant: SignOutGrant? = null, waitForRetry: Boolean = false,
        grantDefinitelyAbsent: Boolean = false, subject: String? = null, fence: SessionFence = SessionFence()): Boolean {
        val files = synchronized(GATE) { entries() }
        var retryWait = 0L
        for (file in files) {
            val claimed = synchronized(GATE) { CLAIMS.add(file.absolutePath) }
            if (!claimed) continue
            try {
                fence.checkActive()
                var intent = synchronized(GATE) { if (file.exists()) read(file) else null } ?: continue
                if ((issuer != null && intent.issuer != issuer) || (subject != null && intent.subject != subject) ||
                    clockMs() < intent.notBeforeMs) continue
                // Compare the authenticated current value before every mutation. No stale update can
                // resurrect a removed intent or overwrite a later deadline.
                fun update(next: SignOutIntent?): Boolean = synchronized(GATE) {
                    if (!file.exists() || Gson().toJson(read(file)) != Gson().toJson(intent)) false
                    else { if (next == null) remove(file) else write(file, next); true }
                }
                if (!intent.matrixLogout) {
                    val bearer = grant?.takeIf { it.issuer == intent.issuer && it.subject == intent.subject }
                        ?.freshIdToken?.invoke()
                    if (bearer == null && !grantDefinitelyAbsent) continue
                    if (bearer != null) {
                        val answer = client.signOut(checkNotNull(intent.exchangeSignOutUrl), checkNotNull(intent.installationId), bearer, fence)
                        if (answer.code == 204) { update(null); continue }
                        if ((answer.code == 503 && intent.unavailableCount == 0) || answer.code == 429) {
                            val wait = (answer.retryAfterSeconds ?: 15L).coerceIn(1, 2_147_483_647L) * 1000L
                            val count = if (answer.code == 503) 1 else intent.unavailableCount
                            if (update(intent.delayed(clockMs() + wait, count)) && waitForRetry && wait <= 60_000L)
                                retryWait = maxOf(retryWait, wait)
                            continue
                        }
                        if (answer.code !in listOf(404, 405, 503)) continue
                    }
                    if (intent.accessToken == null) continue
                    val fallback = intent.fallback()
                    if (!update(fallback)) continue
                    intent = fallback
                }
                val token = intent.accessToken
                if (token != null && client.completeLogout(intent.homeserverOrigin, token, fence)) update(null)
            } catch (_: IOException) { /* Keep the same step after an offline failure. */ }
            catch (error: MatrixClientException) {
                if (error.reason != MatrixClientError.TRY_LATER) throw error
            } finally { synchronized(GATE) { CLAIMS.remove(file.absolutePath) } }
        }
        if (retryWait > 0) {
            client.pause(retryWait, fence)
            return replay(issuer, grant, false, grantDefinitelyAbsent, subject, fence)
        }
        return pending(issuer).none { subject == null || it.subject == subject }
    }

    private fun validate(intent: SignOutIntent) {
        try {
            require(intent.issuer.isNotBlank() && intent.subject.isNotBlank() && intent.serverName.isNotBlank())
            IssuerAdmission.validateOrigin(intent.homeserverOrigin, loopback)
            if (intent.exchangeSignOutUrl != null) {
                val endpoint = MatrixSessionExchangeEndpoint.validate(intent.exchangeSignOutUrl.removeSuffix("/sign-out"), intent.serverName)
                require(endpoint != null && endpoint.signOutUrl == intent.exchangeSignOutUrl && endpoint.homeserverOrigin == intent.homeserverOrigin)
                require(!intent.installationId.isNullOrBlank())
            }
            require(intent.matrixLogout || intent.exchangeSignOutUrl != null)
            require(intent.accessToken == null || intent.accessToken.length in 1..4096 && intent.accessToken.all { it.code in 0x21..0x7e })
        } catch (_: IllegalArgumentException) { throw TokenStoreException("sign-out intent refused") }
    }

    private fun name(intent: SignOutIntent): String = MessageDigest.getInstance("SHA-256")
        .digest(Gson().toJson(listOf(intent.issuer, intent.subject, intent.homeserverOrigin, intent.serverName,
            intent.installationId, intent.accessToken)).toByteArray()).joinToString("") { "%02x".format(it) } + ".sealed"

    private fun entries(suffix: String = ".sealed"): List<File> {
        if (Files.notExists(directory.toPath())) return emptyList()
        return (directory.listFiles() ?: throw TokenStoreException("sign-out intents unreadable"))
            .filter { it.name.endsWith(suffix) }.sortedBy { it.name }
    }

    private fun read(file: File): SignOutIntent = storage {
        val bytes = file.readBytes()
        require(bytes.size in 29..65536)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(keys.existing()), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(file.name.toByteArray())
        val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
        try { Gson().fromJson(String(plaintext, Charsets.UTF_8), SignOutIntent::class.java).also(::validate) }
        finally { plaintext.fill(0) }
    }

    private fun write(file: File, intent: SignOutIntent) = storage {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        cipher.updateAAD(file.name.toByteArray())
        val plaintext = Gson().toJson(intent).toByteArray()
        val sealed = try { cipher.iv + cipher.doFinal(plaintext) } finally { plaintext.fill(0) }
        require(sealed.size <= 65536)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("no directory")
        // Sync parents on every write: a previous process may have crashed after mkdir/rename.
        syncParents()
        val pending = File(directory, file.name + ".pending")
        FileOutputStream(pending).use { it.write(sealed); it.fd.sync() }
        Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        sync(directory)
    }

    private fun syncParents() {
        directory.parentFile?.parentFile?.let(sync)
        directory.parentFile?.let(sync)
    }

    private fun remove(file: File) = storage {
        Files.delete(file.toPath())
        sync(directory)
    }

    private inline fun <T> storage(block: () -> T): T = try { block() }
    catch (_: Exception) { throw TokenStoreException("sign-out intents unavailable") }

    private class IssuerState(var generation: Long = 0, var reservations: Int = 0)

    private companion object {
        val GATE = Any()
        val CLAIMS = HashSet<String>()
        val RESERVATIONS = java.util.concurrent.ConcurrentHashMap<String, IssuerState>()
    }
}
