import Foundation
import SwiftUI
import XCTest
@testable import Kodera
@testable import KoderaAuth
@testable import KoderaClient
import KoderaDomain

/// Deterministic tests for F7 multi-spaces, cross-space isolation, LeaveCallGuard,
/// scoped workspace sign-out vs global sign-out, tombstones, and additional sign-in cancellation.
@MainActor
final class MultiSpaceSessionTests: XCTestCase {
    private static let communityIssuer = "https://auth.kodera.test/realms/community"
    private static let acmeIssuer = "https://auth.kodera.test/realms/acme-sa"
    private static let communityOrgId = "11111111-1111-4111-8111-111111111111"
    private static let secondCommunityOrgId = "11111111-1111-4111-8111-111111111112"
    private static let acmeOrgId = "22222222-2222-4222-8222-222222222222"
    private nonisolated static let textChannelId = "33333333-3333-4333-8333-333333333333"
    private nonisolated static let voiceChannelId = "44444444-4444-4444-8444-444444444444"

    private final class StubVoiceMediaEngine: VoiceMediaEngine {
        var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
        var failCameraShutdown = false
        private(set) var disconnectCount = 0
        private var currentHandle: UUID?

        func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
            let handle = UUID()
            currentHandle = handle
            onEvent?(.connected(participants: [], localMuted: startMuted))
            return handle
        }

        func setMicrophoneEnabled(_ enabled: Bool) async throws {}
        func setAudioPaused(_ paused: Bool) async throws {}
        @discardableResult
        func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool {
            if !enabled && failCameraShutdown {
                onEvent?(.cameraShutdownFailed(handle: handle))
                throw VoiceCameraFailure.shutdownFailed
            }
            return true
        }
        func awaitPendingCameraShutdowns() async -> Bool { !failCameraShutdown }
        func disconnect(handle: UUID?) async {
            disconnectCount += 1
            currentHandle = nil
        }
    }

    private actor ScriptedAuthBackend: AuthorizationBackend {
        var authorizeGate: (@Sendable (AdmittedIssuer, SignInAttempt) async throws(BackendFailure) -> StoredGrant)?
        private(set) var revoked: [StoredGrant] = []

        func setAuthorizeGate(_ handler: @escaping @Sendable (AdmittedIssuer, SignInAttempt) async throws(BackendFailure) -> StoredGrant) {
            authorizeGate = handler
        }

        func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
            StoredGrant(issuer: issuer.issuer, archive: Data("grant:\(issuer.realm)".utf8), subject: "sub-\(issuer.realm)")
        }

        func authorize(
            issuer: AdmittedIssuer,
            configuration: SignInConfiguration,
            prompt: AuthPrompt?,
            attempt: SignInAttempt
        ) async throws(BackendFailure) -> StoredGrant {
            if let authorizeGate {
                return try await authorizeGate(issuer, attempt)
            }
            return try await authorize(issuer: issuer, configuration: configuration)
        }

        func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
            FreshToken(accessToken: "tok-\(grant.issuer)", grant: grant, idToken: "id-\(grant.issuer)")
        }

        func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
            revoked.append(grant)
        }
    }

    private final class ScriptedURLProtocol: URLProtocol {
        nonisolated(unsafe) static var handler: ((URLRequest) throws -> (HTTPURLResponse, Data))?

        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

        override func startLoading() {
            guard let handler = Self.handler else {
                client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost))
                return
            }
            do {
                let (response, data) = try handler(request)
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                client?.urlProtocol(self, didLoad: data)
                client?.urlProtocolDidFinishLoading(self)
            } catch {
                client?.urlProtocol(self, didFailWithError: error)
            }
        }

        override func stopLoading() {}
    }

    private func makeHarness(
        voiceEngine: StubVoiceMediaEngine = StubVoiceMediaEngine(),
        issuerStore: InMemoryMultiIssuerTokenStore = InMemoryMultiIssuerTokenStore(),
        backend: ScriptedAuthBackend = ScriptedAuthBackend(),
        meJSON: String? = nil,
        workspaceFetch: (@Sendable (String) async -> WorkspaceOutcome)? = nil
    ) throws -> (model: AppSessionModel, service: KoderaSignInService, store: InMemoryMultiIssuerTokenStore, defaults: UserDefaults, cleanup: () -> Void) {
        let suiteName = "MultiSpaceSessionTests-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defaults.set(true, forKey: FirstLaunch.markerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let appConfig = AppConfiguration(
            discoveryConfiguration: nil,
            signIn: signInConfig,
            coreApiOrigin: "https://core.kodera.test",
            developmentIssuer: nil,
            consoleOrigin: nil
        )
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: issuerStore, backend: backend)

        let defaultMe = meJSON ?? """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "ada@kodera.test",
          "display_name": "Ada",
          "organisations": [
            { "organisation": { "id": "\(Self.communityOrgId)", "slug": "community", "name": "Community", "realm": "community" }, "role": "member", "state": "active" },
            { "organisation": { "id": "\(Self.secondCommunityOrgId)", "slug": "studio", "name": "Studio", "realm": "community" }, "role": "member", "state": "active" },
            { "organisation": { "id": "\(Self.acmeOrgId)", "slug": "acme-sa", "name": "Acme SA", "realm": "acme-sa" }, "role": "member", "state": "active" }
          ]
        }
        """

        ScriptedURLProtocol.handler = { request in
            let url = try XCTUnwrap(request.url)
            let data: Data
            if url.path.hasSuffix("/me") {
                data = Data(defaultMe.utf8)
            } else {
                data = Data("{}".utf8)
            }
            let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!
            return (response, data)
        }

        let workspaceHandler: @Sendable (String) async -> WorkspaceOutcome = workspaceFetch ?? { orgId in
            let textChannel = WorkspaceChannel(
                id: Self.textChannelId,
                kind: .text,
                name: "general",
                templateKey: nil,
                topic: "",
                lifecycle: .active,
                roomState: .ready,
                isConfidential: false
            )
            let voiceChannel = WorkspaceChannel(
                id: Self.voiceChannelId,
                kind: .audio,
                name: "huddle",
                templateKey: nil,
                topic: "",
                lifecycle: .active,
                roomState: .ready,
                isConfidential: false
            )
            let snapshot = WorkspaceSnapshot(
                organisationId: orgId,
                state: .initialised,
                setup: WorkspaceSetup(state: .ready, reason: nil),
                canInitialise: false,
                id: "ws-\(orgId)",
                categories: [],
                uncategorisedChannels: [textChannel, voiceChannel]
            )
            return .loaded(snapshot)
        }

        let model = AppSessionModel(
            configuration: appConfig,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokens,
                    protocolClass: ScriptedURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: workspaceHandler,
            voiceMediaEngine: voiceEngine,
            voiceCallSystemBridge: NoOpVoiceCallSystemBridge(),
            voiceGrantProvider: { _ async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://livekit.kodera.test/")!, token: "jwt", listenOnly: false)
            },
            issuerStore: issuerStore
        )

        let cleanup = {
            ScriptedURLProtocol.handler = nil
            defaults.removePersistentDomain(forName: suiteName)
        }
        return (model, service, issuerStore, defaults, cleanup)
    }

    private func waitUntil(
        timeout: TimeInterval = 3.0,
        condition: @MainActor () -> Bool
    ) async throws {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return }
            try await Task.sleep(for: .milliseconds(15))
        }
        XCTFail("Condition not met within \(timeout)s")
    }

    func testCrossSpaceSwitchClearsIssuerBoundStateSynchronouslyBeforePublishingReplacement() async throws {
        let (model, service, _, _, cleanup) = try makeHarness()
        defer { cleanup() }

        // Seed both issuers in multi-issuer store
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)

        model.setForeground(true)
        await model.start()
        try await waitUntil {
            if case let .loaded(ws) = model.workspace { return ws.organisationId == Self.secondCommunityOrgId || ws.organisationId == Self.communityOrgId }
            return false
        }

        // Open a conversation and record state in the active space
        let loadedOrg = try XCTUnwrap(model.presentationWorkspace?.organisationId)
        let textChannel = try XCTUnwrap(model.presentationWorkspace?.uncategorisedChannels.first(where: { $0.kind == .text }))
        model.router.openChannel(textChannel, organisationId: loadedOrg)
        let priorFence = model.currentWorkspaceOperationFence
        let priorFailedSends = model.failedSends
        XCTAssertFalse(priorFence.isInvalidated)

        // Switch to dedicated-realm Acme space
        let acmeSpace = KnownSpace(
            organisationId: Self.acmeOrgId,
            slug: "acme-sa",
            name: "Acme SA",
            issuer: Self.acmeIssuer,
            realm: "acme-sa"
        )
        await model.performSpaceSwitch(acmeSpace)

        // Old workspace fence MUST be invalidated and old conversation/failed sends/router MUST be cleared!
        XCTAssertTrue(priorFence.isInvalidated)
        XCTAssertTrue(model.failedSends !== priorFailedSends)
        XCTAssertNil(model.activeConversation)
        XCTAssertTrue(model.router.channelsPath.isEmpty)

        try await waitUntil {
            if case let .loaded(ws) = model.workspace { return ws.organisationId == Self.acmeOrgId }
            return false
        }
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.acmeIssuer)
        } else {
            XCTFail("Expected signedIn on Acme issuer")
        }

        await model.stopForTeardown()
    }

    func testLeaveCallGuardInterceptsSpaceSwitchAndBlocksOnFailedTeardown() async throws {
        let engine = StubVoiceMediaEngine()
        let (model, service, _, _, cleanup) = try makeHarness(voiceEngine: engine)
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.acmeIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }

        let activeOrg = try XCTUnwrap(model.presentationWorkspace?.organisationId)
        let voiceChannel = try XCTUnwrap(model.presentationWorkspace?.uncategorisedChannels.first(where: { $0.kind == .audio }))
        model.enterVoiceChannel(voiceChannel, organisationId: activeOrg)
        try await waitUntil { model.voiceCallSession.phase == .connected }

        // 1. UI space switch MUST be intercepted by LeaveCallGuard
        let acmeSpace = KnownSpace(
            organisationId: Self.acmeOrgId,
            slug: "acme-sa",
            name: "Acme SA",
            issuer: Self.acmeIssuer,
            realm: "acme-sa"
        )
        model.switchToSpace(acmeSpace)
        XCTAssertEqual(model.pendingLeaveCallSwitch, .switchSpace(acmeSpace))
        XCTAssertTrue(model.voiceCallSession.isActive)

        // Cancel preserves call and current space
        model.cancelLeaveCallSwitch()
        XCTAssertNil(model.pendingLeaveCallSwitch)
        XCTAssertTrue(model.voiceCallSession.isActive)

        // 2. Add-space request MUST also be intercepted by LeaveCallGuard
        model.requestAddSpace()
        XCTAssertEqual(model.pendingLeaveCallSwitch, .addSpace)
        XCTAssertFalse(model.isPresentingAddSpaceSheet)
        model.cancelLeaveCallSwitch()

        // 3. Inject camera shutdown failure -> LeaveCallGuard MUST fail closed, latch
        //    voiceCallTeardownUnresolved, NOT commit switch, and block enterVoiceChannel!
        engine.failCameraShutdown = true
        model.switchToSpace(acmeSpace)
        model.confirmLeaveCallAndContinue()
        try await waitUntil { model.voiceCallTeardownUnresolved }

        XCTAssertTrue(model.voiceCallTeardownUnresolved)
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.communityIssuer, "Must NOT switch issuer when teardown failed verification")
        } else {
            XCTFail("Expected still signedIn on community issuer")
        }

        // enterVoiceChannel MUST remain blocked fail-closed while voiceCallTeardownUnresolved == true
        model.enterVoiceChannel(voiceChannel, organisationId: activeOrg)
        XCTAssertFalse(model.voiceCallSession.isActive)

        await model.stopForTeardown()
    }

    func testAdditionalSignInCancellationPreservesActiveOwnerAndWorkspace() async throws {
        let backend = ScriptedAuthBackend()
        let (model, service, _, _, cleanup) = try makeHarness(backend: backend)
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }
        let initialOrg = try XCTUnwrap(model.presentationWorkspace?.organisationId)

        // Hold additional sign-in open until cancelled
        let authEntered = expectation(description: "additional auth entered")
        let gate = AsyncStream<Void>.makeStream()
        await backend.setAuthorizeGate { _, _ async throws(BackendFailure) -> StoredGrant in
            authEntered.fulfill()
            for await _ in gate.stream { break }
            throw .cancelled
        }

        model.signInAdditionalSpace(issuer: Self.acmeIssuer, organisationId: Self.acmeOrgId, organisationSlug: "acme-sa")
        await fulfillment(of: [authEntered], timeout: 2)
        XCTAssertTrue(model.isAddingSpace)

        model.cancelAdditionalSignIn()
        gate.continuation.yield(())
        gate.continuation.finish()

        try await waitUntil { !model.isAddingSpace }
        XCTAssertEqual(model.addSpaceNoticeKey, "signin.cancelled")
        XCTAssertEqual(model.presentationWorkspace?.organisationId, initialOrg)
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.communityIssuer)
        } else {
            XCTFail("Cancelling additional sign-in must preserve active signed-in session")
        }

        await model.stopForTeardown()
    }

    func testTombstonedWorkspaceIsRejectedBeforeMeSelection() async throws {
        let store = InMemoryMultiIssuerTokenStore()
        // Pre-tombstone `studio` (`secondCommunityOrgId`) so `/me` MUST select `communityOrgId` instead!
        let tombstonedKey = KnownSpace.makeSpaceKey(
            canonicalIssuer: Self.communityIssuer,
            organisationId: Self.secondCommunityOrgId
        )
        try store.saveKnownSpaces(KnownSpaceDirectory(
            activeIssuer: Self.communityIssuer,
            activeOrganisationId: Self.secondCommunityOrgId,
            spaces: [],
            signedOutSpaceKeys: [tombstonedKey],
            knownIssuers: [Self.communityIssuer]
        ))

        let (model, service, _, _, cleanup) = try makeHarness(issuerStore: store)
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()

        try await waitUntil {
            if case let .loaded(ws) = model.workspace { return ws.organisationId == Self.communityOrgId }
            return false
        }
        XCTAssertEqual(model.presentationWorkspace?.organisationId, Self.communityOrgId)

        await model.stopForTeardown()
    }

    func testF7InactiveSpaceOutside20hWindowIssuesZeroTenantResolutionRequests() async throws {
        final class RequestCounter: @unchecked Sendable {
            private let lock = NSLock()
            var tenantPaths: [String] = []
            func record(_ path: String) { lock.withLock { tenantPaths.append(path) } }
        }
        let counter = RequestCounter()
        let suiteName = "MultiSpaceF7-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let appConfig = AppConfiguration(
            discoveryConfiguration: nil,
            signIn: signInConfig,
            coreApiOrigin: "https://core.kodera.test",
            developmentIssuer: nil,
            consoleOrigin: nil
        )
        let store = InMemoryMultiIssuerTokenStore()
        let backend = ScriptedAuthBackend()
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: store, backend: backend)
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())

        let now = Date(timeIntervalSince1970: 1_700_000_000)
        // Seed a fresh (< 20h) exchanged Matrix session in the vault for an inactive org
        let account = try VaultAccount(serverName: "studio.kodera.test", userId: "@sub-community:studio.kodera.test")
        let inactiveBinding = SessionVaultBinding(
            issuer: Self.communityIssuer,
            account: account,
            organisationId: Self.secondCommunityOrgId,
            deviceId: "11111111-1111-4111-8111-111111111111"
        )
        let persisted = try PersistedMatrixSession(
            homeserverOrigin: "https://studio.kodera.test",
            serverName: "studio.kodera.test",
            userId: "@sub-community:studio.kodera.test",
            deviceId: "KDR_EXCH_DEV1",
            accessToken: "mx-tok",
            refreshToken: nil
        )
        let fence = SessionFence()
        try vault.rememberWorkspace(inactiveBinding, fence: fence)
        _ = try vault.sealIfActive(
            try persisted.encodeVaultData(),
            binding: inactiveBinding,
            isActive: { true },
            issuedAt: now.addingTimeInterval(-3600) // Only 1h old — well outside 20h renewal window!
        )

        ScriptedURLProtocol.handler = { request in
            let url = try XCTUnwrap(request.url)
            if url.path.contains("/tenant") { counter.record(url.path) }
            let me = """
            {
              "id": "11111111-2222-4333-8444-555555555555",
              "email": "ada@kodera.test",
              "display_name": "Ada",
              "organisations": [
                { "organisation": { "id": "\(Self.communityOrgId)", "slug": "community", "name": "Community", "realm": "community" }, "role": "member", "state": "active" }
              ]
            }
            """
            let body = url.path.hasSuffix("/me") ? Data(me.utf8) : Data("{}".utf8)
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, body)
        }
        defer { ScriptedURLProtocol.handler = nil }

        let model = AppSessionModel(
            configuration: appConfig,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokens,
                    protocolClass: ScriptedURLProtocol.self,
                    timeout: 5
                )
            },
            sessionVault: vault,
            fetchWorkspace: { orgId in
                .loaded(WorkspaceSnapshot(
                    organisationId: orgId,
                    state: .initialised,
                    setup: WorkspaceSetup(state: .ready, reason: nil),
                    canInitialise: false,
                    id: "ws-\(orgId)",
                    categories: [],
                    uncategorisedChannels: []
                ))
            },
            matrixSessionExchange: MatrixSessionExchangeWiring(
                isEnabled: true,
                interactiveFallbackAvailable: false,
                wallClock: { now }
            ),
            issuerStore: store
        )

        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace?.organisationId == Self.communityOrgId }

        let beforeMaintenance = counter.tenantPaths.filter { $0.contains(Self.secondCommunityOrgId) }
        XCTAssertTrue(beforeMaintenance.isEmpty, "Inactive space must never trigger tenant resolution at startup")

        let ok = await model.refreshStoredWorkspaces(fence: SessionFence(), includeSelected: false)
        XCTAssertTrue(ok)
        let inactiveTenantRequests = counter.tenantPaths.filter { $0.contains(Self.secondCommunityOrgId) }
        XCTAssertTrue(
            inactiveTenantRequests.isEmpty,
            "F7 violation: inactive space outside 20h window triggered tenant resolution: \(inactiveTenantRequests)"
        )

        await model.stopForTeardown()
    }
}
