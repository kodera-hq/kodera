import Foundation
import KoderaDomain

/// An opaque, serialised grant (AppAuth's `OIDAuthState`) and the issuer it belongs to.
public struct StoredGrant: Equatable, Sendable {
    public let issuer: String
    public let archive: Data
    public let subject: String?
    public init(issuer: String, archive: Data, subject: String? = nil) {
        self.issuer = issuer
        self.archive = archive
        self.subject = subject
    }
    public static func == (lhs: StoredGrant, rhs: StoredGrant) -> Bool {
        lhs.issuer == rhs.issuer && lhs.archive == rhs.archive
    }
}

public final class FreshToken: @unchecked Sendable {
    public let accessToken: String
    public let grant: StoredGrant
    private let lock = NSLock()
    private var idToken: String?

    /// Copies of the result share one consumption, including across concurrent callers.
    public func takeIDToken() -> String? {
        lock.withLock {
            defer { idToken = nil }
            return idToken
        }
    }

    public init(accessToken: String, grant: StoredGrant, idToken: String? = nil) {
        self.idToken = idToken
        self.accessToken = accessToken
        self.grant = grant
    }
}

public enum AuthPrompt: String, Equatable, Sendable {
    case create = "create"
}

public enum BackendFailure: Error, Equatable, Sendable {
    case cancelled
    /// An OAuth error from the provider: the grant is no longer usable.
    case refused
    /// Network or presentation trouble: nothing about the grant is known.
    case unavailable
    case protocolViolation
}

/// The browser, token and revocation calls. `AppAuthBackend` is the production implementation;
/// tests substitute a fake so no browser or network is needed.
public protocol AuthorizationBackend: Sendable {
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure)
        -> StoredGrant
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?) async throws(BackendFailure) -> StoredGrant
    /// The browser step and code exchange of the sign-in `attempt` stands for, which `cancelAuthorization(_:)`
    /// can stop.
    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?,
                   attempt: SignInAttempt) async throws(BackendFailure) -> StoredGrant
    /// Stops `attempt`: closes its browser when it is open, and otherwise remembers it (one slot), so the
    /// browser never opens for it. True when the backend stopped or remembered it.
    func cancelAuthorization(_ attempt: SignInAttempt) async -> Bool
    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken
    /// Best effort: revoke the refresh token at the issuer's RFC 7009 endpoint, if it publishes one.
    /// Called by the explicit sign-out only.
    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async
    /// Returns the authenticated OIDC `sub` claim bound to `grant` (from the verified ID token).
    func authenticatedSubject(for grant: StoredGrant) -> String?
}

extension AuthorizationBackend {
    public func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?) async throws(BackendFailure) -> StoredGrant {
        try await authorize(issuer: issuer, configuration: configuration)
    }

    /// For backends that cannot cancel: the attempt is not tracked.
    public func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?,
                          attempt: SignInAttempt) async throws(BackendFailure) -> StoredGrant {
        try await authorize(issuer: issuer, configuration: configuration, prompt: prompt)
    }

    /// For backends that cannot cancel: nothing is marked.
    public func cancelAuthorization(_ attempt: SignInAttempt) async -> Bool {
        false
    }

    public func authenticatedSubject(for grant: StoredGrant) -> String? {
        grant.subject
    }
}
