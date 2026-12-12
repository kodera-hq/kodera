import AuthenticationServices
import Foundation
import KoderaClient
import KoderaDomain
#if canImport(UIKit)
import UIKit
#endif

/// Production Synapse OIDC SSO authorizer inside `KoderaAuth`, driving a non-ephemeral
/// `ASWebAuthenticationSession` (sharing the member's Keycloak browser cookies), immediately stripping
/// `loginToken` and `state` from the callback URL, and verifying `state` in constant time.
@MainActor
public final class MatrixSsoAuthorizerBackend: NSObject {
    #if os(iOS)
    public typealias Presenter = @MainActor () -> UIViewController?
    private let presenter: Presenter
    /// The open sheet and the presentation it belongs to: a cancellation names its own presentation, so a late
    /// one never reaches a later presentation's sheet on this shared backend.
    private let slot = MatrixSsoSheetSlot<ASWebAuthenticationSession>()

    public init(presenter: @escaping Presenter) {
        self.presenter = presenter
        super.init()
    }

    /// Cancels presentation `id`'s sheet, and only while that presentation still holds the slot.
    private func cancelSession(id: UUID) {
        slot.sheet(for: id)?.cancel()
    }
    #else
    public override init() {
        super.init()
    }
    #endif

    public func makeAuthorizer(fence: SessionFence) -> MatrixSsoAuthorizer {
        { [weak self] request throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
            try fence.checkActive()
            guard let self else { throw .signedOut }
            return try await self.authorize(request: request, fence: fence)
        }
    }

    public func authorize(
        request: MatrixSsoRedirectRequest,
        fence: SessionFence
    ) async throws(MatrixClientFailure) -> MatrixSsoTokenGrant {
        try fence.checkActive()
        #if os(iOS)
        guard !slot.isOccupied else {
            throw .identityUnavailable
        }
        guard presenter()?.view.window != nil else {
            throw .identityUnavailable
        }
        // This presentation's own identity: every cancellation below names it.
        let presentationId = UUID()
        // The caller's own check (a sibling's `403` since it was admitted), here on the main actor, and the
        // sheet's registration in the same step: nothing is presented once it fails, and a `403` recorded after
        // it, from any thread, cancels the lease, so the sheet is skipped or, already shown, cancelled.
        let lease = try MatrixSsoPresentation.begin()
        defer { lease.end() }
        lease.whenCancelled {
            Task { @MainActor [weak self] in
                self?.cancelSession(id: presentationId)
            }
        }

        let watchdog = Task { @MainActor [weak self] in
            try? await Task.sleep(for: AppAuthBackend.browserLimit)
            guard !Task.isCancelled else { return }
            self?.cancelSession(id: presentationId)
        }
        defer { watchdog.cancel() }

        let fenceToken = fence.registerCancellation { [weak self] in
            Task { @MainActor in
                self?.cancelSession(id: presentationId)
            }
        }
        defer { fence.unregisterCancellation(fenceToken) }

        let outcome: Result<MatrixSsoTokenGrant, MatrixClientFailure> = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let session = ASWebAuthenticationSession(
                    url: request.ssoRedirectURL,
                    callbackURLScheme: MatrixRoomClient.ssoCallbackScheme
                ) { callbackURL, error in
                    if let callbackURL {
                        let rawString = callbackURL.absoluteString
                        do throws(MatrixClientFailure) {
                            let grant = try MatrixRoomClient.consumeSsoCallbackURI(
                                rawString,
                                expectedState: request.state
                            )
                            continuation.resume(returning: .success(grant))
                        } catch {
                            continuation.resume(returning: .failure(error))
                        }
                    } else if let nsError = error as NSError?,
                              nsError.domain == ASWebAuthenticationSessionErrorDomain,
                              nsError.code == ASWebAuthenticationSessionError.canceledLogin.rawValue {
                        continuation.resume(returning: .failure(.signedOut))
                    } else {
                        continuation.resume(returning: .failure(.identityUnavailable))
                    }
                }
                session.presentationContextProvider = self
                session.prefersEphemeralWebBrowserSession = false
                self.slot.open(session, id: presentationId)
                // Again in the same main-actor turn as `start()`.
                do throws(MatrixClientFailure) { try MatrixSsoPresentation.check() } catch {
                    self.slot.close(id: presentationId)
                    continuation.resume(returning: .failure(error))
                    return
                }
                // The lease's check and `start()` as one step under the lease's lock: a `403` recorded on any
                // thread either cancelled the lease before (nothing starts) or waits until `start()` returned,
                // and its hook then cancels this presentation's started sheet.
                let started: Bool? = lease.performIfActive {
                    guard !fence.isInvalidated else { return false }
                    return session.start()
                }
                guard let started else {
                    self.slot.close(id: presentationId)
                    continuation.resume(returning: .failure(.accessEnded))
                    return
                }
                if !started {
                    self.slot.close(id: presentationId)
                    continuation.resume(returning: .failure(fence.isInvalidated ? .signedOut : .identityUnavailable))
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.cancelSession(id: presentationId)
            }
        }
        slot.close(id: presentationId)
        if fence.isInvalidated {
            throw .signedOut
        }
        // Cancelled under a sibling's `403`: whatever the sheet returned is not used.
        if lease.isCancelled { throw .accessEnded }
        return try outcome.get()
        #else
        throw .identityUnavailable
        #endif
    }
}

#if os(iOS)
extension MatrixSsoAuthorizerBackend: ASWebAuthenticationPresentationContextProviding {
    public func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        if let window = presenter()?.view.window {
            return window
        }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? ASPresentationAnchor()
    }
}
#endif
