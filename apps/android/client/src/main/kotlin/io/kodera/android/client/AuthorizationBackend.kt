package io.kodera.android.client

import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.IssuerAdmission

/** An opaque, serialised grant (AppAuth's `AuthState` JSON) and the issuer it belongs to. Secret. */
class StoredGrant(val issuer: String, val state: String, val subject: String? = null) {
    override fun equals(other: Any?): Boolean = other is StoredGrant && issuer == other.issuer && state == other.state
    override fun hashCode(): Int = listOf(issuer, state).hashCode()
    override fun toString(): String = "StoredGrant(<redacted>)"
}

/**
 * A currently valid access token and the grant as it stands after any refresh. Secret.
 *
 * A forced refresh may also carry the ID token the provider just issued with it. It is handed out
 * once: the first [takeIdToken] returns it and every later call, from any thread, returns null. The
 * caller persists [grant] (which records that this ID token was issued) before using either token.
 */
class FreshToken(val accessToken: String, val grant: StoredGrant, idToken: String? = null) {
    private val idToken = java.util.concurrent.atomic.AtomicReference(idToken)

    /** The fresh ID token, once; null afterwards, or when the refresh brought none. */
    fun takeIdToken(): String? = idToken.getAndSet(null)

    override fun toString(): String = "FreshToken(<redacted>)"
}

enum class AuthPrompt(val rawValue: String) { CREATE("create") }

enum class BackendFailure {
    CANCELLED,
    /** An OAuth error from the provider: the grant is no longer usable. */
    REFUSED,
    /** Network or presentation trouble: nothing about the grant is known. */
    UNAVAILABLE,
    PROTOCOL_VIOLATION,
}

class BackendException(val failure: BackendFailure) : Exception(failure.name)

/**
 * The browser, token and revocation calls. The app's AppAuth adapter is the production
 * implementation; tests substitute a fake, so no browser or network is needed. Every method blocks.
 */
interface AuthorizationBackend {
    /** @throws BackendException */
    fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant
    fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?): StoredGrant =
        authorize(issuer, configuration)
    fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?, attempt: SignInAttempt): StoredGrant =
        authorize(issuer, configuration, prompt)
    fun cancelAuthorization(attempt: SignInAttempt): Boolean = false
    /** @throws BackendException */
    fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken
    /**
     * Best effort: revoke the refresh token at the issuer's RFC 7009 endpoint, if it publishes one.
     * Called for an explicit sign-out only (see [KoderaSignInService]).
     */
    fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration)

    /** Returns the authenticated OIDC `sub` claim bound to [grant] (from the verified ID token). */
    fun authenticatedSubject(grant: StoredGrant): String? = grant.subject
}

/** The checks a backend runs on the issuer's discovery document before any code or token moves. */
object DiscoveredEndpoints {
    /**
     * The document must name exactly the admitted issuer, and the endpoints that receive the code
     * and tokens must sit on its origin.
     * @throws BackendException with [BackendFailure.PROTOCOL_VIOLATION]
     */
    fun check(documentIssuer: String?, authorizationEndpoint: String, tokenEndpoint: String, issuer: AdmittedIssuer) {
        if (documentIssuer != issuer.issuer || !IssuerAdmission.sharesOrigin(authorizationEndpoint, issuer) ||
            !IssuerAdmission.sharesOrigin(tokenEndpoint, issuer)) {
            throw BackendException(BackendFailure.PROTOCOL_VIOLATION)
        }
    }
}
