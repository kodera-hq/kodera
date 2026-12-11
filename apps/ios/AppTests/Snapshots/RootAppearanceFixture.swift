@testable import KoderaClient
import KoderaDomain
import SwiftUI
import XCTest
@testable import Kodera
@testable import KoderaAuth

/// Synthetic screen state only. The unconfigured model cannot construct a network client.
@MainActor
final class RootAppearanceFixture {
    let session: AppSessionModel
    let loader = OrganisationChannelsLoader()
    let suite = "io.kodera.root-appearance." + UUID().uuidString
    let defaults: UserDefaults
    let channel = WorkspaceChannel(
        id: "22222222-2222-4222-8222-222222222222", kind: .text, name: "general",
        templateKey: nil, topic: "Welcome to the team", lifecycle: .active,
        roomState: .ready, isConfidential: false
    )
    let organisation = "11111111-1111-4111-8111-111111111111"

    init(signedIn: Bool) throws {
        defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        session = AppSessionModel(
            configuration: .unconfigured,
            service: signedIn ? AppearanceSessionService() : nil,
            store: InMemoryTokenStore(), defaults: defaults, channels: loader,
            requesterFactory: { _, _, _ in
                XCTFail("Appearance fixtures must never create a requester")
                throw FixtureFailure.unexpectedRequest
            },
            conversationTransportFactory: { _, _ in nil }
        )
    }

    func start() async {
        await session.start()
        session.setForeground(true)
        publishWorkspace()
    }

    func publishWorkspace() {
        guard case .signedIn = session.phase else { return }
        var state = OrganisationChannelsLoader.State()
        state.member = .loaded(name: "Camille Example", organisation: "Example team")
        state.workspace = .loaded(WorkspaceSnapshot(
            organisationId: organisation, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil), canInitialise: false,
            id: "33333333-3333-4333-8333-333333333333",
            categories: [], uncategorisedChannels: [channel]
        ))
        if case let .loaded(snapshot) = state.workspace { state.presentationWorkspace = snapshot }
        state.presentationOrganisationName = "Example team"
        loader.onChange(state)
    }

    func openConversation() async throws {
        session.openChannel(channel, organisationId: organisation)
        let conversation = try XCTUnwrap(session.activeConversation)
        // A stable unavailable state proves the real conversation surface without any service.
        await conversation.bootstrap()
    }

    func cleanUp() {
        session.closeChannel()
        session.setForeground(false)
        defaults.removePersistentDomain(forName: suite)
    }

    private enum FixtureFailure: Error { case unexpectedRequest }
}

private actor AppearanceSessionService: SignInService {
    let session = Session(issuer: "https://identity.kodera.test/realms/example", realm: "example")
    func restore() async -> Session? { session }
    func resume() async throws(SessionNotWiped) -> Session? { session }
    func signIn(issuer: String) async throws(SignInFailure) -> Session { throw .notConfigured }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken { throw .signedOut }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {}
}
