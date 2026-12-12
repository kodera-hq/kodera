package io.kodera.android.auth

import android.content.Intent
import io.kodera.android.client.SignInAttempt
import io.kodera.android.client.BackendException
import io.kodera.android.client.BackendFailure
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixSsoRedirectRequest
import io.kodera.android.client.MatrixSsoTokenGrant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What the session owner asks of the browser step. [AppAuthBackend] in the app; a fake in host tests. */
internal interface BrowserAuthorization {
    fun attach(presenter: AuthorizationPresenter)
    fun detach(presenter: AuthorizationPresenter)
    /** The browser step's Activity result. False when no open browser step waits for it. */
    fun onAuthorizationResult(data: Intent?): Boolean
    /** Cancels the sign-in in flight, at whatever step it is. False when there is none. */
    fun cancelAuthorization(): Boolean
    /** Launches the Synapse OIDC SSO browser flow and returns the single-use `loginToken` grant. */
    fun authorizeMatrixSso(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = authorizeMatrixSso(request) {}

    /**
     * [authorizeMatrixSso], with [beforePresent] run on the main thread immediately before the browser shows:
     * a throw from it stops the sign-in with nothing shown. It must not block.
     */
    fun authorizeMatrixSso(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
        throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
    }
}

/**
 * The one sign-in that may hold the browser at a time, and the bounded wait for its answer. Pure JVM,
 * so host tests drive it with strings; the AppAuth adapter holds one for Activity results.
 *
 * A sign-in claims the step before discovery and releases it after the code exchange, so [cancel]
 * reaches it at every step. Only a claim whose browser is open takes an answer: a result left over
 * from an earlier sign-in is never read as this one's.
 */
internal class BrowserStep<T : Any>(private val limitMillis: Long = LIMIT_MILLIS) {
    class Claim<V : Any> internal constructor(internal val attempt: SignInAttempt?) {
        internal val answered = CountDownLatch(1)
        internal var result: V? = null
        internal var awaiting = false
        @Volatile var cancelled = false
            internal set
    }

    private val lock = Any()
    private var current: Claim<T>? = null
    private var closed = false
    private var preCancelled: SignInAttempt? = null

    /** This sign-in's claim; null when the step is closed or another sign-in holds it. */
    fun claim(attempt: SignInAttempt? = null): Claim<T>? = synchronized(lock) {
        if (attempt != null && preCancelled === attempt) {
            preCancelled = null
            throw BackendException(BackendFailure.CANCELLED)
        }
        if (closed || current != null) null else Claim<T>(attempt).also { current = it }
    }

    /** Cancellation and the actual main-thread presentation share this critical section. */
    fun <R> presentIfLive(claim: Claim<T>, present: () -> R): R = synchronized(lock) {
        ensureLive(claim)
        if (current !== claim) throw BackendException(BackendFailure.CANCELLED)
        claim.awaiting = true
        present()
    }

    fun cancel(attempt: SignInAttempt): Boolean = synchronized(lock) {
        if (current?.attempt === attempt) cancel()
        else { preCancelled = attempt; true }
    }

    /** The browser is about to open for [claim]: from now on an answer is its own. */
    fun presenting(claim: Claim<T>) {
        synchronized(lock) { if (current === claim && !claim.cancelled) claim.awaiting = true }
    }

    /** The browser's answer. False when no claim with an open browser waits for it. */
    fun deliver(result: T?): Boolean = synchronized(lock) {
        val waiting = current
        if (waiting == null || !waiting.awaiting) false
        else {
            waiting.awaiting = false
            waiting.result = result
            waiting.answered.countDown()
            true
        }
    }

    /** Cancels the claim in flight at whatever step it is. False when there is none to cancel. */
    fun cancel(): Boolean = synchronized(lock) {
        val waiting = current
        if (waiting == null || waiting.cancelled) false
        else {
            waiting.cancelled = true
            waiting.awaiting = false
            waiting.answered.countDown()
            true
        }
    }

    /** No claim is granted again, and the one in flight is cancelled. */
    fun close() {
        synchronized(lock) { closed = true }
        cancel()
    }

    /**
     * Waits for the browser's answer to [claim], at most [limitMillis]. Past it the claim is cancelled,
     * so an answer that still arrives is not taken (the interface reports an interrupted sign-in).
     * @throws BackendException with [BackendFailure.CANCELLED] when cancelled, timed out or answered
     *   without data.
     */
    fun await(claim: Claim<T>): T {
        val answered = try { claim.answered.await(limitMillis, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        val result = synchronized(lock) {
            claim.awaiting = false
            if (!answered) claim.cancelled = true
            if (claim.cancelled) null else claim.result
        }
        return result ?: throw BackendException(BackendFailure.CANCELLED)
    }

    /** Between a sign-in's steps: refuses to go on once [claim] was cancelled. */
    fun ensureLive(claim: Claim<T>) {
        if (claim.cancelled) throw BackendException(BackendFailure.CANCELLED)
    }

    /**
     * The worker stopped waiting for [claim]'s queued launch: unless [unanswered] says the launch already ran,
     * the claim is cancelled and released here, under the lock [presentIfLive] checks it under, so the launch
     * shows nothing when it runs. False when the launch already answered (its answer stands).
     */
    fun abandon(claim: Claim<T>, unanswered: () -> Boolean): Boolean = synchronized(lock) {
        if (!unanswered()) return false
        claim.cancelled = true
        claim.awaiting = false
        claim.answered.countDown()
        if (current === claim) current = null
        true
    }

    /** The sign-in is over, whatever its outcome: the step is free for the next one. */
    fun release(claim: Claim<T>) {
        synchronized(lock) { if (current === claim) current = null }
    }

    companion object {
        /**
         * How long the browser step may stay open. A member who closes the tab answers at once
         * (AppAuth reports a cancel); this bounds the case where no answer ever comes. Parity with
         * kodera-ios's browser watchdog.
         */
        const val LIMIT_MILLIS = 600_000L
    }
}
