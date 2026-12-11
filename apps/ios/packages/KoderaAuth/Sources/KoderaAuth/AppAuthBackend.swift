import Foundation
import CryptoKit
@preconcurrency import AppAuth
import KoderaDomain
#if canImport(UIKit)
import UIKit
#endif

/// AppAuth behind `AuthorizationBackend`: discovery from the admitted issuer, authorization code with
/// PKCE S256 in a non-ephemeral `ASWebAuthenticationSession`, the RFC 9207 `iss` check, the code exchange
/// (with AppAuth's ID token checks, an ID token being required), refresh, and RFC 7009 revocation. Every
/// AppAuth request goes out on a `HardenedSession`. Every AppAuth object stays on the main actor; only the
/// archived `OIDAuthState` leaves it.
@MainActor
public final class AppAuthBackend: AuthorizationBackend {
    private struct GrantArchive: Codable {
        let state: Data
        let subject: String?
        let consumed: [String: TimeInterval]
    }

    // Only digests of unexpired tokens, to cover concurrent refreshes of the same grant.
    private var consumed: [String: TimeInterval] = [:]
    /// Which attempt the browser step serves, and its cancel.
    private let gate = BrowserAttemptGate()
    #if os(iOS)
    public typealias Presenter = @MainActor () -> UIViewController?
    private let presenter: Presenter
    private var flow: (any OIDExternalUserAgentSession)?

    /// `presenter` returns the view controller the browser sheet is presented from.
    public init(presenter: @escaping Presenter) {
        self.presenter = presenter
        Self.hardenNetworking()
    }
    #else
    public init() {
        Self.hardenNetworking()
    }
    #endif

    private static var networkHardened = false

    /// AppAuth sends discovery, the code exchange and every refresh through `OIDURLSessionProvider`'s one
    /// session. It is replaced, once, by a `HardenedSession`: no cache, cookies or credential storage, and
    /// no redirect followed, so a code or a refresh token cannot be forwarded off the admitted origin.
    static func hardenNetworking() {
        guard !networkHardened else { return }
        networkHardened = true
        OIDURLSessionProvider.setSession(HardenedSession.make())
    }

    public func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure)
        -> StoredGrant {
        try await authorize(issuer: issuer, configuration: configuration, prompt: nil)
    }

    public func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?) async throws(BackendFailure) -> StoredGrant {
        try await authorize(issuer: issuer, configuration: configuration, prompt: prompt, attempt: SignInAttempt())
    }

    /// `cancelAuthorization(_:)` stops `attempt` at any step: refused before discovery when it came first,
    /// the browser never opened after discovery, the sheet closed while it is open, the code never exchanged
    /// once the sheet answered, and the tokens dropped (never revoked) once the exchange answered.
    public func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?,
                          attempt: SignInAttempt) async throws(BackendFailure) -> StoredGrant {
        try gate.begin(attempt)
        defer { gate.end(attempt) }
        guard let issuerURL = URL(string: issuer.issuer),
              let redirect = URL(string: SignInConfiguration.redirectURI) else { throw .protocolViolation }
        let service = try await discover(issuerURL)
        try Self.check(service, against: issuer)
        // This initializer generates state, nonce and a PKCE S256 verifier and challenge.
        let request = OIDAuthorizationRequest(configuration: service, clientId: configuration.clientID,
            scopes: configuration.scopes, redirectURL: redirect, responseType: OIDResponseTypeCode,
            additionalParameters: prompt.map { ["prompt": $0.rawValue] })
        let response = try await present(request, attempt: attempt)
        try gate.check(attempt)
        // RFC 9207, before the code is exchanged: required when discovery advertises it (Keycloak does),
        // and when present it must be the admitted issuer.
        try Self.checkIssuerParameter(response.additionalParameters?["iss"],
                                      required: Self.advertisesIssuerParameter(service), against: issuer)
        let tokens = try await Self.exchange(response)
        try gate.check(attempt)
        // A sign-in that fails after the provider issued tokens drops them, and never revokes them:
        // revocation would end the member's sessions for this client on their other devices too.
        try Self.checkTokens(accessToken: tokens.accessToken, idToken: tokens.idToken)
        let state = OIDAuthState(authorizationResponse: response, tokenResponse: tokens)
        guard state.isAuthorized else { throw .refused }
        let subject = Self.extractJwtSubject(tokens.idToken)
        return StoredGrant(issuer: issuer.issuer, archive: try Self.archive(state, subject: subject), subject: subject)
    }

    /// On the main actor, like the browser step: a cancel and the sheet opening never interleave. It closes
    /// the sheet when it is open (AppAuth then answers `programCanceledAuthorizationFlow` and the `flow` slot
    /// is released), and otherwise remembers the attempt, which covers discovery, run while `flow` is nil.
    public func cancelAuthorization(_ attempt: SignInAttempt) async -> Bool {
        gate.cancel(attempt)
    }

    public func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        let state = try Self.unarchive(grant.archive)
        let previous = state.lastTokenResponse
        let priorSubject = authenticatedSubject(for: grant)
        if forceRefresh { state.setNeedsTokenRefresh() }
        let token = try await Self.performWithFreshTokens(state)
        let response = state.lastTokenResponse
        let freshID = forceRefresh && response !== previous ? response?.idToken : nil
        let subject = Self.extractJwtSubject(response?.idToken) ?? priorSubject
        return try finishRefresh(access: token, candidate: freshID, state: state, grant: grant, subject: subject)
    }

    private func finishRefresh(access: String, candidate: String?, state: OIDAuthState, grant: StoredGrant,
                       subject: String?) throws(BackendFailure) -> FreshToken {
        let now = Date().timeIntervalSince1970
        var receipts = (Self.metadata(grant.archive)?.consumed ?? [:]).filter { $0.value > now }
        consumed = consumed.filter { $0.value > now }
        var once: String?
        if let candidate, let expiry = Self.jwtClaims(candidate)?["exp"] as? TimeInterval, expiry > now {
            let digest = Data(SHA256.hash(data: Data(candidate.utf8))).base64EncodedString()
            if receipts[digest] == nil && consumed[digest] == nil { once = candidate }
            receipts[digest] = expiry
            consumed[digest] = expiry
        }
        // The caller persists this grant, including the receipt, before publishing the refreshed access token.
        let archive = try Self.archive(state, subject: subject, consumed: receipts)
        return FreshToken(accessToken: access, grant: StoredGrant(issuer: grant.issuer, archive: archive, subject: subject),
                          idToken: once)
    }

    nonisolated public func authenticatedSubject(for grant: StoredGrant) -> String? {
        if let explicit = grant.subject ?? Self.metadata(grant.archive)?.subject, !explicit.isEmpty {
            return explicit
        }
        guard let state = try? Self.unarchive(grant.archive) else {
            return nil
        }
        let token = state.lastTokenResponse?.idToken ?? state.lastAuthorizationResponse.idToken
            ?? state.lastTokenResponse?.accessToken
        return Self.extractJwtSubject(token)
    }

    public func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        guard let state = try? Self.unarchive(grant.archive),
              let token = state.refreshToken,
              let endpoint = Self.revocationEndpoint(state.lastAuthorizationResponse.request.configuration),
              let request = Revocation.request(endpoint: endpoint, refreshToken: token,
                                              clientID: configuration.clientID, issuer: issuer) else { return }
        await Revocation.send(request)
    }

    // MARK: AppAuth calls

    private func discover(_ issuer: URL) async throws(BackendFailure) -> OIDServiceConfiguration {
        let result: Result<OIDServiceConfiguration, BackendFailure> = await withCheckedContinuation { continuation in
            OIDAuthorizationService.discoverConfiguration(forIssuer: issuer) { configuration, error in
                if let configuration { continuation.resume(returning: .success(configuration)) }
                else { continuation.resume(returning: .failure(Self.classify(error))) }
            }
        }
        return try result.get()
    }

    /// How long the browser step may stay open. `ASWebAuthenticationSession` reports a cancel when the
    /// member closes the sheet; if no callback ever came, the flow is cancelled here, so a sign-in (and
    /// the `flow` slot every later sign-in needs) is never held forever.
    static let browserLimit: Duration = .seconds(600)

    /// The browser step alone. AppAuth checks `state` against the request before it answers.
    private func present(_ request: OIDAuthorizationRequest,
                         attempt: SignInAttempt) async throws(BackendFailure) -> OIDAuthorizationResponse {
        try gate.check(attempt)
        #if os(iOS)
        guard flow == nil else { throw .unavailable }
        guard let presenting = presenter() else { throw .unavailable }
        let watchdog = Task { @MainActor [weak self] in
            try? await Task.sleep(for: AppAuthBackend.browserLimit)
            guard !Task.isCancelled else { return }
            // AppAuth answers a cancelled flow through its callback, with programCanceledAuthorizationFlow.
            // The explicit form: AppAuth's `cancel(completion:)` is also imported as an async `cancel()`.
            self?.flow?.cancel(completion: nil)
        }
        defer {
            watchdog.cancel()
            gate.closed(attempt)
        }
        let result: Result<OIDAuthorizationResponse, BackendFailure> = await withCheckedContinuation { continuation in
            // The cancel is checked and the sheet presented in this one synchronous main-actor turn, so a
            // cancel that came first keeps the sheet closed, and one that comes later closes it.
            let opened = gate.open(attempt) {
                // Non-ephemeral by owner decision: the system browser keeps its cookies, so saved passwords and
                // passkeys work. Whether a live Keycloak browser session spares a second sign-in is expected,
                // not yet measured (see docs/native-auth.md).
                flow = OIDAuthorizationService.present(request, presenting: presenting,
                                                       prefersEphemeralSession: false) { response, error in
                    if let response { continuation.resume(returning: .success(response)) }
                    else { continuation.resume(returning: .failure(Self.classify(error))) }
                }
                return { [weak self] in self?.flow?.cancel(completion: nil) }
            }
            if !opened { continuation.resume(returning: .failure(.cancelled)) }
        }
        flow = nil
        return try result.get()
        #else
        throw .unavailable
        #endif
    }

    /// The code exchange, as `OIDAuthState.authState(byPresenting:)` does it: with the original response,
    /// so AppAuth checks the ID token's issuer, audience, expiry and nonce.
    private static func exchange(_ response: OIDAuthorizationResponse) async throws(BackendFailure) -> OIDTokenResponse {
        guard let request = response.tokenExchangeRequest() else { throw .protocolViolation }
        let result: Result<OIDTokenResponse, BackendFailure> = await withCheckedContinuation { continuation in
            OIDAuthorizationService.perform(request, originalAuthorizationResponse: response) { tokens, error in
                if let tokens { continuation.resume(returning: .success(tokens)) }
                else { continuation.resume(returning: .failure(classify(error))) }
            }
        }
        return try result.get()
    }

    private static func performWithFreshTokens(_ state: OIDAuthState) async throws(BackendFailure) -> String {
        let result: Result<String, BackendFailure> = await withCheckedContinuation { continuation in
            state.performAction { accessToken, _, error in
                if let accessToken, error == nil { continuation.resume(returning: .success(accessToken)) }
                else {
                    continuation.resume(returning: .failure(refreshOutcome(stillAuthorized: state.isAuthorized,
                                                                           error: error)))
                }
            }
        }
        return try result.get()
    }

    // MARK: Checks and mapping

    /// The discovery document must name exactly the admitted issuer, and the endpoints that receive the
    /// code and tokens must sit on its origin.
    nonisolated static func check(_ service: OIDServiceConfiguration, against issuer: AdmittedIssuer) throws(BackendFailure) {
        guard service.issuer?.absoluteString == issuer.issuer,
              IssuerAdmission.sharesOrigin(service.authorizationEndpoint.absoluteString, with: issuer),
              IssuerAdmission.sharesOrigin(service.tokenEndpoint.absoluteString, with: issuer) else {
            throw .protocolViolation
        }
    }

    /// RFC 9207. When the discovery document advertises `authorization_response_iss_parameter_supported`,
    /// an authorization response without `iss` is refused. Otherwise an absent `iss` is accepted (the
    /// discovery check already bound the endpoints). A present one must be exactly the admitted issuer.
    nonisolated static func checkIssuerParameter(_ value: Any?, required: Bool,
                                                 against issuer: AdmittedIssuer) throws(BackendFailure) {
        guard let value else {
            if required { throw .protocolViolation }
            return
        }
        guard let named = value as? String, named == issuer.issuer else { throw .protocolViolation }
    }

    nonisolated static func advertisesIssuerParameter(_ service: OIDServiceConfiguration) -> Bool {
        service.discoveryDocument?.discoveryDictionary["authorization_response_iss_parameter_supported"] as? Bool
            == true
    }

    /// An access token, and an ID token: without one, AppAuth's nonce and issuer checks would not have run.
    nonisolated static func checkTokens(accessToken: String?, idToken: String?) throws(BackendFailure) {
        guard accessToken != nil else { throw .refused }
        guard idToken != nil else { throw .protocolViolation }
    }

    /// A failed refresh is a refusal only when the provider refused the grant: AppAuth marks the state
    /// unauthorized after an OAuth error from the token endpoint, and the error is not a transient one
    /// (`temporarily_unavailable`, `server_error`). A malformed or captive-portal response, an ID token
    /// refused for clock skew, or an unreachable provider keeps the session. (A grant that cannot be
    /// unarchived is a protocol violation, and is wiped.)
    nonisolated static func refreshOutcome(stillAuthorized: Bool, error: (any Error)?) -> BackendFailure {
        if let error = error as NSError?, error.domain == OIDOAuthTokenErrorDomain,
           error.code == OIDErrorCodeOAuth.temporarilyUnavailable.rawValue
            || error.code == OIDErrorCodeOAuth.serverError.rawValue {
            return .unavailable
        }
        return stillAuthorized ? .unavailable : .refused
    }

    nonisolated static func revocationEndpoint(_ service: OIDServiceConfiguration) -> String? {
        service.discoveryDocument?.discoveryDictionary["revocation_endpoint"] as? String
    }

    nonisolated static func classify(_ error: (any Error)?) -> BackendFailure {
        guard let error = error as NSError? else { return .protocolViolation }
        switch error.domain {
        case OIDOAuthAuthorizationErrorDomain, OIDOAuthTokenErrorDomain: return .refused
        case OIDGeneralErrorDomain:
            switch error.code {
            case OIDErrorCode.userCanceledAuthorizationFlow.rawValue,
                 OIDErrorCode.programCanceledAuthorizationFlow.rawValue: return .cancelled
            case OIDErrorCode.networkError.rawValue, OIDErrorCode.serverError.rawValue: return .unavailable
            default: return .protocolViolation
            }
        case NSURLErrorDomain: return .unavailable
        default: return .protocolViolation
        }
    }

    private nonisolated static func metadata(_ data: Data) -> GrantArchive? {
        try? PropertyListDecoder().decode(GrantArchive.self, from: data)
    }

    nonisolated static func archive(_ state: OIDAuthState, subject: String?,
                                    consumed: [String: TimeInterval] = [:]) throws(BackendFailure) -> Data {
        // AppAuth archives its last token response verbatim. Keep the access grant, its
        // expiration and any rotated refresh token, and carry the authenticated subject separately.
        if let response = state.lastTokenResponse, response.idToken != nil {
            var fields: [String: NSCopying & NSObjectProtocol] = [:]
            fields["access_token"] = response.accessToken as NSString?
            fields["refresh_token"] = response.refreshToken as NSString?
            fields["token_type"] = response.tokenType as NSString?
            fields["scope"] = response.scope as NSString?
            if let expiry = response.accessTokenExpirationDate {
                fields["expires_in"] = expiry as NSDate
            }
            state.update(with: OIDTokenResponse(request: response.request, parameters: fields), error: nil)
        }
        do {
            let bytes = try NSKeyedArchiver.archivedData(withRootObject: state, requiringSecureCoding: true)
            return try PropertyListEncoder().encode(GrantArchive(state: bytes, subject: subject, consumed: consumed))
        } catch { throw .protocolViolation }
    }

    nonisolated static func unarchive(_ data: Data) throws(BackendFailure) -> OIDAuthState {
        // Existing installations stored the secure archive directly.
        guard let state = try? NSKeyedUnarchiver.unarchivedObject(ofClass: OIDAuthState.self, from: metadata(data)?.state ?? data) else {
            throw .protocolViolation
        }
        return state
    }

    private nonisolated static func jwtClaims(_ idToken: String) -> [String: Any]? {
        let segments = idToken.split(separator: ".", omittingEmptySubsequences: false)
        guard segments.count == 3 else { return nil }
        var base64 = segments[1]
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let remainder = base64.count % 4
        if remainder != 0 {
            base64 += String(repeating: "=", count: 4 - remainder)
        }
        guard let payloadData = Data(base64Encoded: base64),
              payloadData.count <= 16_384,
              let json = (try? JSONSerialization.jsonObject(with: payloadData)) as? [String: Any] else { return nil }
        return json
    }

    nonisolated static func extractJwtSubject(_ idToken: String?) -> String? {
        guard let idToken, let sub = jwtClaims(idToken)?["sub"] as? String,
              (1...255).contains(sub.utf8.count),
              sub.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            return nil
        }
        return sub
    }
}

/// Which sign-in attempt the browser step serves, and one cancel slot. On the main actor with the browser
/// step, so a cancel and the sheet opening never interleave.
@MainActor
final class BrowserAttemptGate {
    private var serving: SignInAttempt?
    /// The last attempt cancelled: the one being served, or one that has not started yet.
    private var cancelled: SignInAttempt?
    /// Closes the open sheet of the attempt being served.
    private var close: (@MainActor () -> Void)?

    /// Starts serving `attempt`. Refuses one cancelled before it started.
    func begin(_ attempt: SignInAttempt) throws(BackendFailure) {
        try check(attempt)
        serving = attempt
        close = nil
    }

    func check(_ attempt: SignInAttempt) throws(BackendFailure) {
        guard cancelled !== attempt else { throw .cancelled }
    }

    /// Calls `open`, which presents the sheet and returns how to close it, only when `attempt` is the one
    /// being served and was not cancelled: the check and the call happen in this one synchronous turn.
    /// False when `open` was not called.
    func open(_ attempt: SignInAttempt, _ open: () -> @MainActor () -> Void) -> Bool {
        guard serving === attempt, cancelled !== attempt else { return false }
        close = open()
        return true
    }

    /// The sheet answered: there is nothing left to close.
    func closed(_ attempt: SignInAttempt) {
        if serving === attempt { close = nil }
    }

    func end(_ attempt: SignInAttempt) {
        if serving === attempt {
            serving = nil
            close = nil
        }
        if cancelled === attempt { cancelled = nil }
    }

    /// Remembers `attempt` as cancelled, and closes its sheet when it is open.
    @discardableResult
    func cancel(_ attempt: SignInAttempt) -> Bool {
        cancelled = attempt
        if serving === attempt, let close {
            self.close = nil
            close()
        }
        return true
    }
}
