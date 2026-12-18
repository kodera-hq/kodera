import Foundation
import KoderaClient
import KoderaDomain

/// The protected sign-in configuration: the platform's public client, the issuer origins this build
/// admits and whether a loopback development origin may be one of them.
public struct SignInConfiguration: Equatable, Sendable {
    /// RFC 8252 private-use scheme, the bundle identifier. Fixed by the app, never derived or configured.
    public static let redirectURI = "io.kodera.app:/oauth2redirect"
    /// Keycloak adds the client's default scopes (basic, acr, profile, email, web-origins) itself.
    public static let baseScopes = ["openid"]
    /// The native client's one optional scope, requested only when the build enables it.
    public static let offlineAccessScope = "offline_access"

    public let clientID: String
    public let admittedIssuerOrigins: Set<String>
    public let loopback: LoopbackPolicy
    /// From the `KODERA_OFFLINE_ACCESS` build setting, off unless set. On, the refresh token is an offline
    /// token (idle 14 days, max 90, rotated with reuse detection), so a member stays signed in across days
    /// without a browser round trip. Off, as the organisation realms are configured for now (I-2), the
    /// session lasts as long as the realm's SSO session. Either way a refused refresh returns to sign-in.
    public let offlineAccess: Bool

    /// What the authorization request asks for.
    public var scopes: [String] {
        offlineAccess ? Self.baseScopes + [Self.offlineAccessScope] : Self.baseScopes
    }

    public init(clientID: String, admittedIssuerOrigins: Set<String>, loopback: LoopbackPolicy,
                offlineAccess: Bool = false) throws(SignInFailure) {
        guard (1...128).contains(clientID.utf8.count),
              clientID.utf8.allSatisfy({ $0 > 32 && $0 < 127 }), !admittedIssuerOrigins.isEmpty else {
            throw .notConfigured
        }
        for origin in admittedIssuerOrigins {
            do { try IssuerAdmission.validateOrigin(origin, loopback: loopback) } catch { throw .notConfigured }
        }
        self.clientID = clientID
        self.admittedIssuerOrigins = admittedIssuerOrigins
        self.loopback = loopback
        self.offlineAccess = offlineAccess
    }

    func admit(_ issuer: String) throws(SignInFailure) -> AdmittedIssuer {
        do { return try IssuerAdmission.admit(issuer: issuer, admittedOrigins: admittedIssuerOrigins, loopback: loopback) }
        catch { throw .untrustedIssuer }
    }
}

/// A signed-in session as the interface sees it. It carries no token.
public struct Session: Equatable, Sendable {
    public let issuer: String
    public let realm: String
}

public enum SignInFailure: Error, Equatable, Sendable {
    case notConfigured
    /// The issuer is not on an origin this build admits; nothing was opened.
    case untrustedIssuer
    case cancelled
    case inProgress
    /// The identity provider could not be reached, or no window could present the browser.
    case identityUnavailable
    /// The provider refused the request, or answered outside the protocol.
    case refused
    /// The session could not be written to the Keychain; nothing is kept.
    case storage
    /// The sign-in did not complete, and the grant it was to replace ended but could not be deleted from
    /// the Keychain. The caller makes the next launch wipe it before anything is restored.
    case sessionNotWiped
}

/// One sign-in attempt, compared by identity and carrying no data. The caller creates one per attempt and
/// keeps it as its ticket: the same object starts the attempt (`signIn(issuer:prompt:attempt:)`) and cancels
/// it (`cancelSignIn(_:)`), so a cancel can never reach another attempt.
public final class SignInAttempt: Sendable {
    public init() {}
}

/// Outcome of switching the active OIDC issuer without opening a browser.
public enum IssuerSwitchOutcome: Equatable, Sendable {
    case switched(Session, subject: String?)
    case reauthRequired
    case transientStorageFailure
    case superseded
}

/// What the app asks of sign-in. The AppAuth implementation sits behind it, so the interface and the
/// tests never touch AppAuth.
public protocol SignInService: AccessTokenProvider {
    var supportsMultiIssuer: Bool { get }
    func signIn(issuer: String) async throws(SignInFailure) -> Session
    func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session
    /// The sign-in `attempt` stands for. The app starts every sign-in with this one, so it can cancel it.
    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session
    /// Multi-issuer sign-in fenced by a captured `globalRetirementGeneration`.
    func signIn(
        issuer: String,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        expectedGlobalRetirementGeneration: UInt64?
    ) async throws(SignInFailure) -> Session
    /// Stops `attempt`. True when it stores nothing and its browser never opens or is closed: it was
    /// running and had stored nothing, it already ended without storing, or it has not started yet (it is
    /// then refused when it starts). False when it had already stored its grant: nothing is marked, and the
    /// attempt ends signed in.
    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool
    /// Cancels whichever authorization attempt is currently running (if not yet stored).
    func cancelRunningAuthorization() async
    /// The session left in the Keychain by a previous launch, if it is still admissible. No network.
    func restore() async -> Session?
    /// Launch: `restore()`, then one silent forced refresh. A refused refresh (revoked, member removed,
    /// expired) has purged everything and yields nil, back to sign-in; an unreachable provider keeps the session.
    /// Throws when the refusal's wipe could not delete the stored copy.
    func resume() async throws(SessionNotWiped) -> Session?
    func freshAccessToken() async throws(AccessTokenFailure) -> String
    /// Returns the authenticated OIDC `sub` identity claim for the active session, if available.
    func authenticatedSubject() async -> String?
    /// `listener` is told once for each session the service ends, with which session and why, and never for
    /// a call that ended nothing. It must not block. The paths it covers, and the wipes it does not report,
    /// are listed on `KoderaSignInService.addSessionEndedListener(_:)`.
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async
    /// Switches the active issuer to a stored per-issuer grant without opening a browser.
    func switchIssuer(to issuer: String, shouldCommit: @escaping @Sendable () -> Bool) async -> IssuerSwitchOutcome
    /// Signs out and revokes ONLY the given issuer without disturbing sibling stored issuers.
    func signOutIssuer(_ issuer: String) async -> Bool
    /// Retries wiping `issuer` ONLY if it is still queued in `pendingRetireIssuers` (never deletes a
    /// freshly reauthenticated session).
    func retryPendingRetireIssuer(_ issuer: String) async -> Bool
    /// Signs out and wipes ALL stored issuers and returns true iff storage was confirmed wiped.
    func signOutAllStrict() async -> Bool
    /// Lock-free global retirement barrier: bumps `globalRetirementGeneration` so racing sign-ins,
    /// refreshes, and issuer switches fail closed before publishing a replacement owner.
    func beginGlobalSignOut(retiringOwner: UInt64?)
    func currentGlobalRetirementGeneration() -> UInt64
    func currentOwnerGenerationSnapshot() -> UInt64?
    func accessToken(forceRefresh: Bool, owner: UInt64) async throws(AccessTokenFailure) -> AccessToken
    func seedPendingRetireIssuers(_ issuers: Set<String>) async
    func pendingRetireIssuersSnapshot() async -> Set<String>
    func hasStoredGrant(issuer: String) async -> Bool
    func storedIssuers() async -> Set<String>
    func storedSubject(forIssuer issuer: String) async -> String?
}

/// Binds a `CoreRequester` to the exact owner generation that entered the workspace so a queued
/// old-space requester can never receive a replacement issuer's token or end a fresh issuer's grant.
public struct OwnerBoundAccessTokenProvider: AccessTokenProvider, Sendable {
    private let service: any SignInService
    public let owner: UInt64
    public let issuer: String?

    public init(service: any SignInService, owner: UInt64, issuer: String? = nil) {
        self.service = service
        self.owner = owner
        self.issuer = issuer
    }

    public func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        try await service.accessToken(forceRefresh: forceRefresh, owner: owner)
    }

    public func signOut() async throws(SessionNotWiped) {
        // Opus P2 #5: In multi-issuer mode, NEVER trigger global wipe-all via an owner-scoped token provider.
        if service.supportsMultiIssuer {
            guard let issuer else { throw SessionNotWiped() }
            guard await service.signOutIssuer(issuer) else { throw SessionNotWiped() }
            return
        }
        try await service.signOut()
    }

    public func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        guard session == owner else { return }
        try await service.endSessionLocally(servedBy: owner)
    }
}

/// Why the sign-in service ended a session. The names match Android's `SessionEndCause`.
public enum SessionEndCause: Equatable, Sendable {
    /// The member's sign-out (`signOut()`), or the sign-in that took over one still waiting for a refresh.
    /// The only cause that revoked the grant at the provider.
    case explicitSignOut
    /// The provider refused a refresh.
    case refreshRefused
    /// Core refused a freshly refreshed token: its second 401 (`endSessionLocally(servedBy:)`).
    case endedByServer
    /// A sign-in replaced a session held in memory or a readable stored copy, before its browser opened.
    case replaced
    /// `restore()` found a stored copy it cannot use: unreadable, or for an issuer this build no longer admits.
    case unusableStoredCopy
    /// Any other end: a rotated grant the Keychain could not keep.
    case other
}

/// One ended session, as the session-ended listeners hear of it.
public struct SessionEnded: Equatable, Sendable {
    /// The ended session's identity: the `session` its access tokens carried (`AccessToken.session`), the
    /// generation the service fences on. Each ended session in one process has its own.
    public let session: UInt64
    public let cause: SessionEndCause

    public init(session: UInt64, cause: SessionEndCause) {
        self.session = session
        self.cause = cause
    }
}

extension SignInService {
    public var supportsMultiIssuer: Bool { false }

    public func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer)
    }

    /// For services that cannot cancel: the attempt is not tracked.
    public func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure)
        -> Session {
        try await signIn(issuer: issuer, prompt: prompt)
    }

    public func signIn(
        issuer: String,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        expectedGlobalRetirementGeneration: UInt64?
    ) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: prompt, attempt: attempt)
    }

    /// For services that cannot cancel: nothing is marked.
    public func cancelSignIn(_ attempt: SignInAttempt) async -> Bool {
        false
    }

    public func cancelRunningAuthorization() async {}

    public func freshAccessToken() async throws(AccessTokenFailure) -> String {
        try await accessToken(forceRefresh: false).value
    }

    public func authenticatedSubject() async -> String? {
        nil
    }

    public func switchIssuer(
        to issuer: String,
        shouldCommit: @escaping @Sendable () -> Bool = { true }
    ) async -> IssuerSwitchOutcome {
        .reauthRequired
    }

    public func signOutIssuer(_ issuer: String) async -> Bool { false }

    public func retryPendingRetireIssuer(_ issuer: String) async -> Bool { true }

    public func signOutAllStrict() async -> Bool {
        do throws(SessionNotWiped) {
            try await signOut()
            return true
        } catch {
            return false
        }
    }

    public func beginGlobalSignOut(retiringOwner: UInt64?) {}

    public func currentGlobalRetirementGeneration() -> UInt64 { 0 }

    public func currentOwnerGenerationSnapshot() -> UInt64? { nil }

    public func accessToken(forceRefresh: Bool, owner: UInt64) async throws(AccessTokenFailure) -> AccessToken {
        try await accessToken(forceRefresh: forceRefresh)
    }

    public func seedPendingRetireIssuers(_ issuers: Set<String>) async {}

    public func pendingRetireIssuersSnapshot() async -> Set<String> { [] }

    public func hasStoredGrant(issuer: String) async -> Bool { false }

    public func storedIssuers() async -> Set<String> { [] }

    public func storedSubject(forIssuer issuer: String) async -> String? { nil }
}
