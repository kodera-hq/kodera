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
        // P1-10: Use a real valid 29-byte KDR Base32 exchanged device ID and assert validity!
        let validExchangedDeviceId = "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA"
        XCTAssertTrue(MatrixSessionExchangeEndpoint.isExchangedDevice(validExchangedDeviceId))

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
            deviceId: validExchangedDeviceId,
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

        final class SyncCounter: @unchecked Sendable {
            private let lock = NSLock()
            var syncPaths: [String] = []
            func record(_ path: String) { lock.withLock { syncPaths.append(path) } }
        }
        let syncCounter = SyncCounter()

        ScriptedURLProtocol.handler = { request in
            let url = try XCTUnwrap(request.url)
            if url.path.contains("/tenant") { counter.record(url.path) }
            if url.path.contains("/sync") { syncCounter.record(url.path) }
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

        final class ClockBox: @unchecked Sendable {
            private let lock = NSLock()
            var current: Date
            init(_ date: Date) { self.current = date }
            func get() -> Date { lock.withLock { current } }
            func set(_ date: Date) { lock.withLock { current = date } }
        }
        let clock = ClockBox(now)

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
            matrixProtocolClass: ScriptedURLProtocol.self,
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
                wallClock: { clock.get() }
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
        XCTAssertTrue(
            syncCounter.syncPaths.isEmpty,
            "F7 violation: inactive space outside 20h window triggered /sync: \(syncCounter.syncPaths)"
        )

        // Positive 20h boundary control: once past 20h (21h elapsed), refreshStoredWorkspaces DOES resolve tenant!
        clock.set(now.addingTimeInterval(20 * 3600))
        _ = await model.refreshStoredWorkspaces(fence: SessionFence(), includeSelected: false)
        let dueTenantRequests = counter.tenantPaths.filter { $0.contains(Self.secondCommunityOrgId) }
        XCTAssertFalse(dueTenantRequests.isEmpty, "Positive control: once past 20h renewal window, tenant resolution must run")

        await model.stopForTeardown()
    }

    func testScopedSignOutWithEmptySiblingCandidatesPreservesUnrelatedIssuersAndAllowsSignIn() async throws {
        // P0-01 + P1-02: Signing out of a dedicated-issuer space with empty siblingCandidates MUST NOT
        // fall through to global signOut(), MUST preserve unrelated issuers, and MUST retire `channels`
        // cleanly so `canSignIn` is true immediately after landing signed out.
        let (model, service, issuerStore, _, cleanup) = try makeHarness()
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.acmeIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)
        // Clear knownSpaces so siblingCandidates is empty when signing out of community
        try issuerStore.updateKnownSpacesMetadata(
            spaces: [],
            signedOutSpaceKeys: [],
            knownIssuers: [Self.communityIssuer, Self.acmeIssuer],
            activeOrganisationId: Self.communityOrgId,
            forIssuer: Self.communityIssuer
        )

        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }

        // Force only active org in knownSpaces (simulating single-org issuer with empty siblingCandidates)
        model.knownSpaces = model.knownSpaces.filter { $0.issuer == Self.communityIssuer }
        // Tombstone secondCommunityOrgId so `others` is empty on community issuer
        if let secondKey = model.makeSpaceKey(issuer: Self.communityIssuer, organisationId: Self.secondCommunityOrgId) {
            model.signedOutSpaceKeys.insert(secondKey)
        }

        model.signOutWorkspace()
        try await waitUntil { model.phase == .signedOut && !model.signingOut }

        XCTAssertFalse(issuerStore.hasStoredGrant(issuer: Self.communityIssuer))
        XCTAssertTrue(
            issuerStore.hasStoredGrant(issuer: Self.acmeIssuer),
            "P0-01 violation: scoped signOutWorkspace wiped unrelated sibling issuer!"
        )
        XCTAssertNil(model.core)
        XCTAssertNil(model.vaultIssuer)
        XCTAssertTrue(model.canSignIn, "P1-02 violation: channels loader stayed blocked after scoped sign-out!")

        await model.stopForTeardown()
    }

    func testSignInAdditionalSpaceRunsLeaveCallGuardBeforeAuthorizing() async throws {
        // Opus P1-1: Verified call teardown MUST run BEFORE `service.signIn(...)`. If teardown fails,
        // `backend.authorize` must NEVER be invoked!
        final class AuthCallCounter: @unchecked Sendable {
            private let lock = NSLock()
            var count = 0
            func increment() { lock.withLock { count += 1 } }
        }
        let authCounter = AuthCallCounter()
        let backend = ScriptedAuthBackend()
        let engine = StubVoiceMediaEngine()
        let (model, service, _, _, cleanup) = try makeHarness(voiceEngine: engine, backend: backend)
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }

        let activeOrg = try XCTUnwrap(model.presentationWorkspace?.organisationId)
        let voiceChannel = try XCTUnwrap(model.presentationWorkspace?.uncategorisedChannels.first(where: { $0.kind == .audio }))
        model.enterVoiceChannel(voiceChannel, organisationId: activeOrg)
        try await waitUntil { model.voiceCallSession.phase == .connected }

        await backend.setAuthorizeGate { issuer, _ async throws(BackendFailure) -> StoredGrant in
            authCounter.increment()
            return StoredGrant(issuer: issuer.issuer, archive: Data("should-not-run".utf8), subject: "sub")
        }

        engine.failCameraShutdown = true
        model.signInAdditionalSpace(issuer: Self.acmeIssuer, organisationId: Self.acmeOrgId, organisationSlug: "acme-sa")
        try await waitUntil { !model.isAddingSpace }

        XCTAssertEqual(authCounter.count, 0, "Opus P1-1 violation: service.signIn ran despite failed voice teardown!")
        XCTAssertTrue(model.voiceCallTeardownUnresolved)
        XCTAssertEqual(model.addSpaceNoticeKey, "voice.error_unavailable")
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.communityIssuer)
        } else {
            XCTFail("Active session must be preserved when additional sign-in aborts on teardown failure")
        }

        await model.stopForTeardown()
    }

    func testCallKitEndTransactionFailureLatchesAndClearsOnVerifiedStop() async throws {
        // Codex P1-08 + Opus P2 #9: CallKit end-transaction failure must latch `voiceCallTeardownUnresolved`,
        // block space switch & `enterVoiceChannel()`, and clear ONLY upon a subsequent verified clean stop!
        @MainActor
        final class ScriptedCallBridge: VoiceCallSystemBridge {
            var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
            var currentRoute: VoiceAudioRoute = .speaker
            var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]
            var failEndTransaction = false
            var endTransactionCalls = 0
            func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {}
            func reportConnecting(callUUID: UUID) {}
            func reportConnected(callUUID: UUID) {}
            func reportMuted(callUUID: UUID, muted: Bool) {}
            func reportHeld(callUUID: UUID, held: Bool) {}
            func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {}
            func reportEndedVerified(callUUID: UUID, reason: VoiceSystemEndReason) async -> Bool {
                endTransactionCalls += 1
                return !failEndTransaction
            }
            func applyPreferredRoute(_ route: VoiceAudioRoute) {}
            func applyDefaultVoiceRoute() {}
        }

        let bridge = ScriptedCallBridge()
        let suiteName = "CallKitTeardown-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let store = InMemoryMultiIssuerTokenStore()
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: store, backend: ScriptedAuthBackend())
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)

        ScriptedURLProtocol.handler = { request in
            let url = try XCTUnwrap(request.url)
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
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, Data(me.utf8))
        }
        defer { ScriptedURLProtocol.handler = nil }

        let voiceChannel = WorkspaceChannel(
            id: "22222222-2222-4222-8222-222222222222",
            kind: .audio,
            name: "voice",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let model = AppSessionModel(
            configuration: AppConfiguration(
                discoveryConfiguration: nil,
                signIn: signInConfig,
                coreApiOrigin: "https://core.kodera.test",
                developmentIssuer: nil,
                consoleOrigin: nil
            ),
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
            fetchWorkspace: { orgId in
                .loaded(WorkspaceSnapshot(
                    organisationId: orgId,
                    state: .initialised,
                    setup: WorkspaceSetup(state: .ready, reason: nil),
                    canInitialise: false,
                    id: "ws-\(orgId)",
                    categories: [],
                    uncategorisedChannels: [voiceChannel]
                ))
            },
            voiceMediaEngine: StubVoiceMediaEngine(),
            voiceCallSystemBridge: bridge,
            voiceGrantProvider: { _ async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://livekit.kodera.test/")!, token: "jwt", listenOnly: false)
            },
            issuerStore: store
        )

        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }

        model.enterVoiceChannel(voiceChannel, organisationId: Self.communityOrgId)
        try await waitUntil { model.voiceCallSession.phase == .connected }

        bridge.failEndTransaction = true
        let acmeSpace = KnownSpace(
            organisationId: Self.acmeOrgId,
            slug: "acme-sa",
            name: "Acme SA",
            issuer: Self.acmeIssuer,
            realm: "acme-sa"
        )
        model.switchToSpace(acmeSpace)
        model.confirmLeaveCallAndContinue()
        try await waitUntil { model.voiceCallTeardownUnresolved }

        XCTAssertTrue(model.voiceCallTeardownUnresolved)
        XCTAssertEqual(bridge.endTransactionCalls, 1)
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.communityIssuer)
        } else {
            XCTFail("Must not switch issuer when CallKit end transaction failed")
        }

        // Codex P1-05: A subsequent space switch tap while `voiceCallTeardownUnresolved == true` MUST
        // STILL be intercepted by LeaveCallGuard (never silently bypassing the unresolved latch!),
        // AND joining a replacement voice channel B MUST be blocked fail-closed while channel A's
        // CallKit UUID remains unresolved!
        model.switchToSpace(acmeSpace)
        XCTAssertEqual(model.pendingLeaveCallSwitch, .switchSpace(acmeSpace))
        model.cancelLeaveCallSwitch()

        let channelBTarget = VoiceCallTarget(
            organisationId: Self.communityOrgId,
            channelId: "33333333-3333-4333-8333-333333333333",
            channelName: "voice-b",
            roomId: "!voice-b:kodera.test",
            isConfidential: false
        )
        await model.voiceCallSession.join(channelBTarget)
        XCTAssertFalse(model.voiceCallSession.isActive, "Failed CallKit end on channel A must block replacement join to channel B")
        XCTAssertTrue(model.voiceCallSession.hasUnresolvedTeardownFailure)

        // Recover CallKit bridge and run verified stop -> bridge MUST genuinely be called a 2nd time
        // with channel A's retained UUID in `unresolvedCallKitUUIDs`, and ONLY then does the latch clear!
        bridge.failEndTransaction = false
        let recovered = await model.awaitVerifiedVoiceCallTeardown()
        XCTAssertTrue(recovered)
        XCTAssertEqual(bridge.endTransactionCalls, 2, "Retry must re-invoke reportEndedVerified with retained CallKit UUID")
        XCTAssertFalse(model.voiceCallTeardownUnresolved)
        XCTAssertFalse(model.voiceCallSession.hasUnresolvedTeardownFailure)

        await model.stopForTeardown()
    }

    func testRecoverGlobalRetirementResetsInMemoryVaultUnwiped() async throws {
        // Codex P1-07: Cold recovery of GlobalRetirementMarker must clear in-memory `vaultUnwiped`
        // alongside persisted defaults so `signOutFinishing` is false afterward.
        let suiteName = "GlobalRetireRecovery-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: AppSessionModel.vaultUnwipedDefaultsKey)
        let marker = GlobalRetirementMarker(issuers: [Self.communityIssuer], orgIssuers: [:])
        defaults.set(try JSONEncoder().encode(marker), forKey: AppSessionModel.globalRetirementMarkerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let store = InMemoryMultiIssuerTokenStore()
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: store, backend: ScriptedAuthBackend())
        _ = try await service.signIn(issuer: Self.communityIssuer)

        let model = AppSessionModel(
            configuration: AppConfiguration(
                discoveryConfiguration: nil,
                signIn: signInConfig,
                coreApiOrigin: "https://core.kodera.test",
                developmentIssuer: nil,
                consoleOrigin: nil
            ),
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens)
            },
            issuerStore: store
        )

        await model.start()
        XCTAssertEqual(model.phase, .signedOut)
        XCTAssertFalse(model.signOutFinishing, "Codex P1-07: recoverGlobalRetirement must clear in-memory vaultUnwiped")
        XCTAssertFalse(defaults.bool(forKey: AppSessionModel.vaultUnwipedDefaultsKey))
        XCTAssertFalse(store.hasAnyStoredGrant())

        await model.stopForTeardown()
    }

    func testColdResumeWipeFailureInMultiIssuerDoesNotSetFirstLaunchRequireWipe() async throws {
        // Codex P0-01: When cold `resume()` refresh is refused on one issuer and its local wipe fails
        // (`SessionNotWiped`), multi-issuer mode MUST NOT call `FirstLaunch.requireWipe` (which would
        // wipe unrelated sibling issuers on next launch!).
        final class FailingWipeStore: TokenStore, @unchecked Sendable {
            private let lock = NSLock()
            private var bytes: Data?
            var failWipe = false
            func load() throws(TokenStoreFailure) -> Data? { lock.withLock { bytes } }
            func save(_ data: Data) throws(TokenStoreFailure) { lock.withLock { bytes = data } }
            func wipe() throws(TokenStoreFailure) {
                lock.lock()
                defer { lock.unlock() }
                if failWipe { throw .keychain(errSecIO) }
                bytes = nil
            }
        }
        final class StoreMap: @unchecked Sendable {
            private let lock = NSLock()
            private var map: [String: FailingWipeStore] = [:]
            func store(for account: String) -> FailingWipeStore {
                lock.withLock {
                    if let existing = map[account] { return existing }
                    let created = FailingWipeStore()
                    map[account] = created
                    return created
                }
            }
            func allAccounts() -> [String] { lock.withLock { Array(map.keys) } }
            func wipeAll() throws(TokenStoreFailure) {
                let all = lock.withLock { Array(map.values) }
                for item in all { try item.wipe() }
            }
        }

        let storeMap = StoreMap()
        let multi = KeychainMultiIssuerTokenStore(
            item: { storeMap.store(for: $0) },
            listAccounts: { () throws(TokenStoreFailure) -> [String] in storeMap.allAccounts() },
            wipeAllItems: { () throws(TokenStoreFailure) -> Void in try storeMap.wipeAll() },
            legacyStore: nil,
            loopback: .refuse
        )
        let suiteName = "ColdResumeP0-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        actor RefusingRefreshBackend: AuthorizationBackend {
            var refuseRefresh = false
            func setRefuse(_ value: Bool) { refuseRefresh = value }
            func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
                StoredGrant(issuer: issuer.issuer, archive: Data("tok-\(issuer.realm)".utf8), subject: "sub-\(issuer.realm)")
            }
            func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
                if refuseRefresh { throw .refused }
                return FreshToken(accessToken: "tok", grant: grant, idToken: "id")
            }
            func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}
        }
        let backend = RefusingRefreshBackend()
        let seedService = KoderaSignInService(configuration: signInConfig, issuerStore: multi, backend: backend)
        _ = try await seedService.signIn(issuer: Self.acmeIssuer)
        _ = try await seedService.signIn(issuer: Self.communityIssuer)

        // Simulate cold relaunch where community refresh is refused AND community's Keychain wipe fails
        await backend.setRefuse(true)
        let communityAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix + (try OidcIssuerKey.accountName(Self.communityIssuer))
        storeMap.store(for: communityAccount).failWipe = true

        let coldService = KoderaSignInService(configuration: signInConfig, issuerStore: multi, backend: backend)
        let model = AppSessionModel(
            configuration: AppConfiguration(
                discoveryConfiguration: nil,
                signIn: signInConfig,
                coreApiOrigin: "https://core.kodera.test",
                developmentIssuer: nil,
                consoleOrigin: nil
            ),
            service: coldService,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens)
            },
            issuerStore: multi
        )

        await model.start()
        XCTAssertEqual(model.phase, .signedOut)
        XCTAssertEqual(model.noticeKey, "session.not_wiped")
        XCTAssertTrue(
            defaults.bool(forKey: FirstLaunch.markerKey),
            "Codex P0-01 violation: cold resume wipe failure cleared FirstLaunch.markerKey in multi-issuer mode!"
        )
        XCTAssertTrue(model.pendingFailedIssuerOidcCleanups.contains(Self.communityIssuer))
        XCTAssertTrue(multi.hasStoredGrant(issuer: Self.acmeIssuer), "Unrelated acme issuer grant must stay intact")

        await model.stopForTeardown()
    }

    func testBackgroundRefreshRefusesToRestoreWhileGlobalRetirementPending() async throws {
        // Codex P1-02: Background refresh shares the exact same retirement-aware prerequisite as
        // foreground startup — refuses to restore/run whenever GlobalRetirementMarker is persisted.
        let suiteName = "BgRefreshP102-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)
        let marker = GlobalRetirementMarker(issuers: [Self.communityIssuer], orgIssuers: [:])
        defaults.set(try JSONEncoder().encode(marker), forKey: AppSessionModel.globalRetirementMarkerKey)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let store = InMemoryMultiIssuerTokenStore()
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: store, backend: ScriptedAuthBackend())
        _ = try await service.signIn(issuer: Self.communityIssuer)

        let model = AppSessionModel(
            configuration: AppConfiguration(
                discoveryConfiguration: nil,
                signIn: signInConfig,
                coreApiOrigin: "https://core.kodera.test",
                developmentIssuer: nil,
                consoleOrigin: nil
            ),
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens)
            },
            matrixSessionExchange: MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false),
            issuerStore: store
        )

        XCTAssertFalse(model.canRunBackgroundRefresh)
        let prepared = await model.prepareForRestoration(service: service)
        XCTAssertFalse(prepared)

        // Removing marker allows prerequisite to pass and seed pendingFailedIssuerOidcCleanups into service
        defaults.removeObject(forKey: AppSessionModel.globalRetirementMarkerKey)
        defaults.set([Self.acmeIssuer], forKey: AppSessionModel.failedIssuerOidcCleanupsKey)
        XCTAssertTrue(model.canRunBackgroundRefresh)
        let preparedAfter = await model.prepareForRestoration(service: service)
        XCTAssertTrue(preparedAfter)
        let seeded = await service.pendingRetireIssuersSnapshot()
        XCTAssertTrue(seeded.contains(Self.acmeIssuer))

        await model.stopForTeardown()
    }

    func testSerializedSpaceSwitchReconcilesAndDrainsQueuedTapWithoutSplitBrain() async throws {
        // Codex P1-03: Rapid back-to-back rail taps serialize and reconcile committed service switches
        // cleanly so AppSessionModel.phase and KoderaSignInService active issuer stay in lockstep.
        let (model, service, issuerStore, _, cleanup) = try makeHarness()
        defer { cleanup() }

        _ = try await service.signIn(issuer: Self.acmeIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)
        model.setForeground(true)
        await model.start()
        try await waitUntil { model.presentationWorkspace != nil }

        let acmeSpace = KnownSpace(
            organisationId: Self.acmeOrgId,
            slug: "acme-sa",
            name: "Acme SA",
            issuer: Self.acmeIssuer,
            realm: "acme-sa"
        )
        let communitySpace = KnownSpace(
            organisationId: Self.communityOrgId,
            slug: "community",
            name: "Community",
            issuer: Self.communityIssuer,
            realm: "community",
            isDefaultCommunity: true
        )

        // Fire rapid back-to-back switch taps: acme -> community -> acme
        model.switchToSpace(acmeSpace)
        model.switchToSpace(communitySpace)
        model.switchToSpace(acmeSpace)

        try await waitUntil {
            if case let .signedIn(session) = model.phase {
                return session.issuer == Self.acmeIssuer && model.activeSpaceSwitchTask == nil
            }
            return false
        }
        XCTAssertEqual(issuerStore.activeIssuer(), Self.acmeIssuer)
        if case let .signedIn(session) = model.phase {
            XCTAssertEqual(session.issuer, Self.acmeIssuer)
        } else {
            XCTFail("Expected signedIn on Acme with zero split-brain")
        }

        await model.stopForTeardown()
    }
}
