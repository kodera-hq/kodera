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
) {
    /** Nonblocking reservation closes the UI-to-worker gap before the vault can be read and sealed. */
    fun reserveIssuer(issuer: String): () -> Unit {
        val counter = RESERVATIONS.computeIfAbsent(directory.absolutePath + "\n" + issuer) { java.util.concurrent.atomic.AtomicInteger() }
        counter.incrementAndGet()
        val released = java.util.concurrent.atomic.AtomicBoolean()
        return { if (released.compareAndSet(false, true)) counter.decrementAndGet(); Unit }
    }

    fun seal(intent: SignOutIntent) = synchronized(GATE) {
        validate(intent)
        val file = File(directory, name(intent))
        if (Files.exists(file.toPath())) { read(file); return@synchronized }
        write(file, intent)
    }

    fun pending(issuer: String? = null): List<SignOutIntent> = synchronized(GATE) {
        entries().map { read(it) }.filter { issuer == null || it.issuer == issuer }
    }

    /** No new exchange can overtake an unfinished sign-out, even for another member of this issuer. */
    fun <T> beforeExchange(issuer: String, grant: SignOutGrant?, block: () -> T): T = synchronized(GATE) {
        fun reserved() = (RESERVATIONS[directory.absolutePath + "\n" + issuer]?.get() ?: 0) > 0
        if (reserved() || !replay(issuer, grant) || reserved()) throw SignOutPendingException()
        block()
    }

    /** A single pass, with durable Retry-After state. Called at launch, reconnect, foreground and Retry. */
    fun replay(issuer: String? = null, grant: SignOutGrant? = null, waitForRetry: Boolean = false): Boolean = synchronized(GATE) {
        var complete = true
        for (file in entries()) {
            var intent = read(file)
            if (issuer != null && intent.issuer != issuer) continue
            if (clockMs() < intent.notBeforeMs) { complete = false; continue }
            try {
                if (!intent.matrixLogout) {
                    val bearer = grant?.takeIf { it.issuer == intent.issuer && it.subject == intent.subject }?.freshIdToken?.invoke()
                    if (bearer == null) {
                        if (intent.accessToken == null) { complete = false; continue }
                        intent = intent.fallback()
                        write(file, intent)
                    } else {
                        val answer = client.signOut(checkNotNull(intent.exchangeSignOutUrl), checkNotNull(intent.installationId), bearer)
                        if (answer.code == 204) { remove(file); continue }
                        if (answer.code == 503 && intent.unavailableCount == 0) {
                            val wait = (answer.retryAfterSeconds ?: 15L).coerceIn(1, 2_147_483_647L) * 1000L
                            write(file, intent.delayed(clockMs() + wait, 1))
                            if (waitForRetry && wait <= 60_000L) {
                                client.pause(wait, SessionFence())
                                return@synchronized replay(issuer, grant, waitForRetry)
                            }
                            complete = false
                            continue
                        }
                        // Persistent 503, rolled-back flag or unavailable owning route: step 2.
                        if (answer.code == 429) {
                            write(file, intent.delayed(clockMs() + (answer.retryAfterSeconds ?: 15L).coerceIn(1, 2_147_483_647L) * 1000L,
                                intent.unavailableCount))
                            complete = false
                            continue
                        }
                        if (intent.accessToken == null) { complete = false; continue }
                        intent = intent.fallback()
                        write(file, intent)
                    }
                }
                val token = intent.accessToken
                if (token != null && client.completeLogout(intent.homeserverOrigin, token)) remove(file)
                else complete = false
            } catch (_: IOException) { complete = false }
        }
        complete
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

    private fun entries(): List<File> {
        if (Files.notExists(directory.toPath())) return emptyList()
        return (directory.listFiles() ?: throw TokenStoreException("sign-out intents unreadable"))
            .filter { it.name.endsWith(".sealed") }.sortedBy { it.name }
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
        directory.parentFile?.parentFile?.let(RustSessionVault::fsync)
        directory.parentFile?.let(RustSessionVault::fsync)
        val pending = File(directory, file.name + ".pending")
        FileOutputStream(pending).use { it.write(sealed); it.fd.sync() }
        Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        RustSessionVault.fsync(directory)
    }

    private fun remove(file: File) = storage {
        Files.delete(file.toPath())
        RustSessionVault.fsync(directory)
    }

    private inline fun <T> storage(block: () -> T): T = try { block() }
    catch (_: Exception) { throw TokenStoreException("sign-out intents unavailable") }

    private companion object {
        val GATE = Any()
        val RESERVATIONS = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    }
}
