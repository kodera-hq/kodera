package io.kodera.android.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.SignInAttempt
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.BackendException
import io.kodera.android.client.BackendFailure
import io.kodera.android.client.DiscoveredEndpoints
import io.kodera.android.client.FreshToken
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MatrixSsoRedirectRequest
import io.kodera.android.client.MatrixSsoTokenGrant
import io.kodera.android.client.Revocation
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.StoredGrant
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.DomainFailure
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.TrustPolicy
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.EndSessionRequest
import net.openid.appauth.EndSessionResponse
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse
import net.openid.appauth.browser.AnyBrowserMatcher
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.connectivity.ConnectionBuilder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONException
import org.json.JSONObject

/** Starts the browser intent AppAuth prepares; the Activity owns the result launcher. */
internal fun interface AuthorizationPresenter {
    /** On the main thread. False when no started Activity can present it. */
    fun present(intent: Intent): Boolean
}

/**
 * The browsers AppAuth may open sign-in in; its `BrowserSelector` picks one of them. Sign-in is the only
 * page the app opens in a browser.
 */
internal val SIGN_IN_BROWSERS: BrowserMatcher = AnyBrowserMatcher.INSTANCE

/** AppAuth's configuration for sign-in: [SIGN_IN_BROWSERS], [connections], and the issuer HTTPS check. */
internal fun appAuthConfiguration(loopback: LoopbackPolicy, connections: ConnectionBuilder): AppAuthConfiguration =
    AppAuthConfiguration.Builder()
        .setBrowserMatcher(SIGN_IN_BROWSERS)
        .setConnectionBuilder(connections)
        // A plain-HTTP issuer is only ever admitted in a debug build, for the local realm.
        .setSkipIssuerHttpsCheck(AppAuthChecks.skipIssuerHttpsCheck(loopback))
        .build()

/** Whether [intent] carries an AppAuth answer (a response or an error), as a completion intent does. */
internal fun carriesAuthorizationResult(intent: Intent?): Boolean = intent != null &&
    (intent.hasExtra(AuthorizationResponse.EXTRA_RESPONSE) ||
        intent.hasExtra(EndSessionResponse.EXTRA_RESPONSE) ||
        intent.hasExtra(AuthorizationException.EXTRA_EXCEPTION))

/**
 * AppAuth behind [AuthorizationBackend]: discovery from the admitted issuer, authorization code with
 * PKCE S256 in a Custom Tab (AppAuth's default browser matching, the browser's normal shared
 * session), the RFC 9207 `iss` check, the code exchange with AppAuth's ID token checks, refresh, and
 * RFC 7009 revocation. The security decisions themselves are [AppAuthChecks] and [ConnectionPolicy].
 *
 * Every AppAuth call runs on the main thread, where AppAuth delivers its callbacks; the blocking
 * methods wait for them on the caller's worker thread. Only the serialised `AuthState` leaves here.
 * The app holds one per process.
 */
internal class AppAuthBackend(
    context: Context,
    private val loopback: LoopbackPolicy,
    callbackHandler: MatrixSsoCallbackHandler = AndroidMatrixSsoCallbackHandler(context.applicationContext),
    private val receipts: IdTokenReceipts = IdTokenReceipts(),
    /** How long a worker waits for one main-thread call: [CALL_SECONDS], shorter in host tests. */
    private val callMillis: Long = CALL_SECONDS * 1000L,
    /** Runs on the worker once a main-thread call timed out, before the failure surfaces: a host-test seam. */
    private val afterMainTimeout: () -> Unit = {},
) : AuthorizationBackend,
    BrowserAuthorization {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val rotations = LateRotations()
    private val browser = BrowserStep<Intent>()
    private val matrixCallbackGuard = MatrixSsoCallbackGuard(callbackHandler)
    private var presenter: AuthorizationPresenter? = null
    private var closed = false
    /** Main thread only. */
    private var service: AuthorizationService? = null

    override fun attach(presenter: AuthorizationPresenter) { synchronized(lock) { this.presenter = presenter } }

    override fun detach(presenter: AuthorizationPresenter) {
        synchronized(lock) { if (this.presenter === presenter) this.presenter = null }
    }

    /**
     * The Activity result of the browser step. False when no open browser step waits for it: the
     * process was recreated while the browser was open (the request, its verifier and its nonce are
     * gone), or the sign-in was cancelled or timed out first.
     */
    override fun onAuthorizationResult(data: Intent?): Boolean = browser.deliver(data)

    override fun cancelAuthorization(): Boolean = browser.cancel()

    override fun cancelAuthorization(attempt: SignInAttempt): Boolean = browser.cancel(attempt)

    fun close() {
        synchronized(lock) { closed = true; presenter = null }
        browser.close()
        main.post { service?.dispose(); service = null }
    }

    override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant = authorize(issuer, configuration, null)

    override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?): StoredGrant =
        authorize(issuer, configuration, prompt, SignInAttempt())

    override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?, attempt: SignInAttempt): StoredGrant {
        // Claimed before discovery, so a cancel reaches every step of this sign-in.
        val claim = browser.claim(attempt) ?: throw failure(BackendFailure.UNAVAILABLE)
        try {
            return authorize(claim, issuer, configuration, prompt)
        } finally {
            browser.release(claim)
        }
    }

    private fun authorize(claim: BrowserStep.Claim<Intent>, issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?): StoredGrant {
        val discovered = onMain<AuthorizationServiceConfiguration> { call ->
            AuthorizationServiceConfiguration.fetchFromIssuer(Uri.parse(issuer.issuer), { found, error ->
                if (found != null) call.answer(found) else call.fail(classify(error))
            }, connections())
        }
        browser.ensureLive(claim)
        val document = discovered.discoveryDoc ?: throw failure(BackendFailure.PROTOCOL_VIOLATION)
        DiscoveredEndpoints.check(document.issuer, discovered.authorizationEndpoint.toString(),
            discovered.tokenEndpoint.toString(), issuer)
        // The builder generates state, nonce and a PKCE verifier; S256 is required, never plain.
        val request = AuthorizationRequest.Builder(discovered, configuration.clientId, ResponseTypeValues.CODE,
            Uri.parse(SignInConfiguration.REDIRECT_URI)).setScopes(configuration.scopes).apply {
                if (prompt != null) setPrompt(prompt.rawValue)
            }.build()
        AppAuthChecks.requireS256(request.codeVerifierChallengeMethod)
        browser.presenting(claim)
        browser.ensureLive(claim)
        val presented = onMain<Boolean>(onTimeout = { call -> browser.abandon(claim) { !call.isAnswered } }) { call ->
            browser.presentIfLive(claim) {
                if (call.isAbandoned) throw failure(BackendFailure.CANCELLED)
                val target = synchronized(lock) { presenter }
                call.answer(try { target?.present(authorizationService().getAuthorizationRequestIntent(request)) == true }
                    catch (_: ActivityNotFoundException) { false })
            }
        }
        if (!presented) throw failure(BackendFailure.UNAVAILABLE)
        // Bounded: a cancel, a fresh Activity that can never receive the result, or the step's limit ends it.
        val data = browser.await(claim)
        val response = AuthorizationResponse.fromIntent(data)
            ?: throw failure(classify(AuthorizationException.fromIntent(data)))
        AppAuthChecks.checkAuthorizationResponse(request.state, response.state,
            response.additionalParameters[AppAuthChecks.ISSUER_PARAMETER], issuer.issuer,
            AppAuthChecks.advertisesIssuerParameter(document.docJson.opt(AppAuthChecks.ISSUER_PARAMETER_SUPPORTED)))
        browser.ensureLive(claim)
        val state = AuthState(response, null)
        // An exchange that answers after the wait gave up is dropped, not revoked: only an explicit
        // sign-out revokes (see KoderaSignInService), and AppAuth's state goes with this call.
        val exchanged = onMain<AuthorizationException?> { call ->
            authorizationService().performTokenRequest(response.createTokenExchangeRequest()) { tokens, error ->
                state.update(tokens, error)
                call.answer(error)
            }
        }
        if (exchanged != null) throw failure(classify(exchanged))
        // A refused or cancelled exchange drops whatever it issued, and revokes nothing: Keycloak's
        // revocation would end this client's sessions for the member on every device.
        AppAuthChecks.checkTokenResponse(state.isAuthorized, state.accessToken, state.idToken)
        // Cancelled while the code was being exchanged: the member asked to stop, so nothing is kept.
        browser.ensureLive(claim)
        val subject = extractJwtSubject(state.idToken)
        return StoredGrant(issuer.issuer, GrantArchive(withoutIdToken(state).jsonSerializeString(), subject).encode(), subject)
    }

    /**
     * A forced refresh also yields the ID token the provider issued with it, once (see [IdTokenReceipts]).
     * The grant returned records that token's receipt; the sign-in service persists it before it returns
     * the rotated access token. No ID token is ever kept in the grant itself.
     */
    override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
        // A refresh that answered too late for its caller rotated the token; that state is the live one.
        val archive = GrantArchive.decode(rotations.peek(grant.state) ?: grant.state) ?: throw failure(BackendFailure.PROTOCOL_VIOLATION)
        val state = deserialize(archive.state) ?: throw failure(BackendFailure.PROTOCOL_VIOLATION)
        val previous = state.lastTokenResponse
        val priorSubject = grant.subject?.takeIf { it.isNotEmpty() } ?: archive.subject ?: subjectOf(state)
        if (forceRefresh) state.needsTokenRefresh = true
        val (token, error) = onMain<Pair<String?, AuthorizationException?>>(late = { (lateToken, lateError) ->
            if (lateToken != null && lateError == null) {
                val lateSubject = extractJwtSubject(state.lastTokenResponse?.idToken) ?: priorSubject
                rotations.record(grant.state, GrantArchive(withoutIdToken(state).jsonSerializeString(), lateSubject, archive.consumed).encode())
            }
        }) { call ->
            state.performActionWithFreshTokens(authorizationService()) { accessToken, _, problem -> call.answer(accessToken to problem) }
        }
        if (error != null) throw failure(AppAuthErrors.refreshOutcome(state.isAuthorized, error.error))
        val response = state.lastTokenResponse
        val candidate = if (forceRefresh && response !== previous) response?.idToken else null
        val subject = extractJwtSubject(response?.idToken) ?: priorSubject
        val (once, consumed) = receipts.admit(candidate, archive.consumed)
        val fresh = FreshToken(
            token ?: throw failure(BackendFailure.REFUSED),
            StoredGrant(grant.issuer, GrantArchive(withoutIdToken(state).jsonSerializeString(), subject, consumed).encode(), subject),
            once,
        )
        rotations.clear(grant.state)
        return fresh
    }

    override fun authenticatedSubject(grant: StoredGrant): String? {
        if (!grant.subject.isNullOrEmpty()) return grant.subject
        val archive = GrantArchive.decode(rotations.peek(grant.state) ?: grant.state) ?: return null
        return archive.subject ?: deserialize(archive.state)?.let(::subjectOf)
    }

    override fun authorizeMatrixSso(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = authorizeMatrixSso(request) {}

    override fun authorizeMatrixSso(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
        try {
            IssuerAdmission.validateOrigin(request.homeserverOrigin, loopback)
        } catch (_: DomainFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        AppAuthChecks.checkMatrixSsoRequest(request, loopback)
        return matrixCallbackGuard.beforeBrowser(request.callbackUri, loopback) { authorizeAdmittedMatrixSso(request, beforePresent) }
    }

    private fun authorizeAdmittedMatrixSso(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
        val claim = browser.claim() ?: throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
        return try {
            val endpointUri = Uri.parse("${request.homeserverOrigin}/_matrix/client/v3/login/sso/redirect")
            val serviceConfig = AuthorizationServiceConfiguration(endpointUri, endpointUri, null, endpointUri)
            val ssoRequest = EndSessionRequest.Builder(serviceConfig)
                .setState(request.state)
                .setAdditionalParameters(mapOf("redirectUrl" to request.callbackUri))
                .build()
            browser.presenting(claim)
            browser.ensureLive(claim)
            // The launch waits its turn on the main thread: the caller's last check runs there, right before the
            // browser shows, so an end recorded meanwhile (a sibling's `access-ended`) still shows nothing. The
            // claim is checked in the same critical section as cancellation: a step cancelled or timed out while
            // the launch was queued presents nothing (the call fails as cancelled).
            // A launch still queued when the wait gives up never shows: its claim is cancelled and released under
            // the step's lock, the one the launch checks it under, before the worker reports the timeout.
            val presented = onMain<Pair<Boolean, MatrixClientException?>>(
                onTimeout = { call -> browser.abandon(claim) { !call.isAnswered } },
            ) { call ->
                browser.presentIfLive(claim) {
                    if (call.isAbandoned) throw failure(BackendFailure.CANCELLED)
                    val stopped = try { beforePresent(); null } catch (error: MatrixClientException) { error }
                        catch (_: RuntimeException) { MatrixClientException(MatrixClientError.ACCESS_ENDED) }
                    if (stopped != null) {
                        call.answer(false to stopped)
                    } else {
                        val target = synchronized(lock) { presenter }
                        call.answer(
                            try {
                                (target?.present(authorizationService().getEndSessionRequestIntent(ssoRequest)) == true) to null
                            } catch (_: ActivityNotFoundException) {
                                false to null
                            }
                        )
                    }
                }
            }
            presented.second?.let { throw it }
            if (!presented.first) throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
            val data = browser.await(claim)
            val rawCallbackUri = data.data?.toString()
            // Immediately strip any single-use loginToken from the Activity result Intent.
            data.setData(null)
            data.removeExtra(EndSessionResponse.EXTRA_RESPONSE)

            val authErr = AuthorizationException.fromIntent(data)
            if (authErr != null) {
                val mapped = AppAuthChecks.matrixSsoBrowserFailure(classify(authErr))
                throw MatrixClientException(mapped)
            }
            if (rawCallbackUri == null) {
                throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE)
            }
            browser.ensureLive(claim)
            val grant = MatrixRoomClient.consumeSsoCallbackUri(rawCallbackUri, request.state, loopback)
            data.setData(Uri.parse(grant.redactedCallbackUri))
            grant
        } catch (err: MatrixClientException) {
            throw err
        } catch (backendErr: BackendException) {
            val mapped = AppAuthChecks.matrixSsoBrowserFailure(backendErr.failure)
            throw MatrixClientException(mapped)
        } finally {
            browser.release(claim)
        }
    }

    override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
        // Called only by an explicit sign-out. The latest rotation is the live token.
        val latest = rotations.peek(grant.state) ?: grant.state
        // A refresh of this grant still with the provider may yet rotate it: what that brings back is
        // dropped, never kept and never revoked (this revocation already ends the client's sessions).
        rotations.retire(grant.state)
        val state = GrantArchive.decode(latest)?.let { deserialize(it.state) } ?: return
        val token = state.refreshToken ?: return
        val endpoint = state.authorizationServiceConfiguration?.discoveryDoc?.docJson
            ?.optString(REVOCATION_ENDPOINT)?.takeIf { it.isNotEmpty() } ?: return
        try { Revocation.revoke(endpoint, token, configuration.clientId, issuer) } catch (_: RuntimeException) { }
    }

    private fun deserialize(json: String): AuthState? = AppAuthChecks.decodeOrNull(json) { AuthState.jsonDeserialize(it) }

    /** On the main thread only. Refused once closed, so a call that lands after [close] never leaks a service. */
    private fun authorizationService(): AuthorizationService {
        if (synchronized(lock) { closed }) throw failure(BackendFailure.UNAVAILABLE)
        return service ?: AuthorizationService(context, appAuthConfiguration(loopback, connections())).also { service = it }
    }

    private fun connections(): ConnectionBuilder = LoopbackAwareConnections(loopback)

    /**
     * Runs [block] on the main thread and waits for its single answer. Past [callMillis] the caller
     * gets "unavailable"; an answer that still arrives goes to [late] (on the main thread), so a
     * refresh that rotated the token is not silently lost. Without [late], a late answer is dropped.
     * [onTimeout] runs first when the wait gives up, while the call may still be answered: what it
     * stops (a queued launch) then never runs, and an answer that won the race is still taken.
     */
    private fun <T> onMain(
        late: ((T) -> Unit)? = null,
        onTimeout: ((MainCall<T>) -> Unit)? = null,
        block: (call: MainCall<T>) -> Unit,
    ): T {
        if (Looper.myLooper() == Looper.getMainLooper()) error("AppAuthBackend blocks; call it off the main thread")
        val call = MainCall<T>()
        main.post {
            try { block(call) }
            catch (error: BackendException) { call.fail(error.failure) }
            catch (_: RuntimeException) { call.fail(BackendFailure.PROTOCOL_VIOLATION) }
        }
        return try {
            call.await(callMillis, late, onTimeout?.let { stop -> { stop(call) } })
        } catch (error: BackendException) {
            if (call.isAbandoned) afterMainTimeout()
            throw error
        }
    }

    /** One main-thread call's answer, or its failure, handed to the waiting worker exactly once. */
    private class MainCall<T> {
        private val latch = CountDownLatch(1)
        private var answered = false
        private var abandoned: ((T) -> Unit)? = null
        private var value: T? = null
        private var refusal: BackendFailure? = null

        fun answer(result: T) {
            val late = synchronized(this) {
                if (answered) return
                answered = true
                value = result
                latch.countDown()
                abandoned
            }
            late?.invoke(result)
        }

        fun fail(kind: BackendFailure) {
            synchronized(this) {
                if (answered) return
                answered = true
                refusal = kind
                latch.countDown()
            }
        }

        val isAnswered: Boolean get() = synchronized(this) { answered }

        /** The waiting worker gave up on this call: whatever it would still start must not start. */
        val isAbandoned: Boolean get() = synchronized(this) { abandoned != null }

        fun await(millis: Long, late: ((T) -> Unit)?, onTimeout: (() -> Unit)? = null): T {
            val inTime = try { latch.await(millis, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
            // Outside this call's monitor: [onTimeout] takes the lock the main-thread block answers under.
            if (!inTime) onTimeout?.invoke()
            synchronized(this) {
                if (!answered) {
                    abandoned = late ?: {}
                    throw BackendException(BackendFailure.UNAVAILABLE)
                }
                refusal?.let { throw BackendException(it) }
                @Suppress("UNCHECKED_CAST") return value as T
            }
        }
    }

    internal companion object {
        /**
         * Each AppAuth step is one HTTP exchange, bounded by the connection's 15 s connect and 15 s
         * read timeouts; the rest is headroom for a busy main thread. A late refresh answer is kept:
         * see [onMain].
         */
        private const val CALL_SECONDS = 45L
        private const val REVOCATION_ENDPOINT = "revocation_endpoint"

        private fun failure(kind: BackendFailure) = BackendException(kind)

        private fun classify(error: AuthorizationException?): BackendFailure =
            if (error == null) BackendFailure.PROTOCOL_VIOLATION else AppAuthErrors.classify(error.type, error.code)

        internal fun extractJwtSubject(idToken: String?): String? =
            MatrixRoomClient.extractOidcJwtSubject(idToken)

        /**
         * The subject of a grant stored before its subject was recorded: its ID token's `sub`, or, when
         * no ID token is left, the `sub` of its JWT access token.
         */
        internal fun subjectOf(state: AuthState): String? =
            extractJwtSubject(state.idToken) ?: extractJwtSubject(state.accessToken)

        /**
         * AppAuth keeps its last token response verbatim, ID token included. The stored state keeps the
         * access token, its exact expiry, the (rotated) refresh token and the scope, never the ID token.
         */
        internal fun withoutIdToken(state: AuthState): AuthState {
            val response = state.lastTokenResponse ?: return state
            if (response.idToken == null) return state
            state.update(
                TokenResponse.Builder(response.request)
                    .setTokenType(response.tokenType)
                    .setAccessToken(response.accessToken)
                    .setAccessTokenExpirationTime(response.accessTokenExpirationTime)
                    .setRefreshToken(response.refreshToken)
                    .setScope(response.scope)
                    .setAdditionalParameters(response.additionalParameters)
                    .build(),
                null,
            )
            return state
        }
    }
}

/**
 * What this backend stores as a grant's `state`: AppAuth's `AuthState` JSON without any ID token, the
 * authenticated subject, and the digests of the unexpired ID tokens a forced refresh already handed
 * out. Grants stored by earlier versions are the bare `AuthState` JSON; they still decode, and their
 * subject is read from their tokens.
 */
internal class GrantArchive(val state: String, val subject: String?, val consumed: Map<String, Long> = emptyMap()) {
    fun encode(): String = JSONObject().apply {
        put(MARKER, VERSION)
        put(STATE, state)
        if (subject != null) put(SUBJECT, subject)
        put(CONSUMED, JSONObject().apply { for ((digest, expiry) in consumed.toSortedMap()) put(digest, expiry) })
    }.toString()

    override fun toString(): String = "GrantArchive(<redacted>)"

    companion object {
        private const val MARKER = "kodera_grant"
        private const val VERSION = 1
        private const val STATE = "state"
        private const val SUBJECT = "subject"
        private const val CONSUMED = "consumed"

        /** The archive, the bare `AuthState` JSON of an earlier version, or null for an unknown or broken archive. */
        fun decode(raw: String): GrantArchive? {
            val json = try { JSONObject(raw) } catch (_: JSONException) { return GrantArchive(raw, null) }
            if (!json.has(MARKER)) return GrantArchive(raw, null)
            return try {
                if (json.getInt(MARKER) != VERSION) return null
                val subject = if (json.has(SUBJECT)) json.getString(SUBJECT).takeIf { it.isNotEmpty() } else null
                val receipts = json.optJSONObject(CONSUMED)
                val consumed = HashMap<String, Long>()
                receipts?.keys()?.forEach { digest -> consumed[digest] = receipts.getLong(digest) }
                GrantArchive(json.getString(STATE), subject, consumed)
            } catch (_: JSONException) {
                null
            }
        }
    }
}

/**
 * Hands each ID token out at most once, across this process (concurrent refreshes) and across launches
 * (the persisted receipts of the grant). A receipt is the SHA-256 digest of the token and its `exp`;
 * receipts drop once expired, and a token with no future `exp` is never handed out.
 */
internal class IdTokenReceipts(private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L }) {
    private val lock = Any()
    private val handedOut = HashMap<String, Long>()

    /**
     * Whether [candidate] may be handed out, and the receipts to persist with the grant: [persisted]'s
     * unexpired ones, plus [candidate]'s.
     */
    fun admit(candidate: String?, persisted: Map<String, Long>): Pair<String?, Map<String, Long>> = synchronized(lock) {
        val now = clockSeconds()
        val receipts = persisted.filterValues { it > now }.toMutableMap()
        handedOut.values.removeAll { it <= now }
        var once: String? = null
        val expiry = candidate?.let(::expirySeconds)
        if (candidate != null && expiry != null && expiry > now) {
            val digest = digest(candidate)
            if (digest !in receipts && digest !in handedOut) once = candidate
            receipts[digest] = expiry
            handedOut[digest] = expiry
        }
        once to receipts
    }

    internal companion object {
        fun digest(token: String): String =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

        /** The JWT's integer `exp` claim, or null. */
        fun expirySeconds(token: String): Long? {
            val parts = token.split('.')
            if (parts.size != 3 || parts[1].isEmpty()) return null
            return try {
                val payload = Base64.getUrlDecoder().decode(parts[1])
                if (payload.size > 16_384) return null
                val exp = JSONObject(String(payload, Charsets.UTF_8)).opt("exp")
                (exp as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: JSONException) {
                null
            }
        }
    }
}

/** AppAuth's error space mapped onto the four outcomes the session owner acts on. Pure, host-tested. */
internal object AppAuthErrors {
    fun classify(type: Int, code: Int): BackendFailure = when (type) {
        AuthorizationException.TYPE_OAUTH_AUTHORIZATION_ERROR, AuthorizationException.TYPE_OAUTH_TOKEN_ERROR -> BackendFailure.REFUSED
        AuthorizationException.TYPE_GENERAL_ERROR -> when (code) {
            USER_CANCELED, PROGRAM_CANCELED -> BackendFailure.CANCELLED
            NETWORK_ERROR, SERVER_ERROR -> BackendFailure.UNAVAILABLE
            else -> BackendFailure.PROTOCOL_VIOLATION
        }
        else -> BackendFailure.PROTOCOL_VIOLATION
    }

    /**
     * A failed refresh signs out only on a real refusal: AppAuth marks the state unauthorized after an
     * OAuth error from the token endpoint, and the error is not a transient one. A malformed or
     * captive-portal response, an ID token rejected for clock skew, or an unreachable provider keeps
     * the session. (A state that cannot be deserialised is a protocol violation, and is wiped.)
     * Kept only until the next refresh, when the provider did answer: Keycloak rotates refresh tokens
     * with `refreshTokenMaxReuse` 0, so a response discarded here took the rotated token with it, and
     * the next refresh, with the old one, is refused and signs out.
     */
    fun refreshOutcome(stillAuthorized: Boolean, oauthError: String?): BackendFailure =
        if (!stillAuthorized && oauthError !in TRANSIENT_OAUTH_ERRORS) BackendFailure.REFUSED else BackendFailure.UNAVAILABLE

    private val TRANSIENT_OAUTH_ERRORS = setOf("temporarily_unavailable", "server_error")

    // AuthorizationException.GeneralErrors codes, which AppAuth does not publish as constants;
    // AppAuthErrorsTests pins each against the library.
    const val PROGRAM_CANCELED = 2
    const val USER_CANCELED = 1
    const val NETWORK_ERROR = 3
    const val SERVER_ERROR = 4
}

/**
 * HTTPS everywhere. Plain HTTP only to the exact loopback origins a debug build admits (and the debug
 * network security configuration lets through); a release build refuses it before any socket opens.
 * Redirects are never followed and nothing is cached.
 */
internal class LoopbackAwareConnections(private val loopback: LoopbackPolicy) : ConnectionBuilder {
    override fun openConnection(uri: Uri): HttpURLConnection = open(uri.toString())

    /**
     * The policy and the connection read the same parse of [url], so they cannot disagree on its
     * origin. Opens, never connects: host-testable.
     */
    fun open(url: String): HttpURLConnection {
        val parsed = try { URL(url) } catch (_: MalformedURLException) { throw IOException("Refused a malformed endpoint") }
        if (!ConnectionPolicy.admits(parsed.protocol, parsed.authority, loopback)) {
            throw IOException("Refused a connection outside the admitted schemes")
        }
        return (parsed.openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MILLIS
            readTimeout = TIMEOUT_MILLIS
            instanceFollowRedirects = false
            useCaches = false
        }
    }

    companion object {
        const val TIMEOUT_MILLIS = 15000
    }
}
